(ns hooks.shell
  "The shell DSL of lib.shell.command, as its `lower-form` reads it: a bare word is a
   literal token, everything else is Clojure and is linted as such."
  (:require [clj-kondo.hooks-api :as api]))

(defn- word [node]
  (if (and (api/token-node? node) (symbol? (api/sexpr node)))
    (with-meta (api/string-node (str (api/sexpr node))) (meta node))
    node))

(defn- lowered
  "The call with its bare words as strings; the first KEEP arguments are left alone."
  [node keep]
  (let [[f & forms]  (:children node)
        [kept forms] (split-at keep forms)]
    {:node (with-meta (api/list-node (concat [f] kept (map word forms)))
                      (meta node))}))

(defn words [{:keys [node]}]
  (lowered node 0))

;; ($* spawn git log): the spawn is a value
(defn words-after-spawn [{:keys [node]}]
  (lowered node 1))
