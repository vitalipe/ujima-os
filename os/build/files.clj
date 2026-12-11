(ns build.files
  "Pull-based staging of static device files from the per-stage concern dirs:
   os/pipeline/<name>/<concern>/<file>, staged by an explicit call in that stage's
   script.clj — the source path names the file once, the call site names the
   destination. A concern dir belongs to exactly one stage. Files land root-owned
   unless :owner says otherwise — cp -a alone would carry the repo's build-host uids
   onto the device."
  (:require [babashka.fs :as fs]
            [lib.shell :refer [$!]]))


(defn source
  "Absolute path of a concern source file — for call sites that READ a source rather
   than copy it (e.g. desktop's i18n catalog). Throws on a missing file, like every
   staging call: a typo must never stage nothing, silently."
  [project src]
  (let [s (str project "/os/pipeline/" src)]
    (when-not (fs/exists? s)
      (throw (ex-info "build.files: missing source file" {:src src :path s})))
    s))


(defn install!
  "One file: <project>/os/pipeline/<src> -> absolute <dst>. Preserves the exec bit
   (cp -a); :mode for the rest (sudoers 0440), :owner when not root:root."
  ([project src dst] (install! project src dst {}))
  ([project src dst {:keys [mode owner]}]
   (let [s (source project src)]
     (fs/create-dirs (fs/parent dst))
     ;; unlink first (install(1) semantics): cp onto a RUNNING binary is "text file
     ;; busy" — the live `dev script desktop` push replaces a binary under a live session
     ($! rm -f [dst])
     ($! cp -a [s] [dst])
     ($! chown [(or owner "root:root")] [dst])
     ;; deterministic modes — cp -a alone would ship the build host's umask
     ($! chmod [(or mode (if (fs/executable? s) "0755" "0644"))] [dst])
     (println "staged" src "->" dst))))


(defn mirror!
  "A dir the concern owns wholesale: delete-then-copy, so a file removed from the
   concern disappears from the device on live re-runs."
  ([project src dst] (mirror! project src dst {}))
  ([project src dst {:keys [owner]}]
   (let [s (source project src)]
     ($! rm -rf [dst])
     (fs/create-dirs (fs/parent dst))
     ($! cp -a [s] [dst])
     ($! chown -R [(or owner "root:root")] [dst])
     (println "mirrored" src "->" dst))))
