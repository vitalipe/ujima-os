(ns lib.task
  "Observable, single-start tasks for process-like operations.

   A task is a `lib.observe` observable with a function to run: `observe/event!`,
   `observe/next!!`, `observe/with-reducer` and `deref` work on it as on any other.
   `start!` runs the function once, on a thread of its own, with opts over the task's.

     (def t (-> (->task :fetch f)
                (observe/with-reducer :seen (fn [n _] (inc n)) 0)))
     (start! t)       ; the body runs on a thread of its own
     @t               ; => {:opts {:id 7 :name :fetch} :state :running
                      ;     :progress {:progress 40 :message \"…\"} :seen 3 …}
     (snapshots t)    ; a reducible of snapshots, ending with the final one
     (join!! t)       ; waits for the end, gives the final snapshot
     (result! t)      ; the value, or the task's error thrown
     (start!! t)      ; start! and join!! in one

   The built-in slots are `:opts`, `:state`, `:value`, `:error`, `:progress`,
   `:started-at` and `:finished-at`. A reducer added on one of them replaces it,
   except `:state`, which is the task's own: `:new` until the start, then
   `:running`, then `:done` or `:error`. A reducer can be added until the start."

  (:require [clojure.core.async :as async]
            [lib.observe :as observe]
            [lib.task.observable :as observable])
  (:import [lib.task.observable UjimaTask]))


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
  (if (= :error (:type event))
    (merge {:error :task/failed} (:error event))
    error))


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

(defn task?
  "Returns true when `x` is a task."
  [x]
  (instance? UjimaTask x))


(defn task->state
  "The task's state, as its `:state` slot has it: :new, :running, :done or :error."
  [task]
  (:state @task))


(defn- task-name [task]
  (get-in @task [:opts :name]))


(defn- must-have-started! [task]
  (when (= :new (task->state task))
    (throw
      (ex-info "Task has not started"
               {:error :task/not-started :task (task-name task)}))))


(defn finished?
  "Returns true when the task has ended, as :done or :error."
  [task]
  (contains? #{:done :error} (task->state task)))


(defn- same-child? [a b]
  (and (= :child (:type a) (:type b))
       (= (get-in a [:child :opts :id])
          (get-in b [:child :opts :id]))))


(defn timeline
  "A reducer that keeps every event of the task, in order:
   `(observe/with-reducer task :timeline timeline)`. A joined child holds one entry, its latest
   snapshot; a child with a timeline of its own brings it along in there."
  [events event]
  (let [events (or events [])]
    (if (same-child? (peek events) event)
      (conj (pop events) event)
      (conj events event))))


;; ── events ──────────────────────────────────────────────────────────────────

(defn progress!
  "Records progress on a running task.

   Progress is rounded and clamped to the range 0 through 100. `message` is
   optional human-readable status text."

  ([task progress]
   (progress! task progress nil))

  ([task progress message]
   (observe/event! task {:type :progress :progress (percent progress) :message message})))


(defn done!
  "Ends a running task as :done with `value`."
  [task value]
  (observe/event! task {:type :done :value value}))


(defn error!
  "Ends a running task as :error with `error`, a map: its label under `:error`, a
   `:message`, and whatever else says what went wrong."
  [task error]
  (observe/event! task {:type :error :error error}))


(defn result!
  "The value of a task that ended :done; throws its error, as an `ex-info` made from
   the map, for one that ended :error, and `:task/not-finished` for one that has not
   ended. Never waits."
  [task]
  (let [{:keys [state value error]} @task]
    (case state
      :done  value
      :error (throw (observable/error->ex error))
      (throw
        (ex-info "Task has not finished"
                 {:error :task/not-finished :task (task-name task) :state state})))))


(defn snapshots
  "A reducible, not a seq, of the task's snapshots: the current one, then each later one
   this reader gets to see, ending with the final one.

     (run! println (snapshots t))
     (run! println (eduction (map :state) (dedupe) (snapshots t)))

   Every reduce is a reader of its own and holds its thread until the task ends or the
   reducing function returns a `reduced`. A slow reader skips snapshots, it never holds
   the task up. A task that has not started has nothing to read: reducing it throws
   `:task/not-started`."
  [task]
  (reify clojure.lang.IReduceInit
    (reduce [_ f init]
      (must-have-started! task)
      (loop [acc  init
             seen nil]
        (let [now (observe/next!! task seen)
              acc (f acc now)]
          (cond
            (reduced? acc)                           @acc
            (contains? #{:done :error} (:state now)) acc
            :otherwise                               (recur acc now)))))))


;; ── running ─────────────────────────────────────────────────────────────────

(defn- execute! [{f :code :as task}]
  (try
    (done! task (f task))
    (catch Throwable e
      ;; a reducer that fails here has ended the task already
      (try
        (error! task (observable/ex->error e))
        (catch Throwable _ nil)))))


(defn start!
  "Starts a new task and runs its code on a thread of its own: the task ends :done with
   what the code returns, or :error with what it throws. `opts` go over the task's own,
   and every reducer gets them on the `:started` event:

     (start! t {:name :boot})   ; {:type :started :opts {:id 7 :name :boot}}

   A `:title` in them is the progress message the task starts with.

   A task takes its start once, so competing starts fail immediately with
   `:task/running`.

   Returns the started task immediately."
  ([task]
   (start! task nil))

  ([task opts]
   (when-not (observe/event! task {:type :started :opts (merge (:opts @task) opts)})
     (throw
       (ex-info "Cannot start a task that is already started"
                {:error :task/running :task (task-name task)})))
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

   Throws `:task/not-started` for a cold child, and `:task/not-running` when the parent
   is not running."
  ([child]
   (run! identity (snapshots child))
   @child)

  ([task child]
   (join!! task child nil))

  ([task child opts]
   (must-have-started! child)
   (when-not (observable/takes? @task {:type :join})
     (throw
       (ex-info "Cannot join child into a task that is not running"
                {:error :task/not-running :task (task-name task)})))

   (observe/event! task {:type :join :opts opts})

   (run! #(observe/event! task {:type :child :child %})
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
  (observable/task (built-in {:id (swap! observable/next-id* inc) :name name}) f))
