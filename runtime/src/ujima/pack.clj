(ns ujima.pack
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [babashka.fs :as fs]

            [lib.io :refer [slurp-edn spit-edn!]]
            [lib.task.flow :refer [flow <step! <join! <value-of]]

            [lib.shell              :refer [$ result-or-fail!]]
            [ujima.linux.sudo       :refer [sudo$ sudo$! with-sudo]]
            [ujima.linux.disk        :refer [block-device? require-block-device!
                                             device->partitions partition->info]]
            [ujima.linux.disk.mount  :refer [with-mounted-ext4]]))


(defn- gb [bytes] (format "%.1f" (/ bytes 1e9)))


(def pack-version 2)
(def install-record-path "ujima/install.edn")


;; The file:
;;
;;   head           64 KiB   a zstd SKIPPABLE frame holding the manifest, EDN, space-padded
;;   boot slice 0   …        one zstd frame: the image's first :slice-bytes
;;   boot slice 1   …
;;   root slice 0   …
;;   root slice …
;;
;; The manifest:
;;
;;   {:pack-version 2 :packed-at … :image {…} :slice-bytes 268435456
;;    :boot {:bytes … :slices [{:bytes … :sha256 …} …]}
;;    :root {:bytes … :slices [{:bytes … :sha256 …} …]}}
;;
;; A slice's :bytes and :sha256 are of its compressed frame; its offset is the sum of what
;; comes before. Slice N of an image belongs at N * :slice-bytes of its partition. zstd
;; skips the head, so `zstd -dc` on the file gives the two images back to back.
(def ^:private head-magic [0x50 0x2A 0x4D 0x18])
(def ^:private zstd-magic [0x28 0xB5 0x2F 0xFD])
(def ^:private head-bytes (* 64 1024))
(def ^:private max-head-bytes (* 16 1024 1024))

(def slice-bytes
  "Image bytes per slice, before compression — the default; a pack's own is in its head."
  (* 256 1024 1024))


