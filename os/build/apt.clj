(ns build.apt
  "The apt mask an image build runs under. Runs INSIDE the image. Masked, the image's lists
   and package files are the package snapshot's: `apt-get update` and `clean` are refused,
   and unless downloads are allowed a file the snapshot lacks fails the install."
  (:require [babashka.fs :as fs]
            [build.files :as files]
            [lib.shell :refer [$! sh!]]))


(def real "/usr/lib/ujima-apt/apt-get")

(def ^:private front  "/usr/bin/apt-get")
(def ^:private closed "/etc/apt/apt.conf.d/00ujima-snapshot")


(defn- masked? [] (fs/exists? real))


(defn mask! [project {:keys [downloads?]}]
  (when-not (masked?)
    (fs/create-dirs (fs/parent real))
    ($! dpkg-divert --local --rename --divert [real] --add [front]))
  (files/install! project "aptmask/mask/apt-get" front)
  (if downloads?
    (fs/delete-if-exists closed)
    (spit closed "APT::Get::Download \"false\";\n")))


(defn unmask! []
  (fs/delete-if-exists closed)
  (when (masked?)
    ($! rm -f [front])
    ($! dpkg-divert --local --rename --remove [front])
    ($! rmdir (str (fs/parent real)))))


(defn refresh! []
  ;; said outright: with downloading off, update fetches nothing and still exits 0
  (sh! (if (masked?) real front) "-o" "APT::Get::Download=true" "update"))
