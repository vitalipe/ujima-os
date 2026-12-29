(ns lib.observe
  "An observable: a snapshot map, changed by events alone.

                 ┌─ reducer ─▶ slot ─┐
     event! ─────┼─ reducer ─▶ slot ─┼─▶ snapshot
                 └─ reducer ─▶ slot ─┘

   A reducer is `(fn [slot-value event])` and owns one slot. `->observable` is the plain
   one: it takes every event and never ends. What is taken, what may be added and when it
   ends are the business of whoever wraps it.")


(defprotocol Observable
  (event! [o event]
    "Gives `event`, a map with a `:type`, to the observable. Returns the event as taken,
     with its `:time`, or nil when it was refused.")

  (next!! [o seen]
    "The snapshot once it is not `seen`: at once when it already differs, otherwise blocks
     until it changes. A slow reader skips snapshots.")

  (with-reducer [o slot f] [o slot f init]
    "The observable with reducer `f` on `slot`, starting from `init`.")

  (snapshot [o]
    "The snapshot as it stands."))


(defn- reduce-slots
  "`snapshot` after every reducer took `event` on its own slot."
  [reducers snapshot event]
  (reduce-kv
    (fn [slots slot f] (assoc slots slot (f (get snapshot slot) event)))
    snapshot
    reducers))


(defn- await-change
  "The value of `state*` once it is not `seen`."
  [state* seen]
  (if-not (identical? seen @state*)
    @state*
    (let [changed (promise)
          key     (Object.)]
      (add-watch state* key (fn [_ _ _ now] (deliver changed now)))
      (try
        ;; it may have changed before the watch was on
        (let [now @state*]
          (if (identical? seen now) @changed now))
        (finally
          (remove-watch state* key))))))


(defrecord Observed [reducers   ;; slot -> reducer
                     state*]    ;; the snapshot
  Observable
  (event! [this event]
    ;; itself is the lock: whoever wraps it may hold it around a step of its own
    (locking this
      (let [was   @state*
            event (assoc event :time (java.time.Instant/now))
            now   (reduce-slots reducers was event)]
        ;; the same object when nothing changed: that is how a reader knows
        (when-not (= now was) (reset! state* now))
        event)))

  (next!! [_ seen]
    (await-change state* seen))

  (with-reducer [this slot f]
    (with-reducer this slot f nil))

  (with-reducer [this slot f init]
    (assoc this
           :reducers (assoc reducers slot f)
           :state*   (atom (assoc @state* slot init))))

  (snapshot [_]
    @state*))


(defn ->observable
  "A new observable from `reducers`, slot -> [reducer initial-value]. A reducer that
   throws stops the event: nothing of it is kept and the sender gets the throw."
  [reducers]
  (->Observed (update-vals reducers first)
              (atom (update-vals reducers second))))
