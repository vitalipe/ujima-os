(ns tools.cmd.pack
  (:require
    [babashka.fs           :as fs]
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


(defn print-pack-meta! [{:keys [ujima-pack-path format]}]
  (let [meta (pack/manifest ujima-pack-path)]
    (println (case format 
               "edn" (pr-str meta)
               "json" (edn/edn->json meta)))))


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
    {:usage "Usage: pack meta <pack> [--format edn|json]"
     :target print-pack-meta!
     :args [:ujima-pack-path]
     :spec {:ujima-pack-path {:desc "Ujima pack path" :require true}
            :format {:desc "Output format: edn or json"
                     :default "edn"
                     :validate #{"edn" "json"}}}}}})
