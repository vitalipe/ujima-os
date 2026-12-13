(ns pipeline.aptmask.script
  "Runs INSIDE the target chroot as root. Masks apt: every later install takes its lists
   and package files from the package snapshot already unpacked into the image."
  (:refer-clojure :exclude [run!])
  (:require [lib.shell :refer [with-console-out]]
            [build.apt :as apt]))


(defn run! [{:keys [project]}]
  (with-console-out
    (apt/mask! project {:downloads? false})))
