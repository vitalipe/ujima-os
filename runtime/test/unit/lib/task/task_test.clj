(ns lib.task.task-test
  (:require [clojure.test :refer [deftest is testing]]
            [lib.observe :as observe]
            [lib.task :as task]))


(defn- settle [pred]
  (let [deadline (+ (System/currentTimeMillis) 3000)]
    (while (and (not (pred)) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 5))
    (pred)))


(defn- within
  "What F gives on its own thread, or :timeout — a test never hangs on a task."
  [f]
  (deref (future (f)) 3000 :timeout))


(defn- error-in
  "The error a snapshot ended on: its state without the state's name."
  [snapshot]
  (dissoc (:state snapshot) :state))


(defn- progress-of [t]
  (select-keys (:progress @t) [:progress :message]))


(defn- readers
  "How many readers wait on T for its next snapshot."
  [t]
  (count (.getWatches ^clojure.lang.Atom (get-in t [:inner :state*]))))


(defn- counting
  "A reducer that counts the events of TYPE."
  [type]
  (fn [n event] (if (= type (:type event)) (inc n) n)))


;; ── a cold task, and its start ──────────────────────────────────────────────

(deftest ->task-creates-a-cold-task
  (let [ran (atom false)
        t   (task/->task :install (fn [_] (reset! ran true)))]

    (is (task/task? t))
    (is (= :new (task/task->state t)))
    (is (false? (task/finished? t)))
    (is (false? @ran) "made, not run")

    (is (= {:opts        {:name :install}
            :state       {:state :new}
            :progress    {:progress 0 :message nil}
            :started-at  nil
            :finished-at nil}
           @t))))


(deftest the-state-holds-what-belongs-to-it
  (let [gate (promise)
        t    (task/->task :fetch (fn [_] @gate 7))]
    (is (= {:state :new} (:state @t)))
    (task/start! t)
    (is (= {:state :running} (:state @t)))
    (deliver gate true)
    (is (= {:state :done :value 7} (:state (task/join!! t))) "what it came to"))

  (let [t (task/->task :fetch (fn [_] (throw (ex-info "no disk" {:error :disk/gone :disk "sda" :state :mounted}))))]
    (is (= {:state     :error
            :error     :disk/gone
            :message   "no disk"
            :disk      "sda"
            :exception {:class "clojure.lang.ExceptionInfo"}}
           (:state (task/start!! t)))
        "the error, flat; the state's name is the task's own, whatever was thrown")))


(deftest a-cold-task-takes-no-events
  (let [t (task/->task :install (fn [_] nil))]
    (is (nil? (task/progress! t 40 "early")))
    (is (nil? (observe/event! t {:type :anything})))
    (is (= :new (task/task->state t)))
    (is (= {:progress 0 :message nil} (:progress @t)))))


