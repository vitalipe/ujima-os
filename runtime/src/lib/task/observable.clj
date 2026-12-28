(ns lib.task.observable
  "How a task is an observable: its state, its lock, and what it takes.

   A task is a state machine and `:state` is its state: `:new` until the start, then
   `:running`, then `:done` or `:error`. A `:new` task takes only its start; `:done` and
   `:error` take nothing; any other state takes every event."
  (:require [lib.observe :as observe]))


(def next-id* (atom 0))


(defn takes?
  "Whether a task whose snapshot is `snapshot` takes `event`."
  [{:keys [state]} {:keys [type]}]
  (if (= :started type)
    (= :new state)
    (not (contains? #{:new :done :error} state))))


(defn- cause-chain [^Throwable e]
  (cond-> {:class (.getName (class e))}
    (ex-message e) (assoc :message (ex-message e))
    (ex-cause e)   (assoc :cause (cause-chain (ex-cause e)))))


(defn ex->error
  "A Throwable as an error, a plain map: what it was thrown with, its `:message`, and the
   exception itself as data under `:exception`. `:error` is its label, `:task/failed`
   when the thrower gave none."
  [^Throwable e]
  (merge {:error     :task/failed
          :exception (cond-> {:class (.getName (class e))}
                       (ex-cause e) (assoc :cause (cause-chain (ex-cause e))))}
         (ex-data e)
         {:message (or (ex-message e) (.getName (class e)))}))


(defn error->ex
  "An error as an exception to throw: `ex->error` of it gives the error back."
  [error]
  (ex-info (or (:message error) "Task failed")
           (merge {:error :task/failed} (dissoc error :message))))


(defn- reduce-slots
  "`snapshot` after every reducer took `event` on its own slot. A reducer that throws
   stops the step; with `spare?` it keeps what it had instead."
  [reducers snapshot event spare?]
  (reduce-kv
    (fn [slots slot f]
      (assoc slots slot
             (try
               (f (get snapshot slot) event)
               (catch Throwable e
                 (when-not spare?
                   (throw
                     (ex-info (str "Reducer " slot " failed on " (:type event) ": "
                                   (or (ex-message e) (.getName (class e))))
                              {:error :task/reducer-failed :slot slot :event event}
                              e)))
                 (get snapshot slot)))))
    snapshot
    reducers))


(defn- take!
  "One event at a time: the gate, every reducer once and the publish, under the task's
   lock. A reducer that throws ends the task with that failure, and the caller gets it
   thrown; on that last event one that throws again keeps its slot."
  [{:keys [reducers state*]} event]
  (locking state*
    (let [was      @state*
          event    (assoc event :time (java.time.Instant/now))
          ;; the same object when nothing changed: that is how a reader knows
          publish! (fn [now] (when-not (= now was) (reset! state* now)))]
      (when (takes? was event)
        (try
          (publish! (reduce-slots reducers was event false))
          (catch clojure.lang.ExceptionInfo failure
            (publish! (reduce-slots reducers
                                    was
                                    {:type :error :error (ex->error failure) :time (:time event)}
                                    true))
            (throw failure)))
        event))))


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


(defrecord UjimaTask [reducers   ;; slot -> reducer
                      state*     ;; the snapshot; also the lock
                      code]      ;; (fn [task]), the body
  observe/Observable
  (event! [this event]
    (take! this event))

  (next!! [_ seen]
    (await-change state* seen))

  (with-reducer [this slot f]
    (observe/with-reducer this slot f nil))

  (with-reducer [this slot f init]
    (let [{:keys [state opts]} @state*]
      (when (= :state slot)
        (throw
          (ex-info "A task's :state is its own"
                   {:error :task/state :task (:name opts)})))
      (when-not (= :new state)
        (throw
          (ex-info "Cannot add a reducer to a task that has started"
                   {:error :task/running :task (:name opts) :slot slot})))
      ;; a task of its own; use it in place of the one it came from
      (assoc this
             :reducers (assoc reducers slot f)
             :state*   (atom (cond-> (assoc @state* slot init)
                               (and (:id opts) (not= :opts slot))
                               (assoc-in [:opts :id] (swap! next-id* inc)))))))

  (snapshot [_]
    @state*)

  clojure.lang.IDeref
  (deref [this]
    (observe/snapshot this)))


(defn task
  "A new task from `reducers`, slot -> [reducer initial-value], and its body `code`."
  [reducers code]
  (->UjimaTask (update-vals reducers first)
               (atom (update-vals reducers second))
               code))
