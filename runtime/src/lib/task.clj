(ns lib.task
  "Observable, single-start tasks for process-like operations.

   A task is created cold with its code function and is started once by `run!`
   or `run!!`. It keeps no history: every event runs each reducer on its own
   slot, and the new snapshot is published in one atomic step.

     (def t (-> (->task :fetch f)
                (with-reducer :seen (fn [n _] (inc n)) 0)))
     (run! t)
     @t               ; => {:id 7 :name :fetch :revision 3 :status :running
                      ;     :progress {:progress 40 :message \"…\"} :seen 3 …}
     (snapshots t)    ; a reducible of snapshots, ending with the final one
     (result! t)      ; the value, or the body's exception thrown again

   A reducer is `(fn [slot-value event])`. The built-in slots are `:status`,
   `:value`, `:error`, `:progress`, `:started-at` and `:finished-at`; a reducer
   added on one of them replaces it. Only the start claim and the terminal gate
   live outside the reducers."

  (:refer-clojure :exclude [run!])
  (:require [clojure.core.async :as async]))


(def next-id* (atom 0))


(defn- percent [value]
  (-> value
      (max 0)
      (min 100)
      (double)
      (Math/round)))


;; ── the built-in reducers ───────────────────────────────────────────────────

(defn- status [status {:keys [type]}]
  (case type
    :started :running
    :done    :done
    :error   :error
    status))


(defn- value [value event]
  (if (= :done (:type event)) (:value event) value))


(defn- error [error event]
  (if (= :error (:type event)) (:error event) error))


(defn- started-at [at {:keys [type time]}]
  (if (= :started type) time at))


(defn- finished-at [at {:keys [type time]}]
  (if (contains? #{:done :error} type) time at))


(defn- joined
  "SLOT after a `:join` event: where this task stands (`:from`) and where the step is to
   bring it (`:target`), kept for the `:child` events that follow."
  [slot {{target :progress-target} :step}]
  (if target
    (assoc slot :from (:progress slot) :target target)
    (dissoc slot :from :target)))


(defn- child-progress
  "SLOT after a `:child` event: the child's own 0–100 mapped onto the span from `:from`
   to `:target`. A child that has ended closes the span."
  [{:keys [from target] :as slot} {{:keys [status] {child-% :progress message :message} :progress} :child}]
  (cond
    (nil? target)    slot
    (= :done status) {:progress (percent target) :message "done"}

    :otherwise
    (cond-> slot
      ;; a child that has said nothing yet leaves the message alone
      (or (pos? child-%) message) (assoc :progress (percent (+ from (* (- target from) (/ child-% 100))))
                                         :message  message)
      (= :error status)           (dissoc :from :target))))


(defn- progress [slot event]
  (case (:type event)
    :progress {:progress (:progress event) :message (:message event)}
    :done     {:progress 100 :message (:message slot)}
    :join     (joined slot event)
    :child    (child-progress slot event)
    slot))


(def ^:private built-in
  ;; slot -> [reducer initial-value]
  {:status      [status :new]
   :value       [value nil]
   :error       [error nil]
   :progress    [progress {:progress 0 :message nil}]
   :started-at  [started-at nil]
   :finished-at [finished-at nil]})


;; ── the task ────────────────────────────────────────────────────────────────

(defrecord UjimaTask [id          ;; task id
                      name        ;; task name keyword
                      code        ;; (fn [task]), the body
                      state*      ;; {:phase :reducers :snapshot :cause}, swapped as one value
                      followers*] ;; the wake-up flags of whoever reads `snapshots`
  clojure.lang.IDeref
  (deref [_] (:snapshot @state*)))


(defn task?
  "Returns true when `x` is a task (a UjimaTask record)."
  [x]
  (instance? UjimaTask x))


(defn task->state
  "The task's lifecycle state: :new, :running, :done or :error."
  [{:keys [state*]}]
  (:phase @state*))


(defn finished?
  "Returns true when the task has ended, as :done or :error."
  [task]
  (contains? #{:done :error} (task->state task)))


(defn with-reducer
  "Adds reducer `f` on `slot` of cold `task`, starting from `init`; a reducer already on
   that slot is replaced. `f` is `(fn [slot-value event])`, it must be pure, and it sees
   every event of the task. Returns the task."
  ([task slot f]
   (with-reducer task slot f nil))

  ([{:keys [state* name] :as task} slot f init]
   (when (contains? #{:id :name :revision} slot)
     (throw
       (ex-info "This slot is not a reducer's to own"
                {:type :error/reserved-slot :task name :slot slot})))
   (swap! state*
          (fn [state]
            (when-not (= :new (:phase state))
              (throw
                (ex-info "Cannot add a reducer to a task that has started"
                         {:type :error/task-running :task name :slot slot})))
            (-> state
                (assoc-in [:reducers slot] f)
                (assoc-in [:snapshot slot] init))))
   task))


(defn recorder
  "A reducer that keeps the task's last `limit` events and counts the ones it let go:
   `(with-reducer task :trace (recorder 100))` gives `{:events [...] :dropped 0}`."
  [limit]
  (fn [slot event]
    (let [events  (conj (:events slot []) event)
          dropped (:dropped slot 0)]
      (if (> (count events) limit)
        {:events (vec (rest events)) :dropped (inc dropped)}
        {:events events :dropped dropped}))))


;; ── one event, one step ─────────────────────────────────────────────────────

(defn- reduced-slots
  "SNAPSHOT after every reducer took EVENT on its own slot. A reducer that throws stops the
   step — except on :error, where it keeps what it had, so a task can always end."
  [reducers snapshot event]
  (let [type (:type event)]
    (reduce-kv
      (fn [slots slot f]
        (let [was (get snapshot slot)]
          (assoc slots slot
                 (try
                   (f was event)
                   (catch Throwable e
                     (when-not (= :error type)
                       (throw
                         (ex-info (str "Reducer " slot " failed on " type ": " (ex-message e))
                                  {:type :error/reducer-failed :slot slot :event type}
                                  e)))
                     was)))))
      snapshot
      reducers)))


(defn- step
  "STATE after EVENT, nil when the gate refuses it: only a cold task starts, only a running
   one takes anything else."
  [{:keys [phase reducers snapshot] :as state} event cause]
  (let [type (:type event)]
    (when (= phase (if (= :started type) :new :running))
      (let [slots (reduced-slots reducers snapshot event)]
        (assoc state
               :phase    (case type :started :running, :done :done, :error :error, phase)
               :cause    cause
               :snapshot (if (= slots snapshot)
                           snapshot
                           (assoc slots :revision (inc (:revision snapshot)))))))))


(defn- wake!
  "Flags every reader of `snapshots` when there is something new to read; an ended task
   lets them all go."
  [{:keys [followers*]} was now]
  (cond
    (contains? #{:done :error} (:phase now))
    (doseq [flag (first (reset-vals! followers* #{}))]
      (async/close! flag))

    (not (identical? (:snapshot was) (:snapshot now)))
    (doseq [flag @followers*]
      (async/offer! flag true))))


(defn- commit!
  [{:keys [state*] :as task} event cause]
  (let [event (assoc event :time (java.time.Instant/now))]
    (loop []
      (let [was @state*
            now (step was event cause)]
        (cond
          (nil? now)                       nil
          (compare-and-set! state* was now) (do
                                              (wake! task was now)
                                              event)
          :otherwise                       (recur))))))


(defn event!
  "Gives `event`, a map with a `:type`, to every reducer of a running task and publishes
   the snapshot that comes out. Returns the event as taken, or nil when the task is not
   running. A reducer that throws publishes nothing: its exception leaves this call as an
   `:error/reducer-failed`."
  [task event]
  (commit! task event nil))


(defn progress!
  "Records progress on a running task.

   Progress is rounded and clamped to the range 0 through 100. `message` is
   optional human-readable status text."

  ([task progress]
   (progress! task progress nil))

  ([task progress message]
   (event! task {:type :progress :progress (percent progress) :message message})))


(defn done!
  "Ends a running task as :done with `value`."
  [task value]
  (event! task {:type :done :value value}))


(defn error!
  "Ends a running task as :error. The snapshot gets the Throwable as data —
   `{:message … :type … :data …}` — and `result!` throws the Throwable itself."
  ([task error] (error! task error "task failed"))
  ([task error message]
   (let [data (ex-data error)]
     (commit! task
              {:type  :error
               :error (cond-> {:message (or (ex-message error) message)}
                        (:type data) (assoc :type (:type data))
                        data         (assoc :data data))}
              error))))


(defn result!
  "The value of a task that ended :done; throws the body's own exception for one that
   ended :error, and `:error/task-not-finished` for one that has not ended. Never waits."
  [{:keys [state* name]}]
  (let [{:keys [phase cause snapshot]} @state*]
    (case phase
      :done  (:value snapshot)
      :error (throw cause)
      (throw
        (ex-info "Task has not finished"
                 {:type :error/task-not-finished :task name :state phase})))))


(defn snapshots
  "A reducible, not a seq, of the task's snapshots: the current one, then each later one
   this reader gets to see, ending with the final one.

     (run! println (snapshots t))
     (run! println (eduction (map :status) (dedupe) (snapshots t)))

   Every reduce is a reader of its own and holds its thread until the task ends or the
   reducing function returns a `reduced`. A slow reader skips revisions, it never holds
   the task up."
  [{:keys [state* followers*]}]
  (reify clojure.lang.IReduceInit
    (reduce [_ f init]
      (let [flag (async/chan (async/dropping-buffer 1))]
        ;; flagged before the first read, so nothing lands in between unseen
        (swap! followers* conj flag)
        (try
          (loop [acc  init
                 seen nil]
            (let [{:keys [phase snapshot]} @state*
                  acc (if (= seen (:revision snapshot))
                        acc
                        (f acc snapshot))]
              (cond
                (reduced? acc)                    @acc
                (contains? #{:done :error} phase) acc
                :otherwise                        (do
                                                    (async/<!! flag)
                                                    (recur acc (:revision snapshot))))))
          (finally
            (swap! followers* disj flag)))))))


;; ── running ─────────────────────────────────────────────────────────────────

(defn- claim! [{:keys [name] :as task}]
  (when-not (event! task {:type :started})
    (throw
      (ex-info "Cannot run task that is already started"
               {:type :error/task-running
                :task name}))))


(defn- execute! [{f :code :as task}]
  (try
    (done! task (f task))
    (catch Throwable err
      (error! task err))))


(defn run!!
  "Claims and runs a cold task on the current thread.

   If the stored code returns normally the task ends :done; if it throws, the
   task ends :error and this call still returns. Throws `:error/task-running`
   when another runner has already claimed or completed this task.

   Returns the task's final snapshot."
  [task]
  (claim! task)
  (execute! task)
  @task)


(defn run!
  "Claims a cold task and runs its stored code on an async thread.

   The claim occurs before this function returns, so competing starts
   fail immediately with `:error/task-running`.

   Returns the started task immediately."
  [task]
  (claim! task)
  (async/thread (execute! task))
  task)


(defn- start-when-cold! [child]
  (when (= :new (task->state child))
    (try
      (run! child)
      (catch clojure.lang.ExceptionInfo e
        ;; someone else got there first: follow theirs
        (when-not (= :error/task-running (:type (ex-data e)))
          (throw e))))))


(defn join!!
  "Joins a child task into a running parent and blocks until the child ends.

   A cold child is started; a running one is followed from where it stands; a
   finished one is taken as it is. The parent's reducers hear of the join once,
   then of each child snapshot this call gets to see, the last one being the
   child's end:

     {:type :join  :step {:name :boot :progress-target 6}}
     {:type :child :child <the child's snapshot>}

   `step` is the caller's to fill; `:name` defaults to the child's own. The
   built-in progress reducer maps the child's progress onto the span up to
   `:progress-target`.

   Throws when the parent is not running or when the child fails, allowing the
   parent's runner to record its own failure and stop dependent work. A child's
   failure is thrown as `:error/child-error` under the child's own message, with
   the step and the child's error as data, so the reason survives any depth."
  ([task child]
   (join!! task child nil))

  ([task child step]
   (let [step (merge {:name (:name child)} step)]

     (when-not (= :running (task->state task))
       (throw
         (ex-info "Cannot join child into a task that is not running"
                  {:type :error/task-not-running :task (:name task)})))

     (event! task {:type :join :step step})
     (start-when-cold! child)

     (clojure.core/run! #(event! task {:type :child :child %})
                        (snapshots child))

     (when (= :error (task->state child))
       (let [child-error (:error @child)]
         (throw
           (ex-info (or (:message child-error) "Child task failed")
                    {:type        :error/child-error
                     :step        step
                     :child-error child-error}
                    (:cause @(:state* child)))))))))


(defn ->task
  "Creates a cold task named `name` with stored execution function `f`.

   `name` should be a keyword, for example:

   - `:install`
   - `:partition`
   - `:write-root`

   Construction does not execute `f`. Start the task once with `run!` or
   `run!!`, or pass it as a cold child to `join!!`."
  [name f]
  (let [id (swap! next-id* inc)]
    (->UjimaTask id
                 name
                 f
                 (atom {:phase    :new
                        :cause    nil
                        :reducers (update-vals built-in first)
                        :snapshot (merge {:id id :name name :revision 0}
                                         (update-vals built-in second))})
                 (atom #{}))))
