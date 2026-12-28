(ns lib.observe
  "An observable: a snapshot map, changed by events alone.

                 ┌─ reducer ─▶ slot ─┐
     event! ─────┼─ reducer ─▶ slot ─┼─▶ snapshot
                 └─ reducer ─▶ slot ─┘

   A reducer is `(fn [slot-value event])` and owns one slot. What is taken, what may be
   added and when it ends are the business of whoever implements this.")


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
