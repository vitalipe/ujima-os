(ns lib.task
  "Observable, single-start tasks for process-like operations.

   A cold task is a description: a function, its opts and the reducers added to
   it. `start!` brings it to life once, with opts of its own over the task's. A
   running task keeps no history: every event runs each reducer on its own slot,
   and the new snapshot is published in one step.

     (def t (-> (->task :fetch f)
                (with-reducer :seen (fn [n _] (inc n)) 0)))
     (start! t)       ; the body runs on a thread of its own
     @t               ; => {:opts {:id 7 :name :fetch} :state :running
                      ;     :progress {:progress 40 :message \"…\"} :seen 3 …}
     (snapshots t)    ; a reducible of snapshots, ending with the final one
     (join!! t)       ; waits for the end, gives the final snapshot
     (result! t)      ; the value, or the body's exception thrown again
     (start!! t)      ; start! and join!! in one

   A reducer is `(fn [slot-value event])`. The built-in slots are `:opts`,
   `:state`, `:value`, `:error`, `:progress`, `:started-at` and `:finished-at`;
   a reducer added on one of them replaces it.

   A task is a state machine and `:state` is its state, a slot like the others:
   `:new` until the start, then `:running`, then `:done` or `:error`. What a task
   accepts is read from that slot. A `:new` task takes only its start; `:done`
   and `:error` take nothing; any other state takes every event. A reducer put
   on `:state` may add states of its own and must still reach an end."

  (:require [clojure.core.async :as async]))


(def next-id* (atom 0))


(defn- percent [value]
  (-> value
      (max 0)
      (min 100)
      (double)
      (Math/round)))


;; ── the built-in reducers ───────────────────────────────────────────────────

(defn- opts [opts event]
  (if (= :started (:type event)) (:opts event) opts))


(defn- state [state {:keys [type]}]
  (case type
    :started :running
    :done    :done
    :error   :error
    state))


(defn- value [value event]
  (if (= :done (:type event)) (:value event) value))


(defn- error [error event]
  (if (= :error (:type event)) (:error event) error))


(defn- started-at [at {:keys [type time]}]
  (if (= :started type) time at))


(defn- finished-at [at {:keys [type time]}]
  (if (contains? #{:done :error} type) time at))


(defn- child-progress
  "SLOT with the child's own 0–100 mapped onto SPAN, the stretch from `:from` to `:target`."
  [slot {:keys [from target]} {:keys [state] {child-% :progress message :message} :progress}]
  (cond
    (nil? target)   slot
    (= :done state) {:progress (percent target) :message "done"}

    ;; a child that has said nothing yet leaves the message alone
    (or (pos? child-%) message)
    {:progress (percent (+ from (* (- target from) (/ child-% 100))))
     :message  message}

    :otherwise slot))


(defn- progress
  "The built-in progress reducer, made once per task: between a `:join` and the `:child`
   events that follow it remembers where the task stood and where the join is to bring it."
  []
  (let [span (volatile! nil)]
    (fn [slot event]
      (case (:type event)
        :started  (if-let [title (get-in event [:opts :title])]
                    (assoc slot :message title)
                    slot)
        :progress {:progress (:progress event) :message (:message event)}
        :done     {:progress 100 :message (:message slot)}
        :join     (do
                    (vreset! span {:from   (:progress slot)
                                   :target (get-in event [:opts :progress-target])})
                    slot)
        :child    (child-progress slot @span (:child event))
        slot))))


(defn- built-in
  "The reducers every task starts with: slot -> [reducer initial-value]."
  [task-opts]
  {:opts        [opts task-opts]
   :state       [state :new]
   :value       [value nil]
   :error       [error nil]
   :progress    [(progress) {:progress 0 :message nil}]
   :started-at  [started-at nil]
   :finished-at [finished-at nil]})


;; ── the task ────────────────────────────────────────────────────────────────

(defn- cold-state
  "The state a task starts from: the built-in reducers, with the task's own over them."
  [{:keys [opts reducers]}]
  (let [reducers (merge (built-in opts) reducers)]
    {:cause    nil
     :reducers (update-vals reducers first)
     :snapshot (update-vals reducers second)}))


;; A cold task is what the first three fields say and nothing else; `state*` holds nil
;; until the start.
(defrecord UjimaTask [opts        ;; {:id :name}, what `start!` starts from
                      code        ;; (fn [task]), the body
                      reducers    ;; slot -> [reducer initial-value], the ones added to it
                      state*      ;; {:reducers :snapshot :cause} once started; also the lock
                      followers*] ;; the wake-up flags of whoever reads `snapshots`
  clojure.lang.IDeref
  (deref [this] (:snapshot (or @state* (cold-state this)))))


(defn task?
  "Returns true when `x` is a task (a UjimaTask record)."
  [x]
  (instance? UjimaTask x))


(defn task->state
  "The task's state, as its `:state` slot has it: :new, :running, :done or :error."
  [task]
  (:state @task))


(defn- task-name [task]
  (get-in @task [:opts :name]))


(defn- must-have-started! [{:keys [state*] :as task}]
  (when-not @state*
    (throw
      (ex-info "Task has not started"
               {:type :error/task-not-started :task (task-name task)}))))


(defn finished?
  "Returns true when the task has ended, as :done or :error."
  [task]
  (contains? #{:done :error} (task->state task)))


(defn with-reducer
  "Cold `task` with reducer `f` on `slot`, starting from `init`; a reducer already on that
   slot is replaced. It is a task of its own: `task` is left as it was. `f` is
   `(fn [slot-value event])`: it sees every event of the task once, in order, and nothing
   else. One that keeps state of its own must be made for one task alone."
  ([task slot f]
   (with-reducer task slot f nil))

  ([{:keys [state*] :as task} slot f init]
   (when @state*
     (throw
       (ex-info "Cannot add a reducer to a task that has started"
                {:type :error/task-running :task (task-name task) :slot slot})))
   (-> task
       (assoc-in [:reducers slot] [f init])
       (assoc-in [:opts :id] (swap! next-id* inc))
       (assoc :state*     (atom nil)
              :followers* (atom #{})))))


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


(defn- same-child? [a b]
  (and (= :child (:type a) (:type b))
       (= (get-in a [:child :opts :id])
          (get-in b [:child :opts :id]))))


(defn timeline
  "A reducer that keeps every event of the task, in order:
   `(with-reducer task :timeline timeline)`. A joined child holds one entry, its latest
   snapshot; a child with a timeline of its own brings it along in there."
  [events event]
  (let [events (or events [])]
    (if (same-child? (peek events) event)
      (conj (pop events) event)
      (conj events event))))


;; ── one event, one step ─────────────────────────────────────────────────────

(defn- reduced-slots
  "SNAPSHOT after every reducer took EVENT on its own slot. A reducer that throws stops the
   step — except on :error, where it keeps what it had, so a task can always end, and its
   exception rides on CAUSE, the body's own, as a suppressed one."
  [reducers snapshot event cause]
  (let [type (:type event)]
    (reduce-kv
      (fn [slots slot f]
        (let [was (get snapshot slot)]
          (assoc slots slot
                 (try
                   (f was event)
                   (catch Throwable e
                     (let [failed (ex-info (str "Reducer " slot " failed on " type ": " (ex-message e))
                                           {:type :error/reducer-failed :slot slot :event type}
                                           e)]
                       (when-not (= :error type)
                         (throw failed))
                       (some-> ^Throwable cause (.addSuppressed failed))
                       was))))))
      snapshot
      reducers)))


(defn- takes?
  "Whether a task in STATE takes an event of TYPE: a new one only its start, an ended one
   nothing, any other state everything else."
  [state type]
  (if (= :started type)
    (= :new state)
    (not (contains? #{:new :done :error} state))))


(defn- step
  "LIVE after EVENT, nil when the task's state refuses it."
  [{:keys [reducers snapshot] :as live} event cause]
  (when (takes? (:state snapshot) (:type event))
    (let [slots (reduced-slots reducers snapshot event cause)]
      (assoc live
             :cause    cause
             ;; the same object when nothing changed: that is how a reader knows
             :snapshot (if (= slots snapshot) snapshot slots)))))


(defn- wake!
  "Flags every reader of `snapshots` when there is something new to read; an ended task
   lets them all go."
  [{:keys [followers*]} was now]
  (cond
    (contains? #{:done :error} (:state (:snapshot now)))
    (doseq [flag (first (reset-vals! followers* #{}))]
      (async/close! flag))

    (not (identical? (:snapshot was) (:snapshot now)))
    (doseq [flag @followers*]
      (async/offer! flag true))))


(defn- stamped [event]
  (assoc event :time (java.time.Instant/now)))


(defn- commit!
  "One event at a time: the gate, every reducer once, and the publish, under the task's lock.
   A task that has not started takes nothing."
  [{:keys [state*] :as task} event cause]
  (locking state*
    (when-let [was @state*]
      (let [event (stamped event)]
        (when-let [now (step was event cause)]
          (reset! state* now)
          (wake! task was now)
          event)))))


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
  [{:keys [state*] :as task}]
  (let [{:keys [state value]} @task]
    (case state
      :done  value
      :error (throw (:cause @state*))
      (throw
        (ex-info "Task has not finished"
                 {:type :error/task-not-finished :task (task-name task) :state state})))))


(defn snapshots
  "A reducible, not a seq, of the task's snapshots: the current one, then each later one
   this reader gets to see, ending with the final one.

     (run! println (snapshots t))
     (run! println (eduction (map :state) (dedupe) (snapshots t)))

   Every reduce is a reader of its own and holds its thread until the task ends or the
   reducing function returns a `reduced`. A slow reader skips snapshots, it never holds
   the task up. A task that has not started has nothing to read: reducing it throws
   `:error/task-not-started`."
  [{:keys [state* followers*] :as task}]
  (reify clojure.lang.IReduceInit
    (reduce [_ f init]
      (must-have-started! task)
      (let [flag (async/chan (async/dropping-buffer 1))]
        ;; flagged before the first read, so nothing lands in between unseen
        (swap! followers* conj flag)
        (try
          (loop [acc  init
                 seen nil]
            (let [{:keys [snapshot]} @state*
                  acc (if (identical? seen snapshot)
                        acc
                        (f acc snapshot))]
              (cond
                (reduced? acc)                    @acc
                (contains? #{:done :error} (:state snapshot)) acc
                :otherwise                        (do
                                                    (async/<!! flag)
                                                    (recur acc snapshot)))))
          (finally
            (swap! followers* disj flag)))))))


;; ── running ─────────────────────────────────────────────────────────────────

(defn- claim!
  "Brings a cold task to life, once: its state, with the :started event already taken."
  [{:keys [state*] :as task} opts]
  (locking state*
    (when @state*
      (throw
        (ex-info "Cannot start a task that is already started"
                 {:type :error/task-running
                  :task (task-name task)})))
    (let [started {:type :started :opts (merge (:opts task) opts)}]
      (reset! state* (step (cold-state task) (stamped started) nil)))))


(defn- execute! [{f :code :as task}]
  (try
    (done! task (f task))
    (catch Throwable err
      (error! task err))))


(defn start!
  "Claims a cold task and runs its stored code on a thread of its own: the task ends
   :done with what the code returns, or :error with what it throws. `opts` go over the
   task's own, and every reducer gets them on the `:started` event:

     (start! t {:name :boot})   ; {:type :started :opts {:id 7 :name :boot}}

   A `:title` in them is the progress message the task starts with.

   The claim occurs before this function returns, so competing starts
   fail immediately with `:error/task-running`.

   Returns the started task immediately."
  ([task]
   (start! task nil))

  ([task opts]
   (claim! task opts)
   (async/thread (execute! task))
   task))


(defn join!!
  "Blocks until `child`, a started task, ends and returns its final snapshot. A running
   one is followed from where it stands; a finished one is taken as it is. A child that
   fails is not thrown: its snapshot says so, and `result!` throws.

   With a running parent `task`, the parent's reducers hear of the join once, then of
   each child snapshot this call gets to see, the last one being the child's end:

     {:type :join  :opts {:progress-target 6}}
     {:type :child :child <the child's snapshot>}

   `opts` is the caller's to fill. The built-in progress reducer maps the child's
   progress onto the span up to `:progress-target`.

   Throws `:error/task-not-started` for a cold child, and `:error/task-not-running`
   when the parent is not running."
  ([child]
   (run! identity (snapshots child))
   @child)

  ([task child]
   (join!! task child nil))

  ([task child opts]
   (must-have-started! child)
   (when-not (takes? (task->state task) :join)
     (throw
       (ex-info "Cannot join child into a task that is not running"
                {:type :error/task-not-running :task (task-name task)})))

   (event! task {:type :join :opts opts})

   (run! #(event! task {:type :child :child %})
         (snapshots child))
   @child))


(defn start!!
  "`start!`, then `join!!`: runs a cold task to its end and returns its final snapshot."
  ([task]
   (start!! task nil))

  ([task opts]
   (join!! (start! task opts))))


(defn ->task
  "Creates a cold task named `name` with stored execution function `f`.

   `name` should be a keyword, for example:

   - `:install`
   - `:partition`
   - `:write-root`

   Construction does not execute `f`. Start the task with `start!` or `start!!`."
  [name f]
  (->UjimaTask {:id (swap! next-id* inc) :name name} f {} (atom nil) (atom #{})))
