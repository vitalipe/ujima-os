(ns ujima.pack-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [lib.shell :refer [$ $! sh!]]
            [lib.task :as task]
            [lib.task.timeline :as timeline]
            [ujima.pack :as pack]))


;; the format, through the real writer and the real zstd and split: two files of noise
;; stand in for the images, and a 1 MiB slice makes one slice of boot and four of root

(def ^:private slice (* 1024 1024))

(def ^:private image-facts {:version "v0.0.0-test" :platform "rpi"})

;; whole 4 KiB blocks, as a partition's image is: the read-back is direct I/O
(def ^:private boot-bytes (* 74 4096))
(def ^:private root-bytes (* 855 4096))


(defn- run!!
  "The flow's :done value, or its error thrown."
  [flow]
  (let [tl (task/run!! flow)]
    (if (= :done (timeline/timeline->state tl))
      (:payload (timeline/timeline->last-of-type tl (:id flow) :done))
      (throw (:error (:payload (timeline/timeline->last-of-type tl (:id flow) :error)))))))


(defn- noise! [path bytes]
  ($! {:out (fs/file path)} head -c [bytes] "/dev/urandom"))


(defn- sha256 [path]
  (first (str/split ($! sha256sum [path]) #"\s+")))


(defn- with-pack* [f]
  (fs/with-temp-dir [dir {:prefix "pack-test-"}]
    (noise! (fs/path dir "boot.img") boot-bytes)
    (noise! (fs/path dir "root.img") root-bytes)
    (let [path (str (fs/path dir "t.pack"))]
      (run!! (pack/write! {:boot        (fs/path dir "boot.img")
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
        (is (true? (pack/validate! path)))
        (is (= {:slices 5} (run!! (pack/verify! path))))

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


(deftest an-image-is-written-and-read-back
  (with-pack*
    (fn [dir path]
      (let [partition (fs/path dir "partition")]
        (#'pack/unpack-to-partition! path :root partition identity (fn []))
        (is (= (sha256 (fs/path dir "root.img")) (sha256 partition)))

        (testing "a medium that does not keep what it was given"
          (let [e (try (#'pack/unpack-to-partition! path :root partition identity
                                                    #(flip-byte! partition 5000))
                       nil
                       (catch clojure.lang.ExceptionInfo e e))]
            (is (str/starts-with? (ex-message e) "The partition does not hold what was written"))
            (is (= :root (:image (ex-data e))))
            (is (not= (:written (ex-data e)) (:read-back (ex-data e))))))))))


(deftest a-pack-cut-short-is-refused-before-any-read
  (with-pack*
    (fn [dir path]
      (let [short (str (fs/path dir "short.pack"))]
        ($! {:out (fs/file short)} head -c [(- (fs/size path) 1000)] [path])
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not the size its head says"
                              (pack/validate! short)))))))


(deftest a-damaged-slice-passes-the-size-check-and-fails-the-full-one
  (with-pack*
    (fn [_ path]
      (flip-byte! path (- (fs/size path) 10))
      (is (true? (pack/validate! path)))
      (let [e (try (run!! (pack/verify! path)) nil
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
                            (pack/validate! old))))))


(deftest split-parts-join-back-to-the-pack
  (with-pack*
    (fn [dir path]
      (let [cap   (* 2 1024 1024)
            parts (:parts (run!! (pack/split! path cap)))
            back  (str (fs/path dir "back.pack"))]
        (is (< 1 (count parts)))
        (is (every? #(<= (:bytes %) cap) parts))
        (is (= (mapv :bytes parts) (mapv #(fs/size (:file %)) parts)))
        (is (str/ends-with? (:file (first parts)) "t.pack.01"))

        ($! sh -c "cat \"$0\".?? > \"$1\"" [path] [back])
        (is (= (sha256 path) (sha256 back)))
        (is (= {:slices 5} (run!! (pack/verify! back))))

        (testing "a second split does not write over the parts"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already there"
                                (run!! (pack/split! path cap)))))))))


(deftest parts-cut-on-slice-boundaries-under-the-cap
  (let [slices [{:bytes 40} {:bytes 40} {:bytes 40} {:bytes 10}]]
    (is (= [90 50] (pack/parts 10 slices 100)) "the head rides in the first part")
    (is (= [140] (pack/parts 10 slices 1000)))
    (is (= [10 40 40 40 10] (pack/parts 10 slices 45)) "a head that fits with no slice")
    (is (thrown? clojure.lang.ExceptionInfo (pack/parts 10 slices 39)))))
