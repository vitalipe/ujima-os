(ns lib.util
  "A small collection of useful, mostly pure functions that might not look out
  of place in the clojure.core namespace.

  Our own additions come first, before the few kept from medley.")

(defn memoize-ttl
  "F, a thunk, called at most once per TTL-MS; callers arriving mid-call wait for it."
  [ttl-ms f]
  (let [slot (atom nil)]
    (fn []
      (let [now (System/currentTimeMillis)]
        @(:value (swap! slot (fn [{:keys [at] :as entry}]
                               (if (and entry (< (- now at) ttl-ms))
                                 entry
                                 {:at now :value (delay (f))}))))))))

(defn next-of
  "The element after X in XS, wrapping; the first when X isn't in XS."
  [xs x]
  (let [i (.indexOf (vec xs) x)]
    (if (neg? i)
      (first xs)
      (nth xs (mod (inc i) (count xs))))))


;; from here it's `medley.core`, only what the runtime uses
;; https://github.com/weavejester/medley/releases/tag/1.10.0

(defn find-first
  "Finds the first item in a collection that matches a predicate. Returns a
  transducer when no collection is provided."
  ([pred]
   (fn [rf]
     (fn
       ([] (rf))
       ([result] (rf result))
       ([result x]
        (if (pred x)
          (ensure-reduced (rf result x))
          result)))))
  ([pred coll]
   (reduce (fn [_ x] (when (pred x) (reduced x))) nil coll)))

(defn- editable? [coll]
  (instance? clojure.lang.IEditableCollection coll))

(defn- reduce-map [f coll]
  (let [coll' (if (record? coll) (into {} coll) coll)]
    (if (editable? coll')
      (persistent! (reduce-kv (f assoc!) (transient (empty coll')) coll'))
      (reduce-kv (f assoc) (empty coll') coll'))))

(defn map-keys
  "Maps a function over the keys of an associative collection."
  [f coll]
  (reduce-map (fn [xf] (fn [m k v] (xf m (f k) v))) coll))

(defn map-vals
  "Maps a function over the values of one or more associative collections.
  The function should accept number-of-colls arguments. Any keys which are not
  shared among all collections are ignored."
  ([f coll]
   (reduce-map (fn [xf] (fn [m k v] (xf m k (f v)))) coll))
  ([f c1 & colls]
   (reduce-map
    (fn [xf]
      (fn [m k v]
        (if (every? #(contains? % k) colls)
          (xf m k (apply f v (map #(get % k) colls)))
          m)))
    c1)))

(defn map-kv-vals
  "Maps a function over the key/value pairs of an associative collection, using
  the return of the function as the new value."
  {:added "1.2.0"}
  [f coll]
  (reduce-map (fn [xf] (fn [m k v] (xf m k (f k v)))) coll))

(defn deep-merge
  "Recursively merges maps together. If all the maps supplied have nested maps
  under the same keys, these nested maps are merged. Otherwise the value is
  overwritten, as in `clojure.core/merge`."
  {:arglists '([& maps])
   :added    "1.1.0"}
  ([])
  ([a] a)
  ([a b]
   (when (or a b)
     (letfn [(merge-entry [m e]
               (let [k  (key e)
                     v' (val e)]
                 (if (contains? m k)
                   (assoc m k (let [v (get m k)]
                                (if (and (map? v) (map? v'))
                                  (deep-merge v v')
                                  v')))
                   (assoc m k v'))))]
       (reduce merge-entry (or a {}) (seq b)))))
  ([a b & more]
   (reduce deep-merge (or a {}) (cons b more))))

(defn collate-by
  "Similar to `clojure.core/group-by`, this groups values in a collection,
  coll, based on the return value of a function, keyf applied to each element.

  Unlike `group-by`, the values of the map are constructed via an initf and
  collatef function. The initf function is applied to the first element
  matched by keyf, and defaults to the identity function. The collatef function
  takes the result of initf and the next keyed element, and produces a new
  value.

  To put this in context, the `group-by` function can be defined as:

      (defn group-by [f coll]
        (collate-by f conj vector coll))

  While the `medley.core/index-by` function can be (and is) defined as:

      (defn index-by [f coll]
        (collate-by f (fn [_ x] x) coll))"
  {:added "1.8.0"}
  ([keyf collatef coll]
   (collate-by keyf collatef identity coll))
  ([keyf collatef initf coll]
   (persistent!
    (reduce (fn [m v]
              (let [k (keyf v)]
                (assoc! m k (if-let [kv (find m k)]
                              (collatef (val kv) v)
                              (initf v)))))
            (transient {})
            coll))))

(defn index-by
  "Returns a map of the elements of coll keyed by the result of f on each
  element. The value at each key will be the last element in coll associated
  with that key. This function is similar to `clojure.core/group-by`, except
  that elements with the same key are overwritten, rather than added to a
  vector of values."
  {:added "1.2.0"}
  [f coll]
  #_(persistent! (reduce #(assoc! %1 (f %2) %2) (transient {}) coll))
  (collate-by f (fn [_ x] x) coll))

(defn distinct-by
  "Returns a lazy sequence of the elements of coll, removing any elements that
  return duplicate values when passed to a function f. Returns a stateful
  transducer when no collection is provided."
  ([f]
   (fn [rf]
     (let [seen (volatile! #{})]
       (fn
         ([] (rf))
         ([result] (rf result))
         ([result x]
          (let [fx (f x)]
            (if (contains? @seen fx)
              result
              (do (vswap! seen conj fx)
                  (rf result x)))))))))
  ([f coll]
   (let [step (fn step [xs seen]
                (lazy-seq
                 ((fn [[x :as xs] seen]
                    (when-let [s (seq xs)]
                      (let [fx (f x)]
                        (if (contains? seen fx)
                          (recur (rest s) seen)
                          (cons x (step (rest s) (conj seen fx)))))))
                  xs seen)))]
     (step coll #{}))))
