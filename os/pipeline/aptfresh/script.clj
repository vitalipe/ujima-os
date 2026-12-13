(ns pipeline.aptfresh.script
  "Runs INSIDE the target chroot as root. The start of a new package snapshot: the one
   refresh of the lists, then the mask with downloads allowed."
  (:refer-clojure :exclude [run!])
  (:require [lib.shell :refer [with-console-out]]
            [build.apt :as apt]))


(defn run! [{:keys [project]}]
  (with-console-out
    (apt/refresh!)
    (apt/mask! project {:downloads? true})))
