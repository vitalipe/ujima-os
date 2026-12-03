(ns tools.cmd.pack
  (:require
    [babashka.fs           :as fs]
    [lib.cli               :as cli]
    [lib.edn               :as edn]
    [ujima.linux.disk      :refer [block-device? device->partitions]]
    [lib.shell             :refer [require-root!]]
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


(defn split-pack! [{:keys [ujima-pack-path cap]}]
  (let [{:keys [parts]} (cli/run-and-display! (pack/split! ujima-pack-path cap))]
    (doseq [{:keys [file bytes]} parts]
      (println (format "%14d  %s" bytes file)))))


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
