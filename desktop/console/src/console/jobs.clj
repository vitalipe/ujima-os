(ns console.jobs
  "Jobs over a send fn. One act = one lib.task: each target's reply reaches the task
   as one :peer-result event, the silent ones as :noreply at the reply deadline, and a
   reducer keeps them by peer. A job view reads that snapshot — per-verb meaning
   (restart's :ok reads as :accepted) lives only here.
   A reply is a keyword (:ok :fail :noreply) or {:status kw :data {...}} when
   the verb returns data (checks). Jobs carry the :app that started them
   (:circle | :setup) so each panel's view sees only its own actions."
  (:require [clojure.core.async :as async]
            [lib.observe        :as observe]
            [lib.task           :as task]))


(def ^:private reply-timeout-ms 8500)   ;; a hair over the 8s command transport — a job never gives up first
(def ^:private keep-jobs        32)

(defonce ^:private jobs*    (atom {}))   ;; job id -> {:id :task :verb :targets :app}
(defonce ^:private next-id* (atom 0))


(defn- reply-status [reply] (if (map? reply) (:status reply) reply))
(defn- reply-data   [reply] (when (map? reply) (:data reply)))


(defn- replies
  "The :replies reducer: peer -> its reply."
  [replies {:keys [type peer reply]}]
  (if (= :peer-result type)
    (assoc replies peer reply)
    replies))


(defn- ask!
  "PEER's answer onto RESULTS, off this thread. A send that throws is that peer's :fail."
  [send! results peer verb args]
  (future
    (async/>!! results [peer (try
                               (send! peer verb args)
                               (catch Throwable _ :fail))])))


(defn- fanout
  "The task body: every peer is asked at once, and this thread alone says how each one
   ended — its reply as it comes, :noreply for whoever is still silent at the deadline.
   A reply landing after that has no reader."
  [send! verb targets args]
  (fn [t]
    (let [peers    (distinct targets)
          results  (async/chan (max 1 (count peers)))
          deadline (async/timeout reply-timeout-ms)
          reply!   (fn [peer reply]
                     (observe/event! t {:type :peer-result :peer peer :reply reply}))]

      (doseq [peer peers]
        (ask! send! results peer verb args))

      (loop [silent (set peers)]
        (when (seq silent)
          (let [[answer from] (async/alts!! [results deadline])]
            (if (= from deadline)
              (doseq [peer silent]
                (reply! peer :noreply))
              (let [[peer reply] answer]
                ;; a send that gave up says so here as the deadline would: no data
                (reply! peer (if (= :noreply (reply-status reply)) :noreply reply))
                (recur (disj silent peer)))))))
      nil)))


(defn- remember!
  "Keeps ENTRY as a new job and returns its id."
  [entry]
  (let [id (swap! next-id* inc)]
    (swap! jobs* (fn [jobs]
                   (->> (assoc jobs id (assoc entry :id id))
                        (sort-by key)
                        (take-last keep-jobs)
                        (into {}))))
    id))


(defn act!
  "Starts verb against targets on an async thread; returns the job id."
  [send! app verb targets args]
  (let [t  (-> (task/->task verb (fanout send! verb targets args))
               (observe/with-reducer :replies replies {}))
        id (remember! {:task t :verb verb :targets targets :app app})]
    (task/start! t)
    id))


(defn run-local!
  "A cold lib.task the console runs itself — no peer, so no targets; its own progress is the view."
  [app verb t]
  (let [id (remember! {:task t :verb verb :targets [] :app app :local true})]
    (task/start! t)
    id))


(defn- shown-status [verb status]
  (if (and (#{:restart :poweroff} verb) (= :ok status)) :accepted status))


(defn- local-view
  "A local job's progress, its last message, and how it ended."
  [task]
  (let [{:keys [state] {:keys [progress message]} :progress} @task]
    (cond-> {:progress progress
             :message  message}
      (= :error (:state state)) (assoc :error (:message state))
      (:value state)            (assoc :result (:value state)))))


(defn- job-view [{:keys [id task verb targets app local]}]
  (let [{:keys [replies state]} @task
        data    (into {} (keep (fn [[peer reply]]
                                 (when-let [d (reply-data reply)] [peer d])))
                      replies)]
    (cond-> {:job      id
             :verb     verb
             :app      app
             :finished (contains? #{:done :error} (:state state))
             :peers    (into {}
                             (map (fn [peer]
                                    [peer (if-let [reply (get replies peer)]
                                          (shown-status verb (reply-status reply))
                                          :pending)]))
                             targets)}
      (seq data) (assoc :data data)
      local      (merge (local-view task)))))

(defn job [id]
  (some-> (get @jobs* id) job-view))

(defn jobs []
  (->> @jobs* (sort-by key) vals (mapv job-view)))

(defn- app-jobs [app]
  (->> @jobs* (sort-by key) vals (filter #(= app (:app %)))))


(defn latest-action
  "The app's most recent job, running or not — a failure stays readable after it ends, which
   `active-action` (the busy gate) cannot do."
  [app]
  (some-> (last (app-jobs app)) job-view))


(defn active-action
  "The app's single running action: its latest unfinished job, nil when idle."
  [app]
  (some-> (->> @jobs*
               (sort-by key)
               vals
               (filter #(= app (:app %)))
               (remove #(task/finished? (:task %)))
               last)
          job-view))
