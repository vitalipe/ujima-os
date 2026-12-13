(ns build.packages
  "The package snapshot: one tar of an image's apt lists and downloaded package files.
   Every build installs from it; `bb stage <target> apt` pulls, extends, remakes or publishes it. Host-side."
  (:require
    [clojure.string :as str]
    [babashka.fs :as fs]
    [babashka.process :as p]
    [lib.shell :refer [$! sh!]]
    [ujima.linux.disk       :as linux-disk]
    [ujima.linux.disk.loop  :as loopback]
    [ujima.linux.disk.mount :as mount]))


(defn snapshot
  "Where TARGET's snapshot lives on this machine."
  [target]
  (str "out/cache/" target "/packages-snapshot.tar"))


(defn- tag-file [target] (str (snapshot target) ".tag"))

(def ^:private lists    "var/lib/apt/lists")
(def ^:private archives "var/cache/apt/archives")


(defn require-snapshot! [target]
  (when-not (fs/exists? (snapshot target))
    (throw (ex-info (str "no package snapshot at " (snapshot target)
                         " — pull one (bb stage " target " apt pull) or make one (bb stage "
                         target " apt build --fresh)")
                    {:snapshot (snapshot target)}))))


(defn- with-root* [img f]
  (loopback/with-loopback-device [dev img]
    (mount/with-mounted-ext4 [mnt (last (linux-disk/device->partitions dev))]
      (f (str mnt)))))


(defn unpack! [target img]
  (with-root* img
    (fn [root]
      ($! tar -xf (snapshot target) -C [root]))))


(defn pulled-from
  "The tag TARGET's snapshot here was pulled from; nil for one made or extended on this machine."
  [target]
  (when (and (fs/exists? (snapshot target)) (fs/exists? (tag-file target)))
    (str/trim (slurp (tag-file target)))))


(defn mark-pulled!
  "Record that the snapshot here is TAG's. out/cache is root's; a caller that is not root
   goes through sudo."
  [target tag]
  (let [note (tag-file target)]
    (if (fs/writable? (fs/parent note))
      (spit note (str tag "\n"))
      (p/shell {:in (str tag "\n") :out :string} "sudo" "tee" note))))


(defn replace!
  "FILE becomes TARGET's snapshot, pulled from TAG (nil: made here); the one it replaces is
   kept as .previous."
  [target file tag]
  (let [snap (snapshot target)]
    (fs/delete-if-exists (tag-file target))
    (when (fs/exists? snap)
      (fs/move snap (str snap ".previous") {:replace-existing true}))
    (fs/move file snap)
    (when tag
      (mark-pulled! target tag))
    (println "package snapshot ->" snap)))


(defn- files [tar]
  (set (str/split-lines (sh! :tar "-tf" tar))))


(defn lists-hash
  "sha256 of the lists in the snapshot file TAR: they decide every version."
  [tar]
  (first (str/split (sh! :sh "-c" (str "tar -xOf " tar " " lists " | sha256sum"))
                    #"\s+")))


(defn save!
  "IMG's lists and package files become TARGET's snapshot. One they add nothing to stays as
   it is."
  [target img]
  (let [snap (snapshot target)
        tmp  (str snap ".saving")]
    (fs/create-dirs (fs/parent snap))
    (with-root* img
      (fn [root]
        ($! tar -cf [tmp] -C [root] --sort=name --exclude=partial --exclude=lock
            [lists] [archives])))
    (let [had   (if (fs/exists? snap) (files snap) #{})
          now   (files tmp)
          added (sort (filter #(str/ends-with? % ".deb") (remove had now)))]
      (if (and (= had now) (= (lists-hash snap) (lists-hash tmp)))
        (do (fs/delete tmp)
            (println "package snapshot: nothing new, kept" snap))
        (do (println "package snapshot:" (count added) "new package files")
            (doseq [f added]
              (println " " (fs/file-name f)))
            (replace! target tmp nil))))))
