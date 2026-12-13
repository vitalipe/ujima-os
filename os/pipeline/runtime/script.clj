(ns pipeline.runtime.script
  "Runs INSIDE the target chroot as root, and is the live `dev push runtime` deploy path.
   Stages the runtime/ source tree and its deployment config into /ujima/runtime and installs
   its two entry points, ujimad and ujimactl. The installer runs from this deploy too. The
   systemd unit that runs ujimad lives in the ujimaify stage."
  (:refer-clojure :exclude [run!])
  (:require [lib.shell :refer [$! with-console-out]]
            [babashka.fs :as fs]
            [build.files :as files]
            [build.schema :as schema]))


(defn run! [{:keys [project]}]
  (with-console-out
    (let [dst "/ujima/runtime"]
      (fs/create-dirs (str dst "/config"))

      ;; clean-mirror src ONLY — config is copied, never rm'd, so a hand-dropped
      ;; ujimad.local.edn survives pushes
      ($! rm -rf (str dst "/src"))
      ($! cp -a (str project "/runtime/src")              (str dst "/"))
      ($! cp -a (str project "/runtime/config/ujimad.edn") (str dst "/config/"))

      ;; the entry points over this layout, deployed with the code they launch
      (files/install! project "runtime/bin/ujimad"   "/usr/local/bin/ujimad")
      (files/install! project "runtime/bin/ujimactl" "/usr/local/bin/ujimactl")

      ;; the catalogs gate: this rootfs must match the pinned tz/xkb lists exactly
      (println "catalogs" (schema/verify! "/"))

      ;; the image's identity -> ujimad's env base layer; last, so only a completed
      ;; deploy stamps
      (when-not (fs/exists? "/ujima/image.edn")
        (throw (ex-info "no /ujima/image.edn — not a stamped image" {})))
      ($! cp "/ujima/image.edn" (str dst "/config/env.edn"))
      (println "env" (slurp "/ujima/image.edn")))))
