(ns lib.task.observable
  "How a task is an observable: a plain one inside, and around it what a task takes.

   A task is a state machine and `:state` holds its state, `{:state :new}` and so on:
   `:new` until the start, then `:running`, then `:done` or `:error`. A `:new` task takes
   only its start; `:done` and `:error` take nothing; any other state takes every event."
  (:require [lib.observe :as observe]))


(defn takes?
  "Whether a task whose snapshot is `snapshot` takes `event`."
  [{{:keys [state]} :state} {:keys [type]}]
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


(defn- guarded
  "Reducer `f` of `slot`, whose throw says which slot and event it was. On the event that
   ends the task for such a failure it keeps its slot instead, so that one always goes
   through."
  [slot f]
  (fn [value event]
    (try
      (f value event)
      (catch Throwable e
        (if (= :task/reducer-failed (get-in event [:error :error]))
          value
          (throw
            (ex-info (str "Reducer " slot " failed on " (:type event) ": "
                          (or (ex-message e) (.getName (class e))))
                     {:error :task/reducer-failed :slot slot :event event}
                     e)))))))


(defrecord UjimaTask [inner   ;; the observable; also the lock
                      code]   ;; (fn [task]), the body
  observe/Observable
  (event! [_ event]
    (locking inner
      (when (takes? (observe/snapshot inner) event)
        (try
          (observe/event! inner event)
          (catch clojure.lang.ExceptionInfo failure
            ;; a reducer failed: that ends the task, and the sender still gets it
            (observe/event! inner {:type :error :error (ex->error failure)})
            (throw failure))))))

  (next!! [_ seen]
    (observe/next!! inner seen))

  (with-reducer [this slot f]
    (observe/with-reducer this slot f nil))

  (with-reducer [this slot f init]
    (let [{{:keys [state]} :state opts :opts} (observe/snapshot inner)]
      (when (= :state slot)
        (throw
          (ex-info "A task's :state is its own"
                   {:error :task/state :task (:name opts)})))
      (when-not (= :new state)
        (throw
          (ex-info "Cannot add a reducer to a task that has started"
                   {:error :task/running :task (:name opts) :slot slot})))
      ;; a task of its own; use it in place of the one it came from
      (assoc this :inner (observe/with-reducer inner slot (guarded slot f) init))))

  (snapshot [_]
    (observe/snapshot inner))

  clojure.lang.IDeref
  (deref [this]
    (observe/snapshot this)))


(defn task
  "A new task from `reducers`, slot -> [reducer initial-value], and its body `code`."
  [reducers code]
  (->UjimaTask (observe/->observable
                 (into {} (map (fn [[slot [f init]]] [slot [(guarded slot f) init]])) reducers))
               code))
