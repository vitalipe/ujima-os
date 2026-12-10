(ns pipeline.desktop.native
  "The desktop's native pieces, compiled from the mirrored /ujima/desktop tree: the two Qt
   Quick hosts (the Files app, the shell) and the GTK chooser module. The image build compiles
   them INSIDE the chroot (aarch64 under qemu), with no device in the loop: every target's
   build-deps are installed once before the builds and purged once after; the Files app's
   declared runtime (os/apps/files/install.edn) is pinned manual so the purge keeps it — the
   Qt Quick runtime itself is core (the install stage), the shell's floor. A live `dev push
   desktop` compiles them on the device the same way, with the toolchain a dev image keeps;
   it installs nothing."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.fs :as fs]
            [lib.shell :refer [sh! sh?]]))


(def ^:private lib-dir "/ujima/desktop/lib")


(defn- build-qt-app!
  "cmake/ninja Release of the tree at SRC in a scratch build dir, the binary installed to BIN
   (its name = the CMake target's)."
  [src bin]
  (let [build (str "/tmp/ujima-" (fs/file-name bin) "-build")]
    (when (fs/exists? build) (fs/delete-tree build))
    (sh! :cmake "-S" src "-B" build "-G" "Ninja" "-DCMAKE_BUILD_TYPE=Release")
    (sh! :cmake "--build" build)
    (fs/create-dirs (fs/parent bin))
    (sh! :install "-m" "0755" (str build "/" (fs/file-name bin)) bin)
    (fs/delete-tree build)))


(def ^:private targets
  [{:name       "files app"
    :src        "/ujima/desktop/files"
    :marker     "CMakeLists.txt"
    :build-deps ["qt6-base-dev" "qt6-declarative-dev" "qt6-svg-dev" "cmake" "ninja-build" "g++"]
    :build!     #(build-qt-app! "/ujima/desktop/files" "/ujima/desktop/files/bin/ujima-files")}
   {:name       "shell"
    :src        "/ujima/desktop/shell"
    :marker     "CMakeLists.txt"
    :build-deps ["qt6-base-dev" "qt6-declarative-dev" "libxcb1-dev" "cmake" "ninja-build" "g++"]
    :build!     #(build-qt-app! "/ujima/desktop/shell" "/ujima/desktop/shell/bin/ujima-shell")}
   {:name       "chooser module"
    :src        "/ujima/desktop/chooser"
    :marker     "chooser.c"
    :build-deps ["libgtk-3-dev" "pkg-config" "gcc"]
    :build!     #(sh! :sh "/ujima/desktop/chooser/build.sh" lib-dir)}])


(defn- image-chroot?
  "qemu-static is injected into the chroot for a script's lifetime only — a device never has it."
  []
  (fs/exists? "/usr/bin/qemu-aarch64-static"))


(defn- installed? [pkg]
  (:ok? (sh? :dpkg "-s" pkg)))


(defn- runtime-deps [project]
  (:apt (edn/read-string (slurp (str project "/os/apps/files/install.edn")))))


(defn- secs [t0] (format "%.0fs" (/ (- (System/nanoTime) t0) 1e9)))


(defn build-deps
  "Every package the native builds need. A dev image keeps them, so a device can build too."
  []
  (vec (distinct (mapcat :build-deps targets))))


(defn require-toolchain!
  "Only the image build installs packages: a device must already hold the toolchain. Called
   before the mirror, so a refusal leaves the device as it was."
  []
  (when-not (image-chroot?)
    (when-let [missing (seq (remove installed? (build-deps)))]
      (throw (ex-info (str "this device cannot build the desktop's native pieces — missing: "
                           (str/join " " missing)
                           "\ninstall them once:  sudo apt-get install -y --no-install-recommends "
                           (str/join " " (build-deps)))
                      {:missing (vec missing)})))))


(defn build!
  [project]
  (require-toolchain!)
  (let [present (filter #(fs/exists? (str (:src %) "/" (:marker %))) targets)
        missing (remove installed? (distinct (mapcat :build-deps present)))
        t0      (System/nanoTime)]
    (doseq [{:keys [name src]} (remove (set present) targets)]
      (println "native:" name "— no source at" src ", nothing to build"))
    (when (seq missing)
      (when-not (seq (fs/glob "/var/lib/apt/lists" "*Packages"))
        (sh! :apt-get "update"))
      ;; the Files app's runtime rides along explicitly (= manual), so the purge can't take it
      (apply sh! :apt-get "install" "-y" "--no-install-recommends" (concat (runtime-deps project) missing))
      (println "native: build-deps installed in" (secs t0)))

    (doseq [{:keys [name build!]} present]
      (let [t1 (System/nanoTime)]
        (build!)
        (println "native:" name "built in" (secs t1))))

    (when (seq missing)
      (let [t2 (System/nanoTime)]
        ;; the dev headers and whatever only they pulled in go; the runtimes above are manual
        (apply sh! :apt-get "purge" "-y" "--auto-remove" missing)
        (println "native: build-deps purged in" (secs t2))))))