(defn- unsigned [bytes] (mapv #(bit-and % 0xff) bytes))


(defn- read-head
  "{:bytes <the head's size in the file> :manifest <its EDN>}, nil when PATH does not
   start with one."
  [path]
  (try
    (with-open [in (io/input-stream (str path))]
      (let [pre (.readNBytes in 8)]
        (when (and (= 8 (count pre))
                   (= head-magic (unsigned (take 4 pre))))
          (let [n (-> (java.nio.ByteBuffer/wrap pre 4 4)
                      (.order java.nio.ByteOrder/LITTLE_ENDIAN)
                      (.getInt))]
            (when (< 0 n max-head-bytes)
              (let [mf (edn/read-string (String. (.readNBytes in n) "UTF-8"))]
                (when (map? mf)
                  {:bytes (+ 8 n) :manifest mf})))))))
    (catch Throwable _ nil)))


(defn- head-frame
  "MANIFEST as the head's bytes: space-padded to a fixed size, so it is written over its
   own placeholder once the slices are known."
  [manifest]
  (let [text (.getBytes (str (pr-str manifest) "\n") "UTF-8")
        room (- head-bytes 8)
        buf  (-> (java.nio.ByteBuffer/allocate head-bytes)
                 (.order java.nio.ByteOrder/LITTLE_ENDIAN))]
    (when (> (count text) room)
      (throw (ex-info "Pack head does not fit its frame"
                      {:bytes (count text) :room room})))
    (.put buf (byte-array (map unchecked-byte head-magic)))
    (.putInt buf (int room))
    (.put buf text)
    (.put buf (byte-array (- room (count text)) (byte 32)))
    (.array buf)))


(defn- old-format?
  "A bare zstd stream: what v0.6.0 and earlier wrote."
  [path]
  (try
    (with-open [in (io/input-stream (str path))]
      (= zstd-magic (unsigned (.readNBytes in 4))))
    (catch Throwable _ false)))


(defn manifest
  "The pack's head, nil when PATH has none. A plain read of its first bytes."
  [ujima-pack-path]
  (:manifest (read-head ujima-pack-path)))


(defn- sha256-digest [] (java.security.MessageDigest/getInstance "SHA-256"))

(defn- hex [digest] (format "%064x" (BigInteger. 1 (.digest digest))))


(defn- pump!
  "Up to LIMIT bytes (nil = all) of IN into OUT (nil = nowhere), through DIGEST when given.
   Returns the count."
  [in out digest limit]
  (let [buf (byte-array (* 4 1024 1024))]
    (loop [total 0]
      (let [want (if limit (min (count buf) (- limit total)) (count buf))
            n    (if (pos? want) (.read in buf 0 (int want)) -1)]
        (if (neg? n)
          total
          (do
            (when digest (.update digest buf 0 (int n)))
            (when out (.write out buf 0 (int n)))
            (recur (+ total n))))))))


(def ^:private images [:boot :root])


(defn- slice-count [bytes slice] (quot (+ bytes slice -1) slice))


(defn- slices
  "Every slice, in the file's order."
  [mf]
  (mapcat #(get-in mf [% :slices]) images))


(defn- image-offset
  "Where IMAGE's first slice starts in the file."
  [head mf image]
  (->> (take-while #(not= image %) images)
       (mapcat #(get-in mf [% :slices]))
       (map :bytes)
       (reduce + head)))


(defn- check-slice!
  "One slice from IN's position, into OUT when given; throw unless it is the one the head
   lists."
  [in out path image i {:keys [bytes sha256]}]
  (let [digest (sha256-digest)]
    (pump! in out digest bytes)
    (let [actual (hex digest)]
      (when-not (= sha256 actual)
        (throw
          (ex-info "Pack slice checksum mismatch"
                   {:path     (str path)
                    :image    image
                    :slice    i
                    :expected sha256
                    :actual   actual}))))))


(defn install-record [root-device]
  (try
    (with-mounted-ext4 [mnt root-device]
      (when (fs/exists? (fs/path mnt install-record-path))
        (slurp-edn (fs/path mnt install-record-path) {})))
    (catch Exception _ nil)))


(defn check-head!
  "The head and the file's size, so it costs the pack's first bytes. A slice is proven by
   its checksum: by `validate!`, and by the install as it passes."
  [ujima-pack-path]
  (let [{mf :manifest head :bytes} (read-head ujima-pack-path)]

    (when-not mf
      (throw
        (ex-info (if (old-format? ujima-pack-path)
                   "Invalid Ujima pack: it is in the old format, made by v0.6.0 or earlier"
                   "Invalid Ujima pack: no readable head")
                 {:path ujima-pack-path})))


    (when-not (int? (:pack-version mf))
      (throw
        (ex-info "Invalid Ujima pack: unreadable :pack version number"
                 {:path ujima-pack-path
                  :pack mf})))


    (when-not (>= pack-version (:pack-version mf))
      (throw
        (ex-info "Invalid Ujima pack: unsupported newer version"
                 {:path ujima-pack-path
                  :pack mf})))


    (when-not (map? (:image mf))
      (throw
        (ex-info "Invalid Ujima pack: manifest carries no :image facts"
                 {:path ujima-pack-path
                  :pack mf})))


    (doseq [image images]
      (let [{:keys [bytes] listed :slices} (get mf image)]
        (when-not (and (pos-int? bytes)
                       (pos-int? (:slice-bytes mf))
                       (= (count listed) (slice-count bytes (:slice-bytes mf)))
                       (every? #(and (pos-int? (:bytes %)) (string? (:sha256 %))) listed))
          (throw
            (ex-info "Invalid Ujima pack: an image without a valid slice list"
                     {:path ujima-pack-path
                      :image image})))))


    (let [expected (reduce + head (map :bytes (slices mf)))
          actual   (fs/size ujima-pack-path)]
      (when-not (= expected actual)
        (throw
          (ex-info "Invalid Ujima pack: not the size its head says — cut short, or a part is missing"
                   {:path ujima-pack-path
                    :expected-bytes expected
                    :actual-bytes actual}))))
    true))


(defn validate!
  "Returns a task: every slice against the head's checksum — one full read, nothing
   decompressed."
  [ujima-pack-path]
  (flow :validate
    (check-head! ujima-pack-path)
    (let [{mf :manifest head :bytes} (read-head ujima-pack-path)
          listed (vec (for [image images
                            [i slice] (map-indexed vector (get-in mf [image :slices]))]
                        [image i slice]))]
      (with-open [in (io/input-stream (str ujima-pack-path))]
        (pump! in nil nil head)
        (doseq [[n [image i slice]] (map-indexed vector listed)]
          (check-slice! in nil ujima-pack-path image i slice)
          (progress! (* 100 (/ (inc n) (count listed)))
                     (str "slice " (inc n) " of " (count listed)))))
      {:slices (count listed)})))


(defn parts
  "The size of each part when a pack of HEAD bytes + SLICES is cut on slice boundaries into
   files of at most CAP bytes. The head rides in the first part."
  [head slices cap]
  (let [sizes (reduce (fn [sizes n]
                        (if (<= (+ (peek sizes) n) cap)
                          (conj (pop sizes) (+ (peek sizes) n))
                          (conj sizes n)))
                      [head]
                      (map :bytes slices))]
    (when (some #(> % cap) sizes)
      (throw (ex-info "A slice is larger than the cap" {:cap cap :largest (apply max sizes)})))
    sizes))


(defn split!
  "Returns a task: the pack cut into <pack>.01, <pack>.02 … of at most CAP bytes each. `cat`
   of the parts, in order, is the pack again."
  [ujima-pack-path cap]
  (flow :split
    (check-head! ujima-pack-path)
    (let [{mf :manifest head :bytes} (read-head ujima-pack-path)
          path  (fs/absolutize ujima-pack-path)
          sizes (parts head (slices mf) cap)
          files (vec (map-indexed (fn [i n] {:file (format "%s.%02d" path (inc i)) :bytes n})
                                  sizes))
          stale (fs/glob (fs/parent path) (str (fs/file-name path) ".[0-9][0-9]"))]
      (when (> (count files) 99)
        (throw (ex-info "More than 99 parts — raise the cap" {:parts (count files)})))
      (when (seq stale)
        (throw (ex-info "Parts of this pack are already there — remove them first"
                        {:parts (mapv str stale)})))
      (with-open [in (io/input-stream (str path))]
        (doseq [[i {:keys [file bytes]}] (map-indexed vector files)]
          (with-open [out (io/output-stream file)]
            (pump! in out nil bytes))
          (progress! (* 100 (/ (inc i) (count files)))
                     (str "part " (inc i) " of " (count files)))))
      {:parts files})))


;; split runs the filter once per slice, in order, and the echo says a slice has landed
(def ^:private slice-filter "zstd -q > \"$FILE\" && echo \"$FILE\"")


(defn- source-bytes [src]
  (if (block-device? src)
    (:size-bytes (partition->info src))
    (fs/size src)))


(defn- slice-image!
  "SRC — an image file or a partition — cut into slices of SLICE bytes, each compressed and
   appended to PACK. Returns the slices' entries for the head."
  [src slice pack on-slice]
  (fs/with-temp-dir [dir {:prefix "ujima-pack-slices-"}]
    (let [start #($ split -b [slice] -d -a "5" (str "--filter=" slice-filter)
                    [(str src)] (str (fs/path dir "s.")))
          split (if (block-device? src) (with-sudo (start)) (start))
          done  (with-open [landed (io/reader (:out split))]
                  (reduce
                    (fn [done file]
                      (let [digest (sha256-digest)
                            n      (with-open [in (io/input-stream file)]
                                     (pump! in pack digest nil))]
                        (fs/delete file)
                        (on-slice)
                        (conj done {:bytes n :sha256 (hex digest)})))
                    []
                    (line-seq landed)))]
      (result-or-fail! split)
      done)))


(defn write!
  "Returns a task: the BOOT and ROOT images — files or partitions — and the IMAGE facts into
   a pack at OUT. The head goes in last, over its placeholder: a slice's size is only known
   once it is compressed."
  [{:keys [boot root image packed-at] slice :slice-bytes :or {slice slice-bytes}} out]
  (flow :write
    (let [boot-bytes (source-bytes boot)
          root-bytes (source-bytes root)
          expected   (+ (slice-count boot-bytes slice) (slice-count root-bytes slice))
          done*      (atom 0)
          landed!    (fn []
                       (let [n (swap! done* inc)]
                         (progress! (* 100 (/ n expected)) (str "slice " n " of " expected))))
          [boot-slices root-slices]
          (with-open [pack (io/output-stream (str out))]
            (.write pack (byte-array head-bytes))
            (let [boot-slices (slice-image! boot slice pack landed!)]
              [boot-slices (slice-image! root slice pack landed!)]))
          head       (head-frame {:pack-version pack-version
                                  :packed-at    (or packed-at (str (java.time.Instant/now)))
                                  :image        image
                                  :slice-bytes  slice
                                  :boot         {:bytes boot-bytes :slices boot-slices}
                                  :root         {:bytes root-bytes :slices root-slices}})]
      (with-open [pack (java.io.RandomAccessFile. (str out) "rw")]
        (.write pack head))
      (check-head! out)
      {:pack (str out) :slices expected})))


(defn pack!
  "Returns a task: SRC-DEVICE's boot + root partitions into a pack at OUT."
  [src-device ujima-pack-path]
  (flow :pack
    (require-block-device! src-device)

    (let [[boot-src root-src] (device->partitions src-device)
          image-edn (with-mounted-ext4 [mnt root-src]
                      (slurp-edn (fs/path mnt "ujima/image.edn")))]

      (when-not image-edn
        (throw (ex-info "Source has no valid /ujima/image.edn — not a stamped image"
                        {:device (str src-device)})))

      (<join! 100 (write! {:boot boot-src :root root-src :image image-edn} ujima-pack-path)))

    {:pack (str ujima-pack-path)}))


(defn- feed-image!
  "IMAGE's slices out of the pack into SINK (nil = nowhere), each hashed as it passes: a bad
   one stops the feed right after it."
  [ujima-pack-path image sink on-slice]
  (let [{mf :manifest head :bytes} (read-head ujima-pack-path)]
    (with-open [pack (java.io.RandomAccessFile. (str ujima-pack-path) "r")]
      (.seek pack (image-offset head mf image))
      (doseq [[i slice] (map-indexed vector (get-in mf [image :slices]))]
        (check-slice! pack sink ujima-pack-path image i slice)
        (on-slice (inc i))))))


(defn- feed-sink!
  "IMAGE out of the pack into the SINK process. Returns, or throws, once SINK has exited."
  [ujima-pack-path image sink on-slice]
  (try
    (with-open [into-sink (:in sink)]
      (feed-image! ujima-pack-path image into-sink on-slice))
    (catch java.io.IOException e
      ;; a broken pipe: the sink died. A bad slice is what kills zstd, so name it if it is one
      (feed-image! ujima-pack-path image nil (fn [_]))
      (result-or-fail! sink)
      (throw e))
    (finally
      @sink))
  (result-or-fail! sink))


(def ^:private write-script
  "stdin -> zstd -> the partition $0; prints the sha256 of what went into it. The fifo is
   how the hash taps the stream, and `wait` is for the hash."
  (str "d=$(mktemp -d) && mkfifo \"$d/raw\" || exit 1; "
       "sha256sum < \"$d/raw\" & "
       "zstd -dc | tee \"$d/raw\" | dd of=\"$0\" bs=4M conv=fsync status=none; rc=$?; "
       "wait; rm -rf \"$d\"; exit $rc"))


(def ^:private read-back-script
  "Prints the sha256 of the partition $0's first $1 bytes. direct: from the medium, not from
   the page cache the write has just filled."
  "dd if=\"$0\" bs=4M count=\"$1\" iflag=direct,count_bytes status=none | sha256sum")


(defn- sha256-in [sha256sum-out] (first (str/split (str/trim sha256sum-out) #"\s+")))


(defn- unpack-to-partition!
  "Returns a task: IMAGE out of the pack, decompressed, into the partition. Its value is the
   sha256 of what went in, for `check-partition!`. dd is done with the partition before a
   failure is heard of — nothing is activated yet."
  [ujima-pack-path image partition-path]
  (flow :unpack-to-partition
    (let [mf (manifest ujima-pack-path)
          {total :bytes listed :slices} (get mf image)
          on-slice (fn [done]
                     (progress! (* 100 (/ done (count listed)))
                                (str "writing " (name image) " — "
                                     (gb (min total (* done (:slice-bytes mf))))
                                     " of " (gb total) " GB")))]
      (progress! 0 (str "writing " (name image) " — " (gb total) " GB"))
      (let [sink (feed-sink! ujima-pack-path image
                             (sudo$ bash -o pipefail -c [write-script] [(str partition-path)])
                             on-slice)]
        (sha256-in (slurp (:out sink)))))))


(defn- check-partition!
  "Returns a task: fails unless the first BYTES bytes of the partition, read back, hash to
   WRITTEN — the value of `unpack-to-partition!`."
  [image partition-path bytes written]
  (flow :check-partition
    (progress! 0 (str "reading " (name image) " back"))
    (let [kept (sha256-in (sudo$! bash -o pipefail -c [read-back-script]
                                  [(str partition-path)] [bytes]))]
      (when-not (= written kept)
        (throw
          (ex-info "The partition does not hold what was written to it — the medium is faulty"
                   {:image     image
                    :partition (str partition-path)
                    :written   written
                    :read-back kept}))))))


(defn unpack!
  "Returns a task — the caller runs or joins it: write the pack's images into the two
   partitions and stamp /ujima/install.edn — the head + :installed-at + whatever the
   harness passes as `record-extra` (e.g. {:slot :a} — pack itself has no slot vocabulary)."
  ([ujima-pack-path boot-partition-path root-partition-path]
   (unpack! ujima-pack-path boot-partition-path root-partition-path {}))

  ([ujima-pack-path boot-partition-path root-partition-path record-extra]
   (flow :unpack
     (<step! 3 :check
       (progress! 0 "validating the pack against the partitions")
       (check-head! ujima-pack-path)
       (require-block-device! boot-partition-path)
       (require-block-device! root-partition-path)

       ;; fit-check the head's byte sizes against the real partitions — an
       ;; oversized image fails HERE, not as a broken pipe mid-dd
       (let [mf (manifest ujima-pack-path)]
         (doseq [[image partition] [[:boot boot-partition-path] [:root root-partition-path]]]
           (let [need (get-in mf [image :bytes])
                 have (:size-bytes (partition->info partition))]
             (when (> need have)
               (throw
                 (ex-info "Pack image does not fit the target partition"
                          {:image image
                           :partition (str partition)
                           :image-bytes need
                           :partition-bytes have})))))))

     (let [mf (manifest ujima-pack-path)]
       (<join! 6  :boot (unpack-to-partition! ujima-pack-path :boot boot-partition-path))
       (<join! 64 :root (unpack-to-partition! ujima-pack-path :root root-partition-path))

       ;; read back once both are written: writing root must not have cost boot anything
       (<join! 65 :boot-check (check-partition! :boot boot-partition-path
                                                (get-in mf [:boot :bytes])
                                                (<value-of :boot)))
       (<join! 85 :root-check (check-partition! :root root-partition-path
                                                (get-in mf [:root :bytes])
                                                (<value-of :root)))

       (<step! 97 :verify
         (progress! 0 "fsck + grow the root fs")
         (sudo$! e2fsck    -fn [root-partition-path]) ;; fail on fs errors, don't attempt to fix
         (sudo$! resize2fs -f  [root-partition-path]) ;; -f: we checked it read-only above; skip resize2fs's own "run e2fsck -f first" gate (s_lastcheck<s_mtime after staging)
         (sudo$! sync))

       (<step! 100 :record
         (progress! 0 "stamping the install record")
         (with-mounted-ext4 [mnt-root root-partition-path]
           (fs/with-temp-dir [tmp-dir {:prefix "ujima-install-record-"}]
             (let [installed (merge mf
                                    {:installed-at (str (java.time.Instant/now))}
                                    record-extra)]
               (spit-edn! (fs/path tmp-dir "install.edn") installed)
               (sudo$! install -D -m "0644"
                       (fs/path tmp-dir "install.edn")
                       (fs/path mnt-root install-record-path))))))

       nil))))
