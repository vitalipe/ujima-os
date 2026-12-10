(ns integration.fixtures
  "Synthetic .pack artifacts for the integration suite.

   A pack is a head + the slices of a boot and a root image, written by pack/write! — the
   build's own writer. Nothing in the install path boots or inspects OS content, so the
   images only have to satisfy what that path actually touches: validate!'s head and size, a
   dd into the slot partitions, e2fsck + resize2fs on root,
   and a mounted /etc/passwd for the per-slot settings chown (autoboot/rootfs-owner). Boot needs
   no content at all — cmdline! writes cmdline.txt itself.

   So the whole fixture is an empty vfat plus an ext4 holding one file. mkfs.vfat -C and mke2fs -d
   both build images without mounting them, so this needs no root — only the test does, for the
   loop device.

   runtime-pack! is the one exception: its root also runs this checkout's runtime, for tests
   that chroot a slot and talk to its ujimactl."

  (:require [babashka.fs :as fs]
            [clojure.string :as str]

            [lib.shell  :refer [$!]]
            [lib.task   :as task]
            [lib.task.timeline :as timeline]
            [ujima.pack :as pack]))


(def passwd
  ;; the only rootfs content the install path reads: rootfs-owner looks up ujima's uid:gid here
  (str "root:x:0:0:root:/root:/bin/bash\n"
       "ujima:x:1000:1000:Ujima:/home/ujima:/bin/bash\n"))


(def image-facts
  ;; frozen — the manifest's :image for a synthetic pack
  {:version  "v0.0.0-fixture"
   :platform "rpi"
   :built-at "2026-01-01T00:00:00Z"
   :dev      false
   :base     {:url "fixture" :sha256 "fixture"}})


(defn- pack-of!
  "Write a pack to `path` whose root is ROOT-SIZE and holds /etc/passwd plus whatever
   POPULATE! (fn [root-tree]) adds."
  [path root-size populate!]
  (fs/with-temp-dir [work {:prefix "integration-fixture-"}]
    (let [root-tree  (fs/path work "root")
          boot-image (fs/path work "boot.img")
          root-image (fs/path work "root.img")]

      (fs/create-dirs (fs/path root-tree "etc"))
      (spit (str (fs/path root-tree "etc/passwd")) passwd)
      (populate! root-tree)

      ;; deliberately tiny — both are dd'd into far larger slot partitions (512 MiB boot,
      ;; 10 GiB root) and install grows root to fill its partition with resize2fs
      ($! :mkfs.vfat -C [boot-image] 32768)  ;; 1 KiB blocks -> 32 MiB
      ($! mke2fs -q -t "ext4" -d [root-tree] -F [root-image] [root-size])

      ;; frozen :packed-at; the slice entries are computed, so they stay honest
      (let [timeline (task/run!! (pack/write! {:boot      boot-image
                                               :root      root-image
                                               :image     image-facts
                                               :packed-at "2026-01-01T00:00:00Z"}
                                              path))]
        (when-not (= :done (timeline/timeline->state timeline))
          (throw (ex-info "fixture pack was not written" {:timeline timeline}))))))
  path)


(defn pack!
  "Write a minimal valid Ujima pack to `path`, and return `path`."
  [path]
  (pack-of! path "128M" (fn [_root-tree])))


;; os/pipeline/runtime/bin/ujimactl in bb, because this root carries no /bin/sh
(def ^:private ujimactl
  (str "#!/usr/local/bin/bb\n"
       "(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])\n"
       "(let [cp (str/join \":\" (cons \"src\" (map str (fs/glob \"/ujima/m2\" \"*.jar\"))))]\n"
       "  (System/exit (:exit (apply p/shell {:dir \"/ujima/runtime\" :continue true}\n"
       "                             \"/usr/local/bin/bb\" \"-cp\" cp \"-m\" \"ujima.ujimactl\"\n"
       "                             *command-line-args*))))\n"))


(defn- install-runtime!
  "What the image build puts in a root for ujimactl, on the HOST's architecture: the bb
   running this test (static), runtime/src, its config and the jars on our classpath."
  [root-tree]
  (let [at   #(fs/path root-tree %)
        jars (->> (str/split (System/getProperty "java.class.path") #":")
                  (filter #(str/ends-with? % ".jar")))]
    (doseq [dir ["usr/local/bin" "usr/bin" "dev" "proc" "sys"
                 "ujima/settings" "ujima/m2" "ujima/runtime/config"]]
      (fs/create-dirs (at dir)))
    (fs/copy (fs/real-path "/proc/self/exe") (at "usr/local/bin/bb"))
    (spit (str (at "usr/local/bin/ujimactl")) ujimactl)
    (doseq [bin ["usr/local/bin/bb" "usr/local/bin/ujimactl"]]
      (fs/set-posix-file-permissions (at bin) "rwxr-xr-x"))
    (fs/copy-tree "runtime/src" (at "ujima/runtime/src"))
    (fs/copy "runtime/config/ujimad.edn" (at "ujima/runtime/config/ujimad.edn"))
    (doseq [jar jars]
      (fs/copy jar (at (str "ujima/m2/" (fs/file-name jar)))))))


(defn runtime-pack!
  "pack!, with a root whose /usr/local/bin/ujimactl runs this checkout's runtime."
  [path]
  (pack-of! path "256M" install-runtime!))