(deftest two-starts-race-and-one-body-runs
  (dotimes [_ 40]
    (let [runs  (atom 0)
          go    (promise)
          t     (task/->task :once (fn [_] (swap! runs inc)))
          tries (mapv (fn [_]
                        (future
                          @go
                          (try
                            (task/start! t)
                            :started
                            (catch clojure.lang.ExceptionInfo e
                              (:error (ex-data e))))))
                      (range 4))]
      (deliver go true)
      (is (= {:started 1 :task/running 3}
             (frequencies (map #(deref % 3000 :timeout) tries))))
      (is (settle #(task/finished? t)))
      (is (= 1 @runs)))))


(deftest start!-claims-before-it-returns
  (let [gate (promise)
        t    (task/->task :install (fn [_] @gate :ok))]
    (is (identical? t (task/start! t)) "returns the task")
    (is (= :running (task/task->state t)) "claimed already")
    (is (= :task/running
           (try (task/start! t) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))))
    (deliver gate true)
    (is (settle #(task/finished? t)))
    (is (= :ok (task/result! t)))))


(deftest opts-given-at-the-start-go-over-the-task's-own
  (let [gate (promise)
        t    (-> (task/->task :unpack-to-partition (fn [_] @gate :ok))
                 (observe/with-reducer :timeline task/timeline))]
    (is (= {:name :unpack-to-partition} (:opts @t)) "what it was made with, while cold")

    (task/start! t {:name :boot :slot :b})
    (is (= {:name :boot :slot :b} (:opts @t)))
    (is (= {:type :started :opts {:name :boot :slot :b}}
           (dissoc (first (:timeline @t)) :time))
        "every reducer gets them on the start")

    (observe/event! t {:type :join :opts {:progress-span [0 50]}})
    (is (= :boot (get-in @t [:opts :name])) "a join's opts are the join's, not the task's")
    (deliver gate true)
    (is (settle #(task/finished? t)))))


(deftest a-title-in-the-opts-is-the-message-a-task-starts-with
  (let [gate (promise)
        t    (task/->task :verify (fn [t] @gate (task/progress! t 40 "checking") :ok))]
    (is (nil? (get-in @t [:progress :message])) "nothing while cold")
    (task/start! t {:title "fsck + grow the root fs"})
    (is (= {:progress 0 :message "fsck + grow the root fs"} (:progress @t)))
    (deliver gate true)
    (is (= {:progress 100 :message "checking"} (:progress (task/join!! t)))
        "its own progress replaces it")))


(deftest opts-is-a-slot-like-the-others
  (let [t (-> (task/->task :install (fn [_] :ok))
              (observe/with-reducer :opts (fn [opts _] opts) {:name :mine}))]
    (is (= {:name :mine} (:opts (task/start!! t))) "nothing is reserved")))


(deftest start!!-runs-a-cold-task-and-returns-its-final-snapshot
  (let [t        (task/->task :install (fn [t] (task/progress! t 40 "almost") {:ok true}))
        snapshot (within #(task/start!! t))]
    (is (= snapshot @t))
    (is (= :done (get-in snapshot [:state :state])))
    (is (= {:ok true} (get-in snapshot [:state :value])))
    (is (= {:progress 100 :message "almost"} (:progress snapshot)) "done reads as 100")
    (is (instance? java.time.Instant (:started-at snapshot)))
    (is (not (.isBefore ^java.time.Instant (:finished-at snapshot) (:started-at snapshot))))))


(deftest a-finished-task-is-not-run-again
  (let [runs (atom 0)
        t    (task/->task :install (fn [_] (swap! runs inc)))
        end  (task/start!! t)]
    (doseq [start [task/start! task/start!!]]
      (is (= :task/running
             (try (start t) (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))))
    (is (= end (within #(task/join!! t))) "joining it again gives the same end, at once")
    (is (= 1 @runs))))


(deftest join!!-waits-for-a-task-someone-else-started
  (let [runs   (atom 0)
        gate   (promise)
        t      (task/start! (task/->task :install (fn [_] (swap! runs inc) @gate :ok)))
        joined (mapv (fn [_] (future (task/join!! t))) (range 3))]
    (is (settle #(= 3 (readers t))))
    (is (not-any? realized? joined) "it blocks while the task runs")
    (deliver gate true)
    (is (= [:done :done :done] (mapv #(get-in (deref % 3000 nil) [:state :state]) joined)))
    (is (= 1 @runs))
    (is (zero? (readers t)))))


;; ── reading: the snapshot, the value, the error ─────────────────────────────

(deftest reading-a-running-task-does-not-wait
  (let [gate (promise)
        t    (task/start! (task/->task :install (fn [t] (task/progress! t 30 "working") @gate :ok)))]
    (is (settle #(= 30 (get-in @t [:progress :progress]))))
    (is (= :running (within #(task/task->state t))))
    (is (nil? (within #(get-in @t [:state :value]))))
    (is (= {:error :task/not-finished :task :install :task-state :running}
           (within #(try (task/result! t) (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        "result! says so, it does not wait either")
    (deliver gate true)
    (is (settle #(task/finished? t)))))


(deftest a-task-can-succeed-with-nil-or-false
  (doseq [v [nil false]]
    (let [t (task/->task :quiet (fn [_] v))]
      (is (= :done (get-in (task/start!! t) [:state :state])))
      (is (= v (get-in @t [:state :value])))
      (is (= v (task/result! t))))))


(deftest a-body-that-throws-ends-the-task-as-error
  (let [t (task/->task :install (fn [_] (throw (ex-info "disk gone" {:error :disk/gone :disk "sda"}))))]

    (is (= :error (get-in (task/start!! t) [:state :state])) "start!! returns; the failure is on the task")
    (is (= {:error     :disk/gone
            :message   "disk gone"
            :disk      "sda"
            :exception {:class "clojure.lang.ExceptionInfo"}}
           (error-in @t))
        "what was thrown, its message, and the exception as data")
    (is (nil? (get-in @t [:state :value])))
    (is (some? (:finished-at @t)))
    (let [thrown (try (task/result! t) (catch clojure.lang.ExceptionInfo e e))]
      (is (= "disk gone" (ex-message thrown)))
      (is (= (dissoc (error-in @t) :message) (ex-data thrown)) "result! throws the error, made from the map"))))


(deftest an-error-without-a-label-or-a-message-still-reads
  (is (= {:error :task/failed :message "plain" :exception {:class "java.lang.Exception"}}
         (error-in (task/start!! (task/->task :t (fn [_] (throw (Exception. "plain"))))))))
  (is (= {:error :task/failed :message "java.lang.Exception" :exception {:class "java.lang.Exception"}}
         (error-in (task/start!! (task/->task :t (fn [_] (throw (Exception.)))))))
      "the class stands in for a missing message"))


(deftest an-error-keeps-the-causes-of-its-exception-as-data
  (let [cause (java.io.FileNotFoundException. "/no/such/file")
        t     (task/->task :read
                           (fn [_]
                             (throw (ex-info "Could not read the pack head"
                                             {:error :pack/unreadable}
                                             (RuntimeException. "wrapped" cause)))))]
    (is (= {:class "clojure.lang.ExceptionInfo"
            :cause {:class   "java.lang.RuntimeException"
                    :message "wrapped"
                    :cause   {:class "java.io.FileNotFoundException" :message "/no/such/file"}}}
           (get-in (task/start!! t) [:state :exception])))
    (is (= (error-in @t) (read-string (pr-str (error-in @t)))) "plain data: it prints and reads back")))


(deftest an-error-event-ends-a-task-with-no-exception-involved
  (let [gate  (promise)
        tried (promise)
        t     (task/start! (task/->task :read (fn [t] @gate (deliver tried (task/done! t :late)))))]
    (is (some? (task/error! t {:error :peer/gone :message "The peer went away" :peer "e97b"})))
    (is (= :error (task/task->state t)))
    (is (= {:error :peer/gone :message "The peer went away" :peer "e97b"} (error-in @t)))
    (is (= ["The peer went away" {:error :peer/gone :peer "e97b"}]
           (try (task/result! t) (catch clojure.lang.ExceptionInfo e [(ex-message e) (ex-data e)]))))
    (deliver gate true)
    (is (nil? (deref tried 3000 :timeout)) "the body runs on, and what it says later is refused"))

  (testing "an error with no label gets the general one"
    (let [gate (promise)
          t    (task/start! (task/->task :read (fn [_] @gate)))]
      (task/error! t {:message "gave up"})
      (is (= {:error :task/failed :message "gave up"} (error-in @t)))
      (deliver gate true))))


(deftest a-finished-task-takes-nothing-more
  (let [t     (task/->task :install (fn [t] (task/progress! t 40 "almost") :ok))
        final (task/start!! t)]
    (is (nil? (task/progress! t 99 "late")))
    (is (nil? (observe/event! t {:type :anything})))
    (is (nil? (task/done! t :again)))
    (is (nil? (task/error! t {:message "late"})))
    (is (identical? final @t))
    (is (= :ok (task/result! t)))))


;; ── progress ────────────────────────────────────────────────────────────────

(deftest progress!-is-clamped-and-rounded
  (let [seen (atom [])
        t    (task/->task :install
                          (fn [t]
                            (doseq [[n message] [[-10 "too low"] [42.6 "middle"] [200 "too high"]]]
                              (task/progress! t n message)
                              (swap! seen conj (progress-of t)))))]
    (task/start!! t)
    (is (= [{:progress 0 :message "too low"}
            {:progress 43 :message "middle"}
            {:progress 100 :message "too high"}]
           @seen))))


(deftest progress!-without-a-message-clears-it
  (let [seen (atom nil)
        t    (task/->task :install
                          (fn [t]
                            (task/progress! t 10 "starting")
                            (let [event (task/progress! t 25)]
                              (reset! seen [(dissoc event :time) (progress-of t)]))))]
    (task/start!! t)
    (is (= [{:type :progress :progress 25 :message nil}
            {:progress 25 :message nil}]
           @seen))))


;; ── reducers ────────────────────────────────────────────────────────────────

(deftest with-reducer-adds-a-slot-every-event-reaches
  (let [t (-> (task/->task :install (fn [t] (task/progress! t 10) (observe/event! t {:type :note}) :ok))
              (observe/with-reducer :types (fn [types event] (conj types (:type event))) []))]
    (is (= [] (:types @t)) "the initial value is there while cold")
    (task/start!! t)
    (is (= [:started :progress :note :done] (:types @t)))))


(deftest with-reducer-replaces-a-built-in-one
  (let [t (-> (task/->task :install (fn [t] (task/progress! t 10 "loud") :ok))
              (observe/with-reducer :progress
                (fn [shouted event]
                  (if (= :progress (:type event)) (.toUpperCase ^String (:message event)) shouted))
                ""))]
    (task/start!! t)
    (is (= "LOUD" (:progress @t)))
    (is (= :done (task/task->state t)) "the others are untouched")))


(deftest with-reducer-is-for-cold-tasks
  (let [t (task/->task :install (fn [_] nil))]
    (task/start!! t)
    (is (= :task/running
           (try (observe/with-reducer t :late (fn [v _] v))
                (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))))
    (is (not (contains? @t :late)))))


(deftest all-slots-of-one-event-are-published-together
  (let [gate    (promise)
        t       (-> (task/->task :busy (fn [_] @gate :ok))
                    (observe/with-reducer :ticks (counting :tick) 0)
                    (observe/with-reducer :sum (fn [n e] (if (= :tick (:type e)) (+ n (:n e)) n)) 0)
                    (task/start!))
        reader  (future
                  (loop [last-ticks 0 whole? true ordered? true]
                    (let [{:keys [ticks sum] {:keys [state]} :state} @t
                          whole?   (and whole? (= sum (* 2 ticks)))
                          ordered? (and ordered? (<= last-ticks ticks))]
                      (if (= :running state)
                        (recur ticks whole? ordered?)
                        {:whole? whole? :ordered? ordered?}))))
        writers (mapv (fn [_] (future (dotimes [_ 500] (observe/event! t {:type :tick :n 2}))))
                      (range 8))]

    (doseq [w writers] (deref w 10000 :timeout))
    (deliver gate true)

    (is (= {:whole? true :ordered? true} (deref reader 3000 :timeout))
        "no reader saw one slot ahead of the other, or the count go back")
    (is (= 4000 (:ticks @t)) "none lost, none twice")
    (is (= 8000 (:sum @t)))))


(deftest an-event-that-changes-nothing-publishes-nothing
  (let [seen (atom [])
        t    (task/->task :install
                          (fn [t]
                            (task/progress! t 10 "same")
                            (swap! seen conj @t)
                            (is (some? (task/progress! t 10 "same")) "taken all the same")
                            (is (some? (observe/event! t {:type :nobody-listens})))
                            (swap! seen conj @t)))]
    (task/start!! t)
    (is (identical? (first @seen) (second @seen)) "the very same snapshot, not an equal one")))


(deftest a-reducer-that-throws-ends-the-task
  (testing "on an event of the body: the event is dropped, the task ends, the body gets the throw"
    (let [caught (promise)
          t      (-> (task/->task :install
                                  (fn [t]
                                    (task/progress! t 10 "fine")
                                    (try
                                      (observe/event! t {:type :bad :n 1})
                                      (catch clojure.lang.ExceptionInfo e
                                        (deliver caught [(:error (ex-data e)) (task/task->state t) (progress-of t)])
                                        (throw e)))))
                     (observe/with-reducer :fragile
                       (fn [n event] (if (= :bad (:type event)) (throw (Exception. "no")) (inc n)))
                       0))]
      (task/start!! t)
      ;; the task has ended by now; its body hears of it a moment later
      (is (= [:task/reducer-failed :error {:progress 10 :message "fine"}] (deref caught 3000 :timeout))
          "ended already when the body hears of it")
      (let [error (error-in @t)]
        (is (= :task/reducer-failed (:error error)) "told apart from a body's own failure")
        (is (= "Reducer :fragile failed on :bad: no" (:message error)))
        (is (= :fragile (:slot error)))
        (is (= {:type :bad :n 1} (dissoc (:event error) :time)) "the whole event it failed on")
        (is (= {:class "clojure.lang.ExceptionInfo"
                :cause {:class "java.lang.Exception" :message "no"}}
               (:exception error))))))

  (testing "on an event from outside: the task ends too, and the sender gets the throw"
    (let [gate (promise)
          t    (-> (task/->task :install (fn [_] @gate :ok))
                   (observe/with-reducer :fragile
                     (fn [n event] (if (= :bad (:type event)) (throw (Exception. "no")) n))
                     :kept)
                   (task/start!))]
      (is (= :task/reducer-failed
             (try (observe/event! t {:type :bad}) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))))
      (is (= :error (task/task->state t)))
      (is (= :task/reducer-failed (get-in @t [:state :error])))
      (deliver gate true)))

  (testing "on :started: the task ends before its body runs"
    (let [ran (atom false)
          t   (-> (task/->task :install (fn [_] (reset! ran true)))
                  (observe/with-reducer :fragile (fn [_ _] (throw (Exception. "no")))))]
      (is (= :task/reducer-failed
             (try (task/start! t) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))))
      (is (= :error (task/task->state t)))
      (is (= :started (get-in @t [:state :event :type])))
      (is (false? @ran))))

  (testing "on :done: the task ends as :error, and its value is not kept"
    (let [t (-> (task/->task :install (fn [_] :ok))
                (observe/with-reducer :fragile
                  (fn [n event] (if (= :done (:type event)) (throw (Exception. "no")) n))
                  :kept))]
      (is (= :error (get-in (within #(task/start!! t)) [:state :state])))
      (is (= [:task/reducer-failed :fragile :done]
             ((juxt :error :slot (comp :type :event)) (error-in @t))))
      (is (nil? (get-in @t [:state :value])))))

  (testing "on :error: the task ends for the reducer, and what it was failing with is in the event"
    (let [t (-> (task/->task :install (fn [_] (throw (ex-info "no space left" {:error :disk/full}))))
                (observe/with-reducer :fragile
                  (fn [n event] (if (= :error (:type event)) (throw (Exception. "no")) n))
                  :kept))]
      (is (= :error (within #(get-in (task/start!! t) [:state :state]))))
      (is (= :kept (:fragile @t)) "on that last event a reducer that throws keeps its slot")
      (is (= :task/reducer-failed (get-in @t [:state :error])))
      (is (= {:error :disk/full :message "no space left" :exception {:class "clojure.lang.ExceptionInfo"}}
             (get-in @t [:state :event :error]))))))


;; ── snapshots: waiting on a task ────────────────────────────────────────────

(defn- first-of [reducible]
  (reduce (fn [_ x] (reduced x)) nil reducible))


(deftest snapshots-run-from-the-current-one-to-the-final-one
  (let [gate (promise)
        t    (task/start! (task/->task :install (fn [t] (task/progress! t 30 "working") @gate :ok)))
        _    (settle #(= 30 (get-in @t [:progress :progress])))
        seen (future (into [] (task/snapshots t)))]
    (Thread/sleep 30)
    (is (not (realized? seen)) "it waits while the task runs")
    (deliver gate true)
    (let [seen (deref seen 3000 :timeout)]
      (is (vector? seen))
      (is (= {:progress 30 :message "working"} (:progress (first seen))) "from where the task stands")
      (is (= :done (get-in (last seen) [:state :state])))
      (is (= @t (last seen)))
      (is (apply distinct? seen) "no snapshot twice"))))


(deftest snapshots-are-a-reducible-and-not-a-seq
  (let [t (task/->task :install (fn [_] :ok))]
    (task/start!! t)
    (is (thrown? Exception (doall (seq (task/snapshots t)))))
    (is (= [:done] (into [] (map (comp :state :state)) (task/snapshots t))))))


(deftest a-late-reader-gets-the-final-snapshot-only
  (let [t (task/->task :install (fn [t] (dotimes [i 50] (task/progress! t i)) :ok))]
    (task/start!! t)
    (is (= [@t] (within #(into [] (task/snapshots t)))))))


(deftest snapshots-that-nobody-reduces-cost-the-task-nothing
  (let [t      (task/->task :install (fn [t] (dotimes [i 2000] (task/progress! t (mod i 100) (str i))) :ok))
        unread (task/snapshots t)]
    (is (zero? (readers t)) "nobody reads until somebody reduces")
    (is (= :done (within #(get-in (task/start!! t) [:state :state]))) "2000 updates, none taken")
    (is (= [@t] (within #(into [] unread))) "made before the task ran, reduced after it ended")
    (is (= [@t] (within #(into [] unread))) "and it can be reduced again")))


(deftest a-transducer-over-snapshots-takes-one-at-a-time
  (let [gate (promise)
        t    (task/start! (task/->task :install (fn [t] (task/progress! t 30 "working") @gate :ok)))
        _    (settle #(= 30 (get-in @t [:progress :progress])))
        seen (atom [])
        done (future (run! #(swap! seen conj %)
                           (eduction (map (comp :state :state)) (dedupe) (task/snapshots t))))]
    (is (settle #(= [:running] @seen)) "no reading ahead: the first one arrives while the task runs")
    (deliver gate true)
    (is (nil? (deref done 3000 :timeout)))
    (is (= [:running :done] @seen))))


(deftest a-reader-that-stops-early-is-let-go-at-once
  (let [gate (promise)
        t    (task/start! (task/->task :install (fn [_] @gate :ok)))]
    (is (= :running (get-in (first-of (task/snapshots t)) [:state :state])))
    (is (zero? (readers t)) "it stopped after one snapshot")
    (is (thrown? Exception (reduce (fn [_ _] (throw (ex-info "reader broke" {}))) nil (task/snapshots t))))
    (is (zero? (readers t)) "it threw")
    (is (= :running (task/task->state t)) "and the task goes on")
    (deliver gate true)))


(deftest readers-are-let-go-when-the-task-ends
  (let [gate   (promise)
        t      (task/start! (task/->task :install (fn [_] @gate :ok)))
        reader #(future (count (into [] (task/snapshots t))))
        one    (reader)
        other  (reader)]
    (is (settle #(= 2 (readers t))))
    (deliver gate true)
    (is (pos? (deref one 3000 0)))
    (is (pos? (deref other 3000 0)) "two readers: nobody takes the other's ending")
    (is (zero? (readers t)))
    (is (= [@t] (within #(into [] (task/snapshots t)))))
    (is (zero? (readers t)) "a reader of an ended task leaves nothing behind")))


(deftest a-task-that-has-not-started-has-no-snapshots-to-read
  (let [t (task/->task :install (fn [_] :ok))]
    (is (= :task/not-started
           (try (run! identity (task/snapshots t)) (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))
        "no waiting for a start that may never come")
    (is (zero? (readers t)))
    (is (= :new (task/task->state t)))))


;; ── the timeline ────────────────────────────────────────────────────────────

(defn- types [timeline]
  (mapv :type timeline))


(deftest a-timeline-keeps-every-event-in-order
  (let [t (-> (task/->task :install (fn [t] (task/progress! t 10 "a") (observe/event! t {:type :note}) :ok))
              (observe/with-reducer :timeline task/timeline))]
    (is (nil? (:timeline @t)) "nothing while cold")
    (task/start!! t)
    (is (= [{:type :started :opts (:opts @t)}
            {:type :progress :progress 10 :message "a"}
            {:type :note}
            {:type :done :value :ok}]
           (mapv #(dissoc % :time) (:timeline @t))))
    (is (every? #(instance? java.time.Instant (:time %)) (:timeline @t)))
    (is (= (:time (first (:timeline @t))) (:started-at @t)) "one timestamp per event, shared by its readers")
    (is (= (:time (peek (:timeline @t))) (:finished-at @t)))))


(deftest a-joined-child-holds-one-entry-of-a-timeline-its-latest-snapshot
  (let [gate   (promise)
        child  (task/->task :write (fn [t] (task/progress! t 30 "half") @gate (task/progress! t 60 "more") :ok))
        parent (-> (task/->task :install (fn [t] (task/join!! t (task/start! child) {:progress-span [0 50]}) :ok))
                   (observe/with-reducer :timeline task/timeline)
                   (task/start!))
        entry  #(peek (:timeline @parent))]
    (is (settle #(= 30 (get-in (entry) [:child :progress :progress]))))
    (is (= [:started :join :child] (types (:timeline @parent))) "while it runs, where it stands")

    (deliver gate true)
    (is (settle #(task/finished? parent)))
    (is (= [:started :join :child :done] (types (:timeline @parent))))
    (is (= @child (:child (nth (:timeline @parent) 2))) "its end")))


(deftest a-child-with-a-timeline-brings-its-own-events-along
  (let [leaf   (-> (task/->task :fsck (fn [t] (task/progress! t 50 "checking") :clean))
                   (observe/with-reducer :timeline task/timeline))
        child  (-> (task/->task :write (fn [t]
                                         (task/progress! t 30 "a")
                                         (task/join!! t (task/start! leaf))
                                         (task/progress! t 60 "b")
                                         :ok))
                   (observe/with-reducer :timeline task/timeline))
        parent (-> (task/->task :install (fn [t]
                                           (task/progress! t 5 "before")
                                           (task/join!! t (task/start! child))
                                           (task/progress! t 90 "after")
                                           :ok))
                   (observe/with-reducer :timeline task/timeline))
        mine   (:timeline (task/start!! parent))
        theirs (get-in (nth mine 3) [:child :timeline])]
    (is (= [:started :progress :join :child :progress :done] (types mine)))
    (is (= [:started :progress :join :child :progress :done] (types theirs)) "nothing of it is lost")
    (is (= [:started :progress :done] (types (get-in (nth theirs 3) [:child :timeline])))
        "and so on down")))


(deftest a-timeline-tells-children-apart-by-the-join-between-them
  (let [join  {:type :join}
        child (fn [name %] {:type :child :child {:opts {:name name} :progress {:progress %}}})
        seen  (fn [events] (mapv (fn [{:keys [type child]}]
                                   (if child [(get-in child [:opts :name]) (get-in child [:progress :progress])] type))
                                 (reduce task/timeline nil events)))]
    (is (= [:join [:a 60] :join [:b 10]]
           (seen [join (child :a 30) (child :a 60) join (child :b 10)]))
        "one after the other: an entry each, its latest snapshot")
    (is (= [:join :join [:a 60]]
           (seen [join join (child :a 30) (child :b 10) (child :a 60)]))
        "two at the same moment share one entry")))


;; ── what a task holds ───────────────────────────────────────────────────────

(defn retained-after
  "The whole state of a task after N rounds: a progress update and one event from one of
   100 peers each round. A structural check — it measures no memory."
  [n]
  (let [t (-> (task/->task :long
                           (fn [t]
                             (dotimes [i n]
                               (task/progress! t (mod i 101) "working")
                               (observe/event! t {:type :seen :peer (mod i 100)}))))
              (observe/with-reducer :peers
                (fn [peers event] (if (= :seen (:type event)) (assoc peers (:peer event) true) peers))
                {}))]
    (task/start!! t)
    t))


(defn bounded?
  "True when TASK holds only its snapshot: no slot larger than the 100 peers."
  [task]
  (and (= #{:inner :code} (set (keys task)))
       (every? #(or (not (coll? %)) (<= (count %) 100)) (vals @task))))


(deftest a-task-holds-its-snapshot-and-no-history
  (let [few  (retained-after 10)
        many (retained-after 50000)]
    (is (bounded? few))
    (is (bounded? many))
    (is (= (set (keys @few)) (set (keys @many))))
    (is (= 10 (count (:peers @few))))
    (is (= 100 (count (:peers @many))) "100,000 events later: the same 100 entries")))


;; ── join ────────────────────────────────────────────────────────────────────

(deftest join!!-maps-a-child's-progress-onto-its-parent's
  (let [gate   (promise)
        child  (task/->task :child (fn [c] (task/progress! c 25 "a quarter") @gate :child-value))
        parent (task/->task :parent
                            (fn [p]
                              (task/progress! p 10 "before")
                              (task/join!! p (task/start! child) {:progress-span [10 50]})
                              (progress-of p)))]
    (task/start! parent)

    (is (settle #(= 20 (get-in @parent [:progress :progress]))) "10 + a quarter of the 40 to go")
    (is (= "a quarter" (get-in @parent [:progress :message])))
    (is (= :running (task/task->state parent)))

    (deliver gate true)
    (is (settle #(task/finished? parent)))
    (is (= {:progress 50 :message "done"} (task/result! parent)) "the child's :done earns the target")
    (is (= :child-value (get-in @child [:state :value])))
    (is (zero? (readers child)))))


(deftest join!!-leaves-the-message-alone-until-the-child-speaks
  (let [gate   (promise)
        child  (task/->task :child (fn [_] @gate nil))
        parent (task/->task :parent
                            (fn [p]
                              (task/progress! p 10 "disks ok")
                              (task/join!! p (task/start! child) {:progress-span [10 50]})))]
    (task/start! parent)
    (is (settle #(= :running (task/task->state child))))
    (Thread/sleep 30)
    (is (= {:progress 10 :message "disks ok"} (progress-of parent)))
    (deliver gate true)
    (is (settle #(task/finished? parent)))))


(deftest join!!-follows-a-running-child-from-where-it-stands
  (let [gate   (promise)
        child  (task/start! (task/->task :child
                                       (fn [c]
                                         (dotimes [i 50] (task/progress! c i "history"))
                                         (task/progress! c 50 "half")
                                         @gate
                                         :late)))
        _      (settle #(= 50 (get-in @child [:progress :progress])))
        parent (-> (task/->task :parent (fn [p] (task/join!! p child {:progress-span [0 80]}) nil))
                   (observe/with-reducer :joins (counting :join) 0)
                   (observe/with-reducer :updates (counting :child) 0)
                   (task/start!))]

    (is (settle #(= 40 (get-in @parent [:progress :progress]))) "half of the 80 to go")
    (is (= 1 (:updates @parent)) "one event for where it stands, none for its history")

    (deliver gate true)
    (is (settle #(task/finished? parent)))
    (is (= 2 (:updates @parent)))
    (is (= 1 (:joins @parent)) "the join itself is told once")
    (is (= :done (task/task->state parent)))))


(deftest join!!-takes-a-finished-child-at-once
  (let [child  (doto (task/->task :child (fn [c] (task/progress! c 40 "was here") 7))
                 (task/start!!))
        parent (-> (task/->task :parent
                                (fn [p]
                                  (task/join!! p child {:progress-span [0 30]})
                                  (progress-of p)))
                   (observe/with-reducer :timeline task/timeline))]
    (is (= :done (within #(get-in (task/start!! parent) [:state :state]))))
    (is (= {:progress 30 :message "done"} (task/result! parent)))
    (let [events (:timeline @parent)]
      (is (= [:started :join :child :done] (mapv :type events)))
      (is (= {:type :join :opts {:progress-span [0 30]}} (dissoc (events 1) :time))
          "what the caller said of the join, and nothing of the child itself")
      (is (= {:type :child :opts {:progress-span [0 30]} :child @child} (dissoc (events 2) :time))
          "and each of its child events says it again"))))


(deftest the-progress-slot-shows-nothing-of-the-join-it-is-in
  (let [gate   (promise)
        child  (task/->task :child (fn [c] (task/progress! c 50 "half") @gate :ok))
        parent (-> (task/->task :parent
                                (fn [p]
                                  (task/progress! p 10 "before")
                                  (task/join!! p (task/start! child) {:progress-span [10 50]})))
                   (observe/with-reducer :joins (counting :join) 0)
                   (task/start!))]
    (is (settle #(= 1 (:joins @parent))))
    (is (settle #(= {:progress 30 :message "half"} (:progress @parent)))
        "mapped onto the 40 to go, and the slot holds those two keys alone")
    (deliver gate true)
    (is (settle #(task/finished? parent)))))


(deftest every-child-event-says-its-own-span
  (let [gate  (promise)
        t     (task/start! (task/->task :parent (fn [_] @gate nil)))
        child (fn [span %] {:type  :child
                            :opts  (when span {:progress-span span})
                            :child {:state {:state :running} :progress {:progress % :message (str %)}}})]
    (observe/event! t (child [0 50] 50))
    (is (= {:progress 25 :message "50"} (progress-of t)))

    (observe/event! t (child [50 100] 50))
    (is (= {:progress 75 :message "50"} (progress-of t)) "another join at the same moment, on a span of its own")

    (observe/event! t (child [0 50] 100))
    (is (= {:progress 50 :message "100"} (progress-of t)) "the first one again: nothing was kept from the second")

    (observe/event! t (child nil 10))
    (is (= {:progress 50 :message "100"} (progress-of t)) "a join that gave no span moves nothing")
    (deliver gate true)
    (is (settle #(task/finished? t)))))


(deftest a-join-that-moves-nothing-publishes-nothing
  (let [gate     (promise)
        child    (task/->task :child (fn [_] @gate :ok))
        before   (promise)
        parent   (task/start! (task/->task :parent
                                           (fn [p]
                                             (deliver before @p)
                                             (task/join!! p (task/start! child) {:progress-span [0 50]}))))]
    (is (settle #(= :running (task/task->state child))))
    (Thread/sleep 30)
    (is (identical? (deref before 3000 nil) @parent)
        "the join began and the child is silent: nothing a reader could see")
    (deliver gate true)
    (is (settle #(task/finished? parent)))))


(deftest every-reducer-takes-each-event-once-whoever-sends-it
  (let [gate   (promise)
        took   (fn []
                 (let [n (volatile! 0)]
                   (fn [_ event] (if (= :tick (:type event)) (vswap! n inc) @n))))
        t      (-> (task/->task :install (fn [_] @gate :ok))
                   (observe/with-reducer :took (took) 0)
                   (task/start!))
        go     (promise)
        senders (mapv (fn [_] (future @go (dotimes [_ 500] (observe/event! t {:type :tick})))) (range 8))]
    (deliver go true)
    (run! #(deref % 5000 nil) senders)
    (is (= 4000 (:took @t)) "a reducer with state of its own counted no event twice")
    (deliver gate true)
    (is (settle #(task/finished? t)))))


(deftest join!!-without-a-target-leaves-progress-alone
  (let [child  (task/->task :child (fn [c] (task/progress! c 90 "mine") nil))
        parent (task/->task :parent
                            (fn [p]
                              (task/progress! p 10 "before")
                              (task/join!! p (task/start! child))
                              (progress-of p)))]
    (task/start!! parent)
    (is (= {:progress 10 :message "before"} (task/result! parent)))))


(deftest children-started-ahead-are-joined-one-at-a-time
  (let [gates    (vec (repeatedly 3 promise))
        children (mapv (fn [i]
                         (task/start! (task/->task (keyword (str "child-" i))
                                                 (fn [c] (task/progress! c 50 (str "half of " i)) @(gates i) i))))
                       (range 3))
        _        (settle (fn [] (every? #(= 50 (get-in (deref %) [:progress :progress])) children)))
        parent   (task/start!
                   (task/->task :parent
                                (fn [p]
                                  (task/join!! p (children 0) {:progress-span [0 30]})
                                  (task/join!! p (children 1) {:progress-span [30 60]})
                                  (task/join!! p (children 2) {:progress-span [60 100]})
                                  (mapv #(get-in (deref %) [:state :value]) children))))]

    (is (settle #(= {:progress 15 :message "half of 0"} (progress-of parent)))
        "the second and third are half done too, and count for nothing yet")

    (deliver (gates 0) true)
    (is (settle #(= {:progress 45 :message "half of 1"} (progress-of parent)))
        "the next join starts from the 30 the first one earned")

    (deliver (gates 1) true)
    (is (settle #(= {:progress 80 :message "half of 2"} (progress-of parent))))

    (deliver (gates 2) true)
    (is (settle #(task/finished? parent)))
    (is (= [0 1 2] (task/result! parent)))
    (is (every? #(zero? (readers %)) children))))


(deftest a-finished-child-cannot-move-its-parent-again
  (let [child  (task/->task :child (fn [c] (task/progress! c 50 "half") :ok))
        gate   (promise)
        parent (task/start! (task/->task :parent
                                       (fn [p]
                                         (task/join!! p (task/start! child) {:progress-span [0 40]})
                                         (task/progress! p 45 "on my own")
                                         @gate)))]
    (is (settle #(= {:progress 45 :message "on my own"} (progress-of parent))))
    (is (nil? (task/progress! child 99 "late")) "the child is over")
    (Thread/sleep 20)
    (is (= {:progress 45 :message "on my own"} (progress-of parent)))
    (is (zero? (readers child)))
    (deliver gate true)
    (is (settle #(task/finished? parent)))))


(deftest join!!-gives-a-failed-child's-end-and-does-not-throw
  (let [boom   (ex-info "disk gone" {:error :disk/gone :disk "sda"})
        child  (task/->task :write (fn [c] (task/progress! c 50 "half written") (throw boom)))
        parent (task/->task :install
                            (fn [p]
                              (task/progress! p 10 "before")
                              (let [end (task/join!! p (task/start! child) {:progress-span [10 60]})]
                                [(get-in end [:state :state]) (get-in end [:state :message]) (progress-of p)])))]
    (is (= :done (get-in (within #(task/start!! parent)) [:state :state])) "whether a failed child fails its parent is the parent's call")
    (is (= [:error "disk gone" {:progress 35 :message "half written"}] (task/result! parent))
        "the parent stands where the child left it")
    (is (= :disk/gone (try (task/result! child) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))))
    (is (zero? (readers child)))))


(deftest an-event-that-changes-nothing-wakes-no-reader
  (let [gate  (promise)
        t     (task/start! (task/->task :install (fn [_] @gate :ok)))
        seen  (atom [])
        _     (future (run! #(swap! seen conj (get-in % [:state :state])) (task/snapshots t)))]
    (is (settle #(= [:running] @seen)))
    (dotimes [_ 50] (observe/event! t {:type :nobody-listens}))
    (Thread/sleep 30)
    (is (= [:running] @seen))
    (deliver gate true)
    (is (settle #(= [:running :done] @seen)))))


(deftest join!!-needs-a-running-parent
  (let [gate  (promise)
        child (task/start! (task/->task :child (fn [_] @gate :ok)))]
    (testing "a cold parent"
      (let [parent (task/->task :parent (fn [_] nil))]
        (is (= :task/not-running
               (try (task/join!! parent child) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))))))

    (testing "a finished parent"
      (let [parent (doto (task/->task :parent (fn [_] nil)) (task/start!!))]
        (is (= :task/not-running
               (try (task/join!! parent child) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))))))

    (is (zero? (readers child)) "and nobody was left reading the child")
    (deliver gate true)))


(deftest join!!-takes-a-started-child-only
  (let [child  (task/->task :child (fn [_] :ok))
        gate   (promise)
        parent (-> (task/->task :parent (fn [_] @gate nil))
                   (observe/with-reducer :joins (counting :join) 0)
                   (task/start!))
        label-of #(try (%) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))]
    (is (= :task/not-started (within #(label-of (fn [] (task/join!! child))))) "no waiting for a start")
    (is (= :task/not-started (label-of #(task/join!! parent child {:progress-span [0 50]}))))
    (is (= 0 (:joins @parent)) "the parent heard of no join")
    (is (= :new (task/task->state child)) "and the child is not started for it")
    (deliver gate true)))


(deftest many-parents-can-join-one-running-child
  (let [runs    (atom 0)
        gate    (promise)
        child   (task/start! (task/->task :child (fn [_] (swap! runs inc) @gate :ok)))
        parents (mapv (fn [i]
                        (task/start! (task/->task (keyword (str "parent-" i))
                                                (fn [p] (task/join!! p child {:progress-span [0 100]})
                                                  (get-in @child [:state :value])))))
                      (range 4))]
    (is (settle #(= 4 (readers child))))
    (deliver gate true)
    (is (settle (fn [] (every? task/finished? parents))))
    (is (= [:ok :ok :ok :ok] (mapv task/result! parents)))
    (is (= 1 @runs))))


(deftest a-step-is-worth-what-its-parent-gives-it-and-no-more
  ;; unpacking is 0–90% of the install; its check is 0–3% of unpacking
  (let [hold-unpack  (promise)
        hold-install (promise)
        checked      (promise)
        install      (-> (task/->task
                           :install
                           (fn [install]
                             (task/join!!
                               install
                               (task/start!
                                 (task/->task
                                   :unpack
                                   (fn [unpack]
                                     (task/join!! unpack
                                                  (task/start!
                                                    (task/->task :check (fn [check] (task/progress! check 100 "checked"))))
                                                  {:progress-span [0 3]})
                                     (deliver checked true)
                                     @hold-unpack)))
                               {:progress-span [0 90]})
                             @hold-install
                             :installed))
                         (observe/with-reducer :highest
                           (fn [highest {:keys [type child]}]
                             (if (= :child type)
                               (max highest (get-in child [:progress :progress]))
                               highest))
                           0)
                         (task/start!))]

    (is (deref checked 3000 false))
    (is (settle #(= 3 (get-in @install [:progress :progress])))
        "the check finished: 3% of unpacking is about 3% of the install")
    (Thread/sleep 30)
    (is (= 3 (get-in @install [:progress :progress])) "and it stays there, no jump to 90")
    (is (= 3 (:highest @install)) "the install saw unpacking at 3, never the check's own 100")

    (deliver hold-unpack true)
    (is (settle #(= 90 (get-in @install [:progress :progress]))) "unpacking done: 90")
    (is (= :running (task/task->state install)))

    (deliver hold-install true)
    (is (settle #(task/finished? install)))
    (is (= 100 (get-in @install [:progress :progress])))
    (is (= :installed (task/result! install)))))
