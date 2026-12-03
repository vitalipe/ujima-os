(ns tools.cmd.pack
  (:require
    [babashka.fs           :as fs]
    [clojure.string        :as str]
    [lib.cli               :as cli]
    [lib.edn               :as edn]
    [ujima.linux.disk      :refer [block-device? device->partitions]]
    [lib.shell             :refer [$! require-root!]]
    [ujima.linux.sudo      :refer [sudo$!]]
    [ujima.linux.disk.loop :as loopback]
    [ujima.linux.disk.mount :as mount]
    [ujima.pack            :as pack]))


(defn- trim!
  "Discard the free blocks — a deleted file's bytes stay in them and would ship in the pack."
  [dev]
  (let [[boot root] (device->partitions dev)]
    (mount/with-mounted-vfat [mnt boot] (sudo$! fstrim [mnt]))
    (mount/with-mounted-ext4 [mnt root] (sudo$! fstrim [mnt]))))


(defn make!
  "Pack an os image into a .pack. `src` is a 2-partition medium — an .img file
   (loopback-attached, trimmed first) or a block device, detected explicitly."
  [{:keys [src out]}]
  (require-root!)
  (cond
    (block-device? src)
    (cli/run-and-display! (pack/pack! src out))

    ;; run in here: pack! only returns a task, and the loop device is gone once this form returns
    (fs/regular-file? src)
    (loopback/with-loopback-device [dev src]
      (trim! dev)
      (cli/run-and-display! (pack/pack! dev out)))

    :else
    (throw (ex-info "pack source must be an .img file or a block device"
                    {:src src}))))


(defn validate-pack!
  "The full check: the head, the size, then every slice against its checksum."
  [{:keys [ujima-pack-path]}]
  (cli/run-and-display! (pack/validate! ujima-pack-path))
  (println "ok"))


(defn- part-sizes
  "HEAD + SLICES cut on slice boundaries into parts of at most CAP bytes; the head rides in
   the first part."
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


(defn split-pack!
  "Cut the pack on slice boundaries into <pack>.01, <pack>.02 … of at most `cap` bytes
   each. `cat` of the parts, in order, is the pack again."
  [{:keys [ujima-pack-path cap]}]
  (pack/check-head! ujima-pack-path)
  (let [path   (fs/absolutize ujima-pack-path)
        mf     (pack/manifest path)
        slices (mapcat #(get-in mf [% :slices]) [:boot :root])
        ;; check-head! has just held the file's size to the head + its slices
        head   (- (fs/size path) (reduce + (map :bytes slices)))
        sizes  (part-sizes head slices cap)
        stale  (fs/glob (fs/parent path) (str (fs/file-name path) ".[0-9][0-9]"))]
    (when (> (count sizes) 99)
      (throw (ex-info "More than 99 parts — raise the cap" {:parts (count sizes)})))
    (when (seq stale)
      (throw (ex-info "Parts of this pack are already there — remove them first"
                      {:parts (mapv str stale)})))
    (doseq [[i bytes offset] (map vector (range) sizes (reductions + 0 sizes))]
      (let [file (format "%s.%02d" path (inc i))]
        ($! dd {:if path :of file :bs "4M" :iflag "skip_bytes,count_bytes"
                :skip offset :count bytes :status "none"})
        (println (format "%14d  %s" bytes file))))))


(defn- size [bytes]
  (if (>= bytes 1e9)
    (format "%.2f GB" (/ bytes 1e9))
    (format "%.1f MB" (/ bytes 1e6))))


(defn- minute [instant]
  (try
    (-> (java.time.Instant/parse instant)
        (.atZone java.time.ZoneOffset/UTC)
        (.format (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm 'UTC'")))
    (catch Exception _ (str instant))))


(defn- print-summary!
  "What a person asks of a pack: which build it is, how big, and whether the file is whole."
  [path mf]
  (let [{:keys [version dev platform base built-at]} (:image mf)
        rows     (mapv (fn [image]
                         (let [{:keys [bytes slices]} (get mf image)]
                           [(name image) bytes (reduce + (map :bytes slices)) (count slices)]))
                       [:boot :root])
        total    (into ["total"] (apply map + (map rest rows)))
        row      (fn [[label image packed slices]]
                   (format "  %-6s %9s    %9s   %6d" label (size image) (size packed) slices))
        expected (pack/expected-bytes path)
        actual   (fs/size path)]
    (println (str "UjimaOS " version " — " (if dev "dev" "release") " build, " platform))
    (println "  built  " (minute built-at))
    (println "  packed " (minute (:packed-at mf)))
    (println "  base   " (last (str/split (str (:url base)) #"/")))
    (println)
    (println "             image  in the pack   slices")
    (run! (comp println row) rows)
    (println (str (row total) "   of " (size (:slice-bytes mf)) " each"))
    (println)
    (println (str "  file    "
                  (cond
                    (= actual expected) (format "%,d bytes, complete" actual)
                    (< actual expected) (format "%,d of %,d bytes — the first part of a split pack, or cut short"
                                                actual expected)
                    :longer             (format "%,d bytes, %,d more than its head says"
                                                actual (- actual expected)))
                  " — pack format " (:pack-version mf)))))


(defn print-pack-meta! [{:keys [ujima-pack-path] fmt :format}]
  (let [meta (pack/manifest ujima-pack-path)]
    (case fmt
      "edn"   (println (pr-str meta))
      "json"  (println (edn/edn->json meta))
      "human" (if meta
                (print-summary! ujima-pack-path meta)
                ;; no head: check-head! says whether it is an old pack or no pack at all
                (pack/check-head! ujima-pack-path)))))


;; ── the CLI ─────────────────────────────────────────────────────────────────

(def cli
  {"pack"
   {"make"
    {:usage "Usage: pack <img|blockdev> <out-pack>"
     :target make!
     :args [:src :out]
     :spec {:src {:desc "Source OS image file or block device" :require true}
            :out {:desc "Output .pack path" :require true}}}

    "validate"
    {:usage "Usage: pack validate <pack>"
     :target validate-pack!
     :args [:ujima-pack-path]
     :spec {:ujima-pack-path {:desc "Ujima pack path" :require true}}}

    "split"
    {:usage "Usage: pack split <pack> [--cap <bytes>]"
     :target split-pack!
     :args [:ujima-pack-path]
     :spec {:ujima-pack-path {:desc "Ujima pack path" :require true}
            :cap {:coerce :long
                  :default 2000000000
                  :desc "Largest part, in bytes; parts are <pack>.01, <pack>.02 …"}}}

    "meta"
    {:usage "Usage: pack meta <pack> [--format human|edn|json]"
     :target print-pack-meta!
     :args [:ujima-pack-path]
     :spec {:ujima-pack-path {:desc "Ujima pack path" :require true}
            :format {:desc "Output format: human, edn or json"
                     :default "human"
                     :validate #{"human" "edn" "json"}}}}}})
