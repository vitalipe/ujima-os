(ns pipeline.aptdone.script
  "Runs INSIDE the target chroot as root. The last apt step of every build: lifts the mask
   and deletes the downloaded package files."
  (:refer-clojure :exclude [run!])
  (:require [lib.shell :refer [$! with-console-out]]
            [build.apt :as apt]))


(defn run! [_]
  (with-console-out
    (apt/unmask!)
    ($! apt-get clean)))
