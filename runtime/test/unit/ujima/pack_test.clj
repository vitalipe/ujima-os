(ns ujima.pack-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [lib.shell :refer [$ $! sh!]]
            [lib.task :as task]
            [lib.task.flow :refer [flow]]
            [ujima.linux.disk :as disk]
            [ujima.pack :as pack]))


;; the format, through the real writer and the real zstd and split: two files of noise
;; stand in for the images, and a 1 MiB slice makes one slice of boot and four of root

(def ^:private slice (* 1024 1024))

(def ^:private image-facts {:version "v0.0.0-test" :platform "rpi"})

(def ^:private boot-bytes 300000)
(def ^:private root-bytes 3500000)


(defn- result-of!!
  "The flow's :done value, or its error thrown."
  [flow]
  (task/start!! flow)
  (task/result! flow))


(defn- noise! [path bytes]
  ($! {:out (fs/file path)} head -c [bytes] "/dev/urandom"))


(defn- sha256 [path]
  (first (str/split ($! sha256sum [path]) #"\s+")))


(defn- with-pack* [f]
  (fs/with-temp-dir [dir {:prefix "pack-test-"}]
    (noise! (fs/path dir "boot.img") boot-bytes)
    (noise! (fs/path dir "root.img") root-bytes)
    (let [path (str (fs/path dir "t.pack"))]
      (result-of!! (pack/write! {:boot        (fs/path dir "boot.img")
                           :root        (fs/path dir "root.img")
                           :image       image-facts
                           :slice-bytes slice}
                          path))
      (f dir path))))


(defn- flip-byte! [path offset]
  (with-open [f (java.io.RandomAccessFile. (str path) "rw")]
    (.seek f offset)
    (let [b (.read f)]
      (.seek f offset)
      (.write f (int (bit-xor b 0xff))))))


(defn- sh-sha256
  "sha256 of what the shell SCRIPT prints; the paths arrive as $0, $1 …"
  [script & paths]
  (first (str/split (apply sh! "sh" "-c" (str script " | sha256sum") (map str paths)) #"\s+")))


(deftest a-written-pack-reads-back
  (with-pack*
    (fn [dir path]
      (let [mf (pack/manifest path)]
        (is (= 2 (:pack-version mf)))
        (is (= image-facts (:image mf)))
        (is (= slice (:slice-bytes mf)))
        (is (= boot-bytes (get-in mf [:boot :bytes])))
        (is (= root-bytes (get-in mf [:root :bytes])))
        (is (= [1 4] (mapv #(count (get-in mf [% :slices])) [:boot :root])))
        (is (true? (pack/check-head! path)))
        (is (= {:slices 5} (result-of!! (pack/validate! path))))

        (testing "plain zstd reads the two images back to back, past the head"
          (is (= (sh-sha256 "cat \"$0\" \"$1\"" (fs/path dir "boot.img") (fs/path dir "root.img"))
                 (sh-sha256 "zstd -dc \"$0\"" path))))))))


(defn- feed!
  "IMAGE out of the pack through the install's own feed and a plain zstd, into a file."
  [path image out]
  (#'pack/feed-sink! path image ($ {:out (fs/file out)} zstd -dc) identity))


(defn- feed-failure [path image out]
  (try (feed! path image out) nil
       (catch clojure.lang.ExceptionInfo e
         [(ex-message e) (select-keys (ex-data e) [:image :slice])])))


(deftest the-install-feed-gives-each-image-back
  (with-pack*
    (fn [dir path]
      (doseq [[image file] [[:boot "boot.img"] [:root "root.img"]]]
        (let [back (fs/path dir (str "back-" file))]
          (feed! path image back)
          (is (= (sha256 (fs/path dir file)) (sha256 back))))))))


(deftest the-install-feed-names-a-damaged-slice
  (testing "damage zstd reads through: the feed stops right after the slice"
    (with-pack*
      (fn [dir path]
        (flip-byte! path (- (fs/size path) 10))
        (is (= ["Pack slice checksum mismatch" {:image :root :slice 3}]
               (feed-failure path :root (fs/path dir "back.img")))))))

  (testing "damage that kills zstd at once: the broken pipe is traced back to the slice"
    (with-pack*
      (fn [dir path]
        (let [boot-slice (get-in (pack/manifest path) [:boot :slices 0 :bytes])]
          (flip-byte! path (+ (* 64 1024) boot-slice))
          (is (= ["Pack slice checksum mismatch" {:image :root :slice 0}]
                 (feed-failure path :root (fs/path dir "back.img")))))))))


(deftest a-pack-cut-short-is-refused-before-any-read
  (with-pack*
    (fn [dir path]
      (let [short (str (fs/path dir "short.pack"))]
        ($! {:out (fs/file short)} head -c [(- (fs/size path) 1000)] [path])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not the size its head says"
                              (pack/check-head! short)))))))


(deftest a-damaged-slice-passes-the-size-check-and-fails-the-full-one
  (with-pack*
    (fn [_ path]
      (flip-byte! path (- (fs/size path) 10))
      (is (true? (pack/check-head! path)))
      (let [e (try (result-of!! (pack/validate! path)) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= "Pack slice checksum mismatch" (ex-message e)))
        (is (= {:image :root :slice 3} (select-keys (ex-data e) [:image :slice]))
            "the last slice")))))


(deftest an-old-format-pack-is-named-as-one
  (fs/with-temp-dir [dir {:prefix "pack-test-"}]
    (noise! (fs/path dir "boot.img") 1000)
    (let [old (str (fs/path dir "old.pack"))]
      ($! tar --zstd -cf [old] -C [dir] "boot.img")
      (is (nil? (pack/manifest old)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"old format"
                            (pack/check-head! old))))))



;; the install's own order, with the disk faked: the writes and the read-backs are flows
;; that only say they ran, and the second read-back fails so the flow stops before fsck

(deftest unpack-writes-both-images-before-it-reads-either-back
  (let [calls (atom [])
        seen  (atom nil)]
    (with-redefs [pack/check-head!             (constantly true)
                  pack/manifest                (constantly {:boot {:bytes 10} :root {:bytes 20}})
                  disk/require-block-device!   (constantly nil)
                  disk/partition->info         (constantly {:size-bytes 100})
                  pack/unpack-to-partition!    (fn [_ image partition]
                                                 (flow :unpack-to-partition
                                                   (swap! calls conj [:write image partition])
                                                   (str (name image) "-hash")))
                  pack/check-partition!        (fn [image partition bytes written]
                                                 (flow :check-partition
                                                   (swap! calls conj [:check image partition bytes written])
                                                   (when (= :root image)
                                                     (throw (ex-info "stop here" {:image image})))))]
      (let [unpack (pack/unpack! "a.pack" "/dev/boot" "/dev/root")]
        (task/start!! unpack)
        (reset! seen @unpack)))

    (is (= [[:write :boot "/dev/boot"]
            [:write :root "/dev/root"]
            [:check :boot "/dev/boot" 10 "boot-hash"]
            [:check :root "/dev/root" 20 "root-hash"]]
           @calls)
        "each read-back gets the hash its own write gave")
    (is (= :error (:state @seen)))
    (is (= {:error     :task/failed
            :message   "stop here"
            :image     :root
            :exception {:class "clojure.lang.ExceptionInfo"}}
           (:error @seen))
        "the read-back's own error, as the unpack's")
    (is (= 65 (get-in @seen [:progress :progress])) "the boot read-back earned its 65, the root one nothing")))
