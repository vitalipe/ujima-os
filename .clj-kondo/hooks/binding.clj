(ns hooks.binding
  "Macros shaped (with-x [sym expr...] body...): sym is bound over the body, the
   expressions are ordinary Clojure."
  (:require [clj-kondo.hooks-api :as api]))

(defn bind-first [{:keys [node]}]
  (let [[_ binding & body] (:children node)
        [sym & exprs]      (:children binding)]
    {:node (api/list-node
             (list* (api/token-node 'clojure.core/let)
                    (api/vector-node [sym (api/vector-node exprs)])
                    body))}))
