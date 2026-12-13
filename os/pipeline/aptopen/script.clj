(ns pipeline.aptopen.script
  "Runs INSIDE the target chroot as root. Extending the package snapshot: masks apt with
   downloads allowed, so an install takes what the snapshot holds and fetches the rest."
  (:refer-clojure :exclude [run!])
  (:require [lib.shell :refer [with-console-out]]
            [build.apt :as apt]))


(defn run! [{:keys [project]}]
  (with-console-out
    (apt/mask! project {:downloads? true})))
