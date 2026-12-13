(ns tools.cmd.stage
  "bb stage <target>: the package snapshot this checkout builds with, then a working image.
   bb stage <target> image: a working image from the pinned vendor image and the package snapshot.
   bb stage <target> apt pull | build | publish: get that snapshot, extend or remake it, put it
   on GitHub.

   Base (fetch + snapshot + `os script install`, cached under out/cache/, named after what
   it is made of) -> copy to out/ujima-<branch>-<commit>.img. Fetch lives here because the
   base build is its only caller."
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [babashka.fs :as fs]
    [babashka.process :as p]
    [lib.cli :as lib-cli]
    [lib.task.flow :refer [flow]]
    [lib.shell :refer [sh! require-root! $!]]
    [ujima.linux.disk :as linux-disk]
    [ujima.linux.disk.loop :as loopback]
    [build.image :as image]
    [build.packages :as packages]))


(defn- sha256-of [path]
  (-> (sh! :sha256sum (str path)) (str/split #"\s+") first))


(defn- decompress! [src out]
  (let [s   (str src)
        out (str out)]
    (cond
      (str/ends-with? s ".xz")  (p/shell {:out (io/file out)} "xz"   "-dc" s)
      (str/ends-with? s ".gz")  (p/shell {:out (io/file out)} "gzip" "-dc" s)
      (str/ends-with? s ".zip") (p/shell {:out (io/file out)} "unzip" "-p" s)
      (str/ends-with? s ".img") (fs/copy s out {:replace-existing true})
      :else (throw (ex-info "Unknown image extension (expected .img/.img.xz/.gz/.zip)" {:src s})))))


(defn- fetch!
  "Returns a task that downloads `url` -> verifies optional `sha256` (of the compressed
   file) -> decompresses -> `out`."
  [{:keys [url out sha256]}]
  (flow :stage/fetch
    (fs/with-temp-dir [dir {:prefix "ujima-fetch-"}]
      (let [dl (str (fs/path dir (fs/file-name url)))]
        (progress! 5 "downloading")
        ($! curl -fsSL --output [dl] (str url))
        (progress! 60 "downloaded")
        (when sha256
          (progress! 65 "verifying checksum")
          (let [actual (sha256-of dl)]
            (when-not (= sha256 actual)
              (error! :error/sha256-mismatch (str "sha256 mismatch: expected " sha256 " got " actual)))))
        (progress! 70 "decompressing")
        (decompress! dl out)
        (progress! 100 "done")
        {:out (str out)}))))


;; Pinned base images, keyed by platform. Keep entries reproducible: dated URL +
;; sha256 of the .xz.
(def targets
  {"rpi"
   {:url    "https://downloads.raspberrypi.com/raspios_lite_arm64/images/raspios_lite_arm64-2026-04-14/2026-04-13-raspios-trixie-arm64-lite.img.xz"
    :sha256 "5c9caff670594eb43b68afee2a156198cb4e4f58e5dec724b4520c53c0ab5aba"}
   ;; "x86" {:url .. :sha256 ..}  ;; TODO: source undecided
   })


(def ^:private vendor-dir "out/cache")
(def ^:private out-dir    "out")


(declare expand-root!)


(defn- git [& args] (apply sh! :git args))


(defn- sanitize [s] (str/replace s #"[^A-Za-z0-9._-]" "-"))


(defn- stage-img-name []
  (let [branch (sanitize (git "rev-parse" "--abbrev-ref" "HEAD"))
        commit (git "rev-parse" "--short" "HEAD")
        dirty  (when-not (str/blank? (git "status" "--porcelain" "--untracked-files=no")) "-dirty")]
    (str "ujima-" branch "-" commit dirty ".img")))


(defn- pinned [target]
  (or (get targets target)
      (throw (ex-info (str "Unknown stage target: " target)
                      {:target target :available (vec (keys targets))}))))


(defn- sha256-str [s]
  (let [d (java.security.MessageDigest/getInstance "SHA-256")]
    (str/join (map #(format "%02x" %) (.digest d (.getBytes s "UTF-8"))))))


(defn- install-inputs []
  (sort (concat ["os/pipeline/install/script.clj" "os/build/deps-pin.edn" "os/build/vendor/bb-aarch64"]
                (map str (fs/glob "os/apps" "*/install.edn")))))


(defn- base-key
  "What a base is made of: the vendor image, the snapshot's lists and what `install` reads."
  [target vendor-sha256]
  (subs (sha256-str (str vendor-sha256 "\n"
                         (packages/lists-hash (packages/snapshot target)) "\n"
                         (apply sh! :sha256sum (install-inputs))))
        0 12))


(defn- base-img [target]
  (let [{:keys [url sha256]} (pinned target)
        vendor (str/replace (str (fs/file-name url)) #"\.img(\.(xz|gz|zip))?$" "")]
    (str (fs/path vendor-dir (str vendor "-" (base-key target sha256) ".img")))))


(defn- from-snapshot! [target img]
  (packages/unpack! target img)
  (image/script! {:img img :script "aptmask"}))


(defn- extending-snapshot! [target img]
  (packages/unpack! target img)
  (image/script! {:img img :script "aptopen"}))


(defn- from-archives! [img]
  (image/script! {:img img :script "aptfresh"}))


(defn- build-base!
  "Fetch the vendor image, PREPARE! its apt (the snapshot, closed or open, or fresh lists) and bake `install`
   (packages + bb) into it. Built beside OUT and moved into place only on success, so a
   failed install never leaves a poisoned cache."
  [{:keys [url sha256]} out prepare!]
  (require-root!)                       ; chroot install needs root — fail before the download
  (fs/create-dirs (fs/parent out))
  (let [tmp (str out ".building")]
    (fs/delete-if-exists tmp)
    (lib-cli/run-and-display! (fetch! {:url url :out tmp :sha256 sha256}))
    ;; grow the rootfs BEFORE the install script runs: the app packages (libreoffice, chromium,
    ;; inkscape, …) and the fetched TurboWarp payload install into THIS image, and the stock
    ;; raspios root (~2.4G) can't hold them. HARD CAP at the 10GiB A/B root slot
    ;; (ujima.device.ab.autoboot.partitions, MiB 10240): `pack` dd's this partition RAW into
    ;; root.img and `from-pack` writes it into that slot — anything bigger overflows it (broken
    ;; pipe). 10G here = a ~9.5GiB root partition (the image minus the ~512MiB boot), which fits
    ;; the slot with margin; the rootfs only uses ~4.4G so there's ample install headroom. A
    ;; fresh decompress needs no e2fsck gate (-f).
    (expand-root! tmp "10G")
    (prepare! tmp)
    (image/script! {:img tmp :script "install"})
    (fs/move tmp out {:replace-existing true})))


(defn- ensure-base! [target]
  (let [base (base-img target)]
    (if (fs/exists? base)
      (println "base cached ->" base)
      (build-base! (pinned target) base (partial from-snapshot! target)))
    base))


(defn- expand-root!
  "Grow the staged image + its root partition (raspios p2) to `size` so the chroot scripts have
   room — the stock raspios root is ~2.4G and fills once the desktop packages (i3/X/GTK) land.
   resize2fs is command-remapped (config/tools.local.edn) to a trixie-capable e2fsprogs; the host's
   own is too old for trixie's ext4. -f skips the e2fsck gate (fresh copy of the cached vendor)."
  [img size]
  ($! truncate -s [size] [img])
  (loopback/with-loopback-device [dev img]
    (let [root (last (linux-disk/device->partitions dev))]
      ($! parted -s [dev] "resizepart" "2" "100%")
      ($! partprobe [dev])
      ($! resize2fs -f [root]))))


(defn stage!
  "A working image: the cached base copied to out/, with the snapshot unpacked and the mask
   put in again, so the later scripts find what changed in either since the base was made."
  [target _opts]
  (require-root!)
  (packages/require-snapshot! target)
  (let [base (ensure-base! target)
        out  (str (fs/path out-dir (stage-img-name)))]
    (fs/create-dirs out-dir)
    (println "copy ->" out)
    ($! cp --sparse=always [base] [out])
    (from-snapshot! target out)
    (println "staged ->" out)
    {:out out}))


(declare ensure-snapshot!)


(defn stage-all!
  "The snapshot this checkout builds with, pulled when needed, then a working image."
  [target opts]
  (require-root!)
  (ensure-snapshot! target)
  (stage! target opts))


;; ── the package snapshot ─────────────────────────────────────────────────────

(defn- github-repo []
  (let [origin (git "remote" "get-url" "origin")]
    (or (second (re-find #"github\.com[:/](.+?)(?:\.git)?$" origin))
        (throw (ex-info "origin is not a GitHub remote" {:origin origin})))))


;; a snapshot is published on a git tag <prefix>-<n>, on the commit that changed the packages
(def ^:private apt-tags {"rpi" "rpi-os-apt"})


(defn- snapshot-tag
  "The nearest snapshot tag behind this checkout, or nil."
  [target]
  (let [{:keys [exit out]} (p/shell {:out :string :err :string :continue true}
                                    "git" "describe" "--tags" "--abbrev=0"
                                    "--match" (str (get apt-tags target) "-*"))]
    (when (zero? exit)
      (str/trim out))))


(defn- pull-snapshot! [target]
  (require-root!)
  (pinned target)
  (let [tag (or (snapshot-tag target)
                (lib-cli/user-error!
                  (str "no package snapshot tag (" (get apt-tags target) "-*) behind this commit"
                       " — make one: bb stage " target " apt build --fresh")
                  {:target target}))
        url (str "https://github.com/" (github-repo) "/releases/download/" tag
                 "/" (fs/file-name (packages/snapshot target)))
        tmp (str (packages/snapshot target) ".pulling")]
    (fs/create-dirs (fs/parent tmp))
    (println "pull" url)
    ($! curl -fL --output [tmp] [url])
    (packages/replace! target tmp tag)))


(defn- ensure-snapshot!
  "Pull this checkout's snapshot unless the one here is already it, or was made here."
  [target]
  (let [tag  (snapshot-tag target)
        have (packages/pulled-from target)]
    (cond
      (not (fs/exists? (packages/snapshot target))) (pull-snapshot! target)
      (nil? have) (println "package snapshot: made on this machine, kept"
                           (if tag (str "(this checkout's tag: " tag ")") "(no tag behind this checkout)"))
      (= have tag) (println "package snapshot:" tag)
      :else (pull-snapshot! target))))


(defn- apt-build!
  "A whole dev build with downloads allowed, saved before its last apt step: the snapshot
   here plus whatever the scripts now install beyond it, or with --fresh a new one from the
   archives as they are now. Leaves the dev image it was recorded from."
  [target {:keys [fresh]}]
  (when-not fresh
    (packages/require-snapshot! target))
  (let [pin (pinned target)
        out (str (fs/path out-dir (str/replace (stage-img-name) #"\.img$" "-dev.img")))]
    (build-base! pin out (if fresh from-archives! (partial extending-snapshot! target)))
    (image/apply! {:img out :dev true :save-packages true
                   :image {:platform target :base pin}})
    (println "dev image ->" out)))


;; GitHub's limit for one release file
(def ^:private max-snapshot-bytes (* 2 1024 1024 1024))


(defn- published-numbers [prefix]
  (->> (str/split-lines (git "ls-remote" "--tags" "origin" (str prefix "-*")))
       (keep #(second (re-find (re-pattern (str "refs/tags/" prefix "-(\\d+)$")) %)))
       (map parse-long)))


(defn- apt-publish!
  "Put the snapshot made here on GitHub, on the next snapshot tag, created at this commit.
   Never pushes code: the commit must already be there. Runs as the user, whose gh login it uses."
  [target]
  (let [prefix (get apt-tags target)
        snap   (packages/snapshot target)
        sha    (git "rev-parse" "HEAD")
        stop!  #(lib-cli/user-error! % {:snapshot snap})]
    (when-not (fs/exists? snap)
      (stop! (str "no package snapshot at " snap)))
    (when-let [tag (packages/pulled-from target)]
      (stop! (str "the snapshot here is " tag ": already published")))
    (when (>= (fs/size snap) max-snapshot-bytes)
      (stop! "the snapshot is over GitHub's 2 GiB limit for one file"))
    (when-not (str/blank? (git "status" "--porcelain" "--untracked-files=no"))
      (stop! "uncommitted changes: commit and push what the snapshot was built from first"))
    (git "fetch" "--quiet" "origin")
    (when (str/blank? (git "branch" "-r" "--contains" sha))
      (stop! "this commit is not on GitHub: push it first"))
    (let [here (git "tag" "--points-at" sha "--list" (str prefix "-*"))]
      (when-not (str/blank? here)
        (stop! (str "this commit already carries " (first (str/split-lines here))))))
    (let [tag (str prefix "-" (inc (reduce max 0 (published-numbers prefix))))]
      (println "publish" snap "->" tag "at" (subs sha 0 7))
      (p/shell {:inherit true} "gh" "release" "create" tag snap
               "--repo" (github-repo) "--target" sha "--prerelease" "--title" tag
               "--notes" "The apt package snapshot UjimaOS builds with, from this commit on. Not a product release.")
      (git "fetch" "--quiet" "origin" "tag" tag)
      (packages/mark-pulled! target tag)
      (println "published ->" tag))))


;; ── the CLI ─────────────────────────────────────────────────────────────────

(defn- target-cli [target]
  {"all"
   {:usage (str "Usage: stage " target)
    :target #(stage-all! target %)
    :spec {}}

   "image"
   {:usage (str "Usage: stage " target " image")
    :target #(stage! target %)
    :spec {}}

   "apt"
   {"pull"
    {:usage (str "Usage: stage " target " apt pull")
     :target (fn [_] (pull-snapshot! target))
     :spec {}}

    "publish"
    {:usage (str "Usage: stage " target " apt publish")
     :target (fn [_] (apt-publish! target))
     :spec {}}

    "build"
    {:usage (str "Usage: stage " target " apt build [--fresh]")
     :target #(apt-build! target %)
     :spec {:fresh {:coerce :boolean
                    :desc "New lists from the archives: every package moves to today's version"}}}}})


(def cli
  {"stage" (into {} (map (juxt identity target-cli)) (keys targets))})
