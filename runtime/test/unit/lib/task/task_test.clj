(ns lib.task.task-test
  (:require [clojure.test :refer [deftest is testing]]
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


(defn- progress-of [t]
  (select-keys (:progress @t) [:progress :message]))


(defn- counting
  "A reducer that counts the events of TYPE."
  [type]
  (fn [n event] (if (= type (:type event)) (inc n) n)))


;; ── a cold task, and its start ──────────────────────────────────────────────

(deftest ->task-creates-a-cold-task
  (let [ran (atom false)
        t   (task/->task :install (fn [_] (reset! ran true)))]

    (is (task/task? t))
    (is (integer? (get-in @t [:opts :id])))
    (is (= :new (task/task->state t)))
    (is (false? (task/finished? t)))
    (is (false? @ran) "made, not run")

    (is (= {:opts        {:id (get-in @t [:opts :id]) :name :install}
            :state       :new
            :value       nil
            :error       nil
            :progress    {:progress 0 :message nil}
            :started-at  nil
            :finished-at nil}
           @t))))


(deftest a-cold-task-takes-no-events
  (let [t (task/->task :install (fn [_] nil))]
    (is (nil? (task/progress! t 40 "early")))
    (is (nil? (task/event! t {:type :anything})))
    (is (= :new (:state @t)))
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
                              (:type (ex-data e))))))
                      (range 4))]
      (deliver go true)
      (is (= {:started 1 :error/task-running 3}
             (frequencies (map #(deref % 3000 :timeout) tries))))
      (is (settle #(task/finished? t)))
      (is (= 1 @runs)))))


(deftest start!-claims-before-it-returns
  (let [gate (promise)
        t    (task/->task :install (fn [_] @gate :ok))]
    (is (identical? t (task/start! t)) "returns the task")
    (is (= :running (task/task->state t)) "claimed already")
    (is (= :error/task-running
           (try (task/start! t) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
    (deliver gate true)
    (is (settle #(task/finished? t)))
    (is (= :ok (task/result! t)))))


(deftest opts-given-at-the-start-go-over-the-task's-own
  (let [gate (promise)
        t    (-> (task/->task :unpack-to-partition (fn [_] @gate :ok))
                 (task/with-reducer :trace (task/recorder 10)))
        id   (get-in @t [:opts :id])]
    (is (= {:id id :name :unpack-to-partition} (:opts @t)) "what it was made with, while cold")

    (task/start! t {:name :boot :slot :b})
    (is (= {:id id :name :boot :slot :b} (:opts @t)))
    (is (= {:type :started :opts {:id id :name :boot :slot :b}}
           (dissoc (first (get-in @t [:trace :events])) :time))
        "every reducer gets them on the start")

    (task/event! t {:type :join :opts {:progress-target 50}})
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
              (task/with-reducer :opts (fn [opts _] opts) {:name :mine}))]
    (is (= {:name :mine} (:opts (task/start!! t))) "nothing is reserved")))


(deftest start!!-runs-a-cold-task-and-returns-its-final-snapshot
  (let [t        (task/->task :install (fn [t] (task/progress! t 40 "almost") {:ok true}))
        snapshot (within #(task/start!! t))]
    (is (= snapshot @t))
    (is (= :done (:state snapshot)))
    (is (= {:ok true} (:value snapshot)))
    (is (= {:progress 100 :message "almost"} (:progress snapshot)) "done reads as 100")
    (is (instance? java.time.Instant (:started-at snapshot)))
    (is (not (.isBefore ^java.time.Instant (:finished-at snapshot) (:started-at snapshot))))))


(deftest a-finished-task-is-not-run-again
  (let [runs (atom 0)
        t    (task/->task :install (fn [_] (swap! runs inc)))
        end  (task/start!! t)]
    (doseq [start [task/start! task/start!!]]
      (is (= :error/task-running
             (try (start t) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
    (is (= end (within #(task/join!! t))) "joining it again gives the same end, at once")
    (is (= 1 @runs))))


(deftest join!!-waits-for-a-task-someone-else-started
  (let [runs   (atom 0)
        gate   (promise)
        t      (task/start! (task/->task :install (fn [_] (swap! runs inc) @gate :ok)))
        joined (mapv (fn [_] (future (task/join!! t))) (range 3))]
    (is (settle #(= 3 (count @(:followers* t)))))
    (is (not-any? realized? joined) "it blocks while the task runs")
    (deliver gate true)
    (is (= [:done :done :done] (mapv #(:state (deref % 3000 nil)) joined)))
    (is (= 1 @runs))
    (is (empty? @(:followers* t)))))


;; ── reading: the snapshot, the value, the error ─────────────────────────────

(deftest reading-a-running-task-does-not-wait
  (let [gate (promise)
        t    (task/start! (task/->task :install (fn [t] (task/progress! t 30 "working") @gate :ok)))]
    (is (settle #(= 30 (get-in @t [:progress :progress]))))
    (is (= :running (within #(:state @t))))
    (is (nil? (within #(:value @t))))
    (is (= :error/task-not-finished
           (within #(try (task/result! t) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
        "result! says so, it does not wait either")
    (deliver gate true)
    (is (settle #(task/finished? t)))))


(deftest a-task-can-succeed-with-nil-or-false
  (doseq [v [nil false]]
    (let [t (task/->task :quiet (fn [_] v))]
      (is (= :done (:state (task/start!! t))))
      (is (= v (:value @t)))
      (is (= v (task/result! t))))))


(deftest a-body-that-throws-ends-the-task-as-error
  (let [boom (ex-info "disk gone" {:type :disk/gone :disk "sda"})
        t    (task/->task :install (fn [_] (throw boom)))]

    (is (= :error (:state (task/start!! t))) "start!! returns; the failure is on the task")
    (is (= {:message "disk gone" :type :disk/gone :data {:type :disk/gone :disk "sda"}}
           (:error @t))
        "the snapshot holds data, not the Throwable")
    (is (nil? (:value @t)))
    (is (some? (:finished-at @t)))
    (is (identical? boom (try (task/result! t) (catch Throwable e e)))
        "result! throws the body's own exception")))


(deftest an-error-without-data-or-message-still-reads
  (is (= {:message "plain"}
         (:error (task/start!! (task/->task :t (fn [_] (throw (Exception. "plain"))))))))
  (is (= {:message "task failed"}
         (:error (task/start!! (task/->task :t (fn [_] (throw (Exception.)))))))))


(deftest a-finished-task-takes-nothing-more
  (let [t     (task/->task :install (fn [t] (task/progress! t 40 "almost") :ok))
        final (task/start!! t)]
    (is (nil? (task/progress! t 99 "late")))
    (is (nil? (task/event! t {:type :anything})))
    (is (nil? (task/done! t :again)))
    (is (nil? (task/error! t (Exception. "late"))))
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
  (let [t (-> (task/->task :install (fn [t] (task/progress! t 10) (task/event! t {:type :note}) :ok))
              (task/with-reducer :types (fn [types event] (conj types (:type event))) []))]
    (is (= [] (:types @t)) "the initial value is there while cold")
    (task/start!! t)
    (is (= [:started :progress :note :done] (:types @t)))))


(deftest with-reducer-replaces-a-built-in-one
  (let [t (-> (task/->task :install (fn [t] (task/progress! t 10 "loud") :ok))
              (task/with-reducer :progress
                (fn [shouted event]
                  (if (= :progress (:type event)) (.toUpperCase ^String (:message event)) shouted))
                ""))]
    (task/start!! t)
    (is (= "LOUD" (:progress @t)))
    (is (= :done (:state @t)) "the others are untouched")))


(deftest a-reducer-on-:state-can-add-states-of-its-own
  (let [move   (promise)
        end    (promise)
        states (fn [state {:keys [type to]}]
                 (case type
                   :started :warming
                   :move    to
                   :done    :done
                   :error   :error
                   state))
        t      (-> (task/->task :machine (fn [t]
                                           @move
                                           (task/event! t {:type :move :to :cooling})
                                           @end
                                           :ok))
                   (task/with-reducer :state states :new)
                   (task/start!))]
    (is (= :warming (task/task->state t)) "its own word for started")
    (is (some? (task/progress! t 20 "still taking events")) "a state that is not an end takes events")
    (is (= :error/task-running
           (try (task/start! t) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))

    (deliver move true)
    (is (settle #(= :cooling (task/task->state t))))
    (is (false? (task/finished? t)))

    (deliver end true)
    (is (= :done (:state (within #(task/join!! t)))))
    (is (nil? (task/progress! t 99 "late")) "and :done is an end as ever")
    (is (= :ok (task/result! t)))))


(deftest with-reducer-gives-a-task-of-its-own-and-leaves-the-first-alone
  (let [base  (task/->task :install (fn [_] :ok))
        extra (task/with-reducer base :seen (counting :done) 0)]
    (is (not (identical? base extra)))
    (is (not= (get-in @base [:opts :id]) (get-in @extra [:opts :id])))
    (is (not (contains? @base :seen)))
    (is (= 0 (:seen @extra)))

    (task/start!! extra)
    (is (= 1 (:seen @extra)))
    (is (= :new (task/task->state base)) "starting one does not start the other")

    (is (= :done (:state (task/start!! base))))
    (is (not (contains? @base :seen)))))


(deftest a-cold-task-holds-nothing-live
  (let [t (-> (task/->task :install (fn [_] :ok))
              (task/with-reducer :seen (counting :done) 0))]
    (is (nil? @(:state* t)))
    (is (= {:seen 0} (update-vals (:reducers t) second)) "the reducers added to it, as data")
    (is (nil? (task/event! t {:type :note})) "and it takes no event")
    (is (nil? @(:state* t)))))


(deftest with-reducer-is-for-cold-tasks
  (let [t (task/->task :install (fn [_] nil))]
    (task/start!! t)
    (is (= :error/task-running
           (try (task/with-reducer t :late (fn [v _] v))
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
    (is (not (contains? @t :late)))))


(deftest all-slots-of-one-event-are-published-together
  (let [gate    (promise)
        t       (-> (task/->task :busy (fn [_] @gate :ok))
                    (task/with-reducer :ticks (counting :tick) 0)
                    (task/with-reducer :sum (fn [n e] (if (= :tick (:type e)) (+ n (:n e)) n)) 0)
                    (task/start!))
        reader  (future
                  (loop [last-ticks 0 whole? true ordered? true]
                    (let [{:keys [ticks sum state]} @t
                          whole?   (and whole? (= sum (* 2 ticks)))
                          ordered? (and ordered? (<= last-ticks ticks))]
                      (if (= :running state)
                        (recur ticks whole? ordered?)
                        {:whole? whole? :ordered? ordered?}))))
        writers (mapv (fn [_] (future (dotimes [_ 500] (task/event! t {:type :tick :n 2}))))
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
                            (is (some? (task/event! t {:type :nobody-listens})))
                            (swap! seen conj @t)))]
    (task/start!! t)
    (is (identical? (first @seen) (second @seen)) "the very same snapshot, not an equal one")))


(deftest a-reducer-that-throws-is-an-ordinary-exception
  (testing "on an event of the body: nothing is published, the body sees it, the task fails"
    (let [caught (atom nil)
          t      (-> (task/->task :install
                                  (fn [t]
                                    (task/progress! t 10 "fine")
                                    (let [before @t]
                                      (try
                                        (task/event! t {:type :bad})
                                        (catch clojure.lang.ExceptionInfo e
                                          (reset! caught [(ex-data e) (identical? before @t) (progress-of t)])
                                          (throw e))))))
                     (task/with-reducer :fragile
                       (fn [n event] (if (= :bad (:type event)) (throw (Exception. "no")) (inc n)))
                       0))]
      (task/start!! t)
      (is (= [{:type :error/reducer-failed :slot :fragile :event :bad}
              true
              {:progress 10 :message "fine"}]
             @caught))
      (is (= :error (:state @t)))
      (is (= :error/reducer-failed (get-in @t [:error :type])) "told apart from a body's own failure")
      (is (= "no" (ex-message (ex-cause (try (task/result! t) (catch Throwable e e))))))))

  (testing "on :started: the run throws and the task stays cold"
    (let [ran (atom false)
          t   (-> (task/->task :install (fn [_] (reset! ran true)))
                  (task/with-reducer :fragile (fn [_ _] (throw (Exception. "no")))))]
      (is (= :error/reducer-failed
             (try (task/start! t) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
      (is (= :error/reducer-failed
             (within #(try (task/start!! t) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
          "start!! does not wait for a task that cannot start")
      (is (= :new (task/task->state t)))
      (is (false? @ran))))

  (testing "on :done: the task ends as :error"
    (let [t (-> (task/->task :install (fn [_] :ok))
                (task/with-reducer :fragile
                  (fn [n event] (if (= :done (:type event)) (throw (Exception. "no")) n))
                  :kept))]
      (is (= :error (:state (task/start!! t))))
      (is (= {:type :error/reducer-failed :slot :fragile :event :done} (get-in @t [:error :data])))
      (is (nil? (:value @t)))))

  (testing "on :error: the task still ends, and the reducer keeps what it had"
    (let [boom (Exception. "the body's own")
          t    (-> (task/->task :install (fn [_] (throw boom)))
                   (task/with-reducer :fragile
                     (fn [n event] (if (= :error (:type event)) (throw (Exception. "no")) n))
                     :kept))]
      (is (= :error (within #(:state (task/start!! t)))))
      (is (= :kept (:fragile @t)))
      (is (= {:message "the body's own"} (:error @t)))
      (is (identical? boom (try (task/result! t) (catch Throwable e e))))
      (is (= [[{:type :error/reducer-failed :slot :fragile :event :error} "no"]]
             (mapv (juxt ex-data (comp ex-message ex-cause)) (.getSuppressed boom)))
          "the reducer's own failure rides on the body's exception"))))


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
      (is (= :done (:state (last seen))))
      (is (= @t (last seen)))
      (is (apply distinct? seen) "no snapshot twice"))))


(deftest snapshots-are-a-reducible-and-not-a-seq
  (let [t (task/->task :install (fn [_] :ok))]
    (task/start!! t)
    (is (thrown? Exception (doall (seq (task/snapshots t)))))
    (is (= [:done] (into [] (map :state) (task/snapshots t))))))


(deftest a-late-reader-gets-the-final-snapshot-only
  (let [t (task/->task :install (fn [t] (dotimes [i 50] (task/progress! t i)) :ok))]
    (task/start!! t)
    (is (= [@t] (within #(into [] (task/snapshots t)))))))


(deftest snapshots-that-nobody-reduces-cost-the-task-nothing
  (let [t      (task/->task :install (fn [t] (dotimes [i 2000] (task/progress! t (mod i 100) (str i))) :ok))
        unread (task/snapshots t)]
    (is (empty? @(:followers* t)) "nobody reads until somebody reduces")
    (is (= :done (within #(:state (task/start!! t)))) "2000 updates, none taken")
    (is (= [@t] (within #(into [] unread))) "made before the task ran, reduced after it ended")
    (is (= [@t] (within #(into [] unread))) "and it can be reduced again")))


(deftest a-transducer-over-snapshots-takes-one-at-a-time
  (let [gate (promise)
        t    (task/start! (task/->task :install (fn [t] (task/progress! t 30 "working") @gate :ok)))
        _    (settle #(= 30 (get-in @t [:progress :progress])))
        seen (atom [])
        done (future (run! #(swap! seen conj %)
                           (eduction (map :state) (dedupe) (task/snapshots t))))]
    (is (settle #(= [:running] @seen)) "no reading ahead: the first one arrives while the task runs")
    (deliver gate true)
    (is (nil? (deref done 3000 :timeout)))
    (is (= [:running :done] @seen))))


(deftest a-reader-that-stops-early-is-let-go-at-once
  (let [gate (promise)
        t    (task/start! (task/->task :install (fn [_] @gate :ok)))]
    (is (= :running (:state (first-of (task/snapshots t)))))
    (is (empty? @(:followers* t)) "it stopped after one snapshot")
    (is (thrown? Exception (reduce (fn [_ _] (throw (ex-info "reader broke" {}))) nil (task/snapshots t))))
    (is (empty? @(:followers* t)) "it threw")
    (is (= :running (:state @t)) "and the task goes on")
    (deliver gate true)))


(deftest readers-are-let-go-when-the-task-ends
  (let [gate   (promise)
        t      (task/start! (task/->task :install (fn [_] @gate :ok)))
        reader #(future (count (into [] (task/snapshots t))))
        one    (reader)
        other  (reader)]
    (is (settle #(= 2 (count @(:followers* t)))))
    (deliver gate true)
    (is (pos? (deref one 3000 0)))
    (is (pos? (deref other 3000 0)) "two readers: nobody takes the other's ending")
    (is (empty? @(:followers* t)))
    (is (= [@t] (within #(into [] (task/snapshots t)))))
    (is (empty? @(:followers* t)) "a reader of an ended task leaves nothing behind")))


(deftest a-task-that-has-not-started-has-no-snapshots-to-read
  (let [t (task/->task :install (fn [_] :ok))]
    (is (= :error/task-not-started
           (try (run! identity (task/snapshots t)) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
        "no waiting for a start that may never come")
    (is (empty? @(:followers* t)))
    (is (= :new (task/task->state t)))))


;; ── the recorder ────────────────────────────────────────────────────────────

(deftest a-recorder-keeps-the-exact-trace
  (let [t (-> (task/->task :install (fn [t] (task/progress! t 10 "a") (task/progress! t 20 "b") :ok))
              (task/with-reducer :trace (task/recorder 100)))]
    (task/start!! t)
    (let [{:keys [events dropped]} (:trace @t)]
      (is (= [{:type :started :opts (:opts @t)}
              {:type :progress :progress 10 :message "a"}
              {:type :progress :progress 20 :message "b"}
              {:type :done :value :ok}]
             (mapv #(dissoc % :time) events)))
      (is (= 0 dropped))
      (is (every? #(instance? java.time.Instant (:time %)) events))
      (is (= (:time (first events)) (:started-at @t)) "one timestamp per event, shared by its readers")
      (is (= (:time (last events)) (:finished-at @t))))))


(deftest a-recorder-holds-its-limit-and-says-what-it-let-go
  (let [t (-> (task/->task :install (fn [t] (dotimes [i 500] (task/progress! t (mod i 100) (str i))) :ok))
              (task/with-reducer :trace (task/recorder 20)))]
    (task/start!! t)
    (let [{:keys [events dropped]} (:trace @t)]
      (is (= 20 (count events)))
      (is (= 482 dropped) "started + 500 + done, less the 20 kept")
      (is (= :done (:type (last events))))
      (is (= "499" (:message (last (butlast events))))))))


;; ── the timeline ────────────────────────────────────────────────────────────

(defn- types [timeline]
  (mapv :type timeline))


(deftest a-timeline-keeps-every-event-in-order
  (let [t (-> (task/->task :install (fn [t] (task/progress! t 10 "a") (task/event! t {:type :note}) :ok))
              (task/with-reducer :timeline task/timeline))]
    (is (nil? (:timeline @t)) "nothing while cold")
    (task/start!! t)
    (is (= [{:type :started :opts (:opts @t)}
            {:type :progress :progress 10 :message "a"}
            {:type :note}
            {:type :done :value :ok}]
           (mapv #(dissoc % :time) (:timeline @t))))))


(deftest a-joined-child-holds-one-entry-of-a-timeline-its-latest-snapshot
  (let [gate   (promise)
        child  (task/->task :write (fn [t] (task/progress! t 30 "half") @gate (task/progress! t 60 "more") :ok))
        parent (-> (task/->task :install (fn [t] (task/join!! t (task/start! child) {:progress-target 50}) :ok))
                   (task/with-reducer :timeline task/timeline)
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
                   (task/with-reducer :timeline task/timeline))
        child  (-> (task/->task :write (fn [t]
                                         (task/progress! t 30 "a")
                                         (task/join!! t (task/start! leaf))
                                         (task/progress! t 60 "b")
                                         :ok))
                   (task/with-reducer :timeline task/timeline))
        parent (-> (task/->task :install (fn [t]
                                           (task/progress! t 5 "before")
                                           (task/join!! t (task/start! child))
                                           (task/progress! t 90 "after")
                                           :ok))
                   (task/with-reducer :timeline task/timeline))
        mine   (:timeline (task/start!! parent))
        theirs (get-in (nth mine 3) [:child :timeline])]
    (is (= [:started :progress :join :child :progress :done] (types mine)))
    (is (= [:started :progress :join :child :progress :done] (types theirs)) "nothing of it is lost")
    (is (= [:started :progress :done] (types (get-in (nth theirs 3) [:child :timeline])))
        "and so on down")))


(deftest a-timeline-keeps-an-entry-for-each-child
  (let [child (fn [id %] {:type :child :child {:opts {:id id} :progress {:progress %}}})
        seen  (fn [events] (mapv (juxt #(get-in % [:child :opts :id]) #(get-in % [:child :progress :progress]))
                                 (reduce task/timeline nil events)))]
    (is (= [[1 60] [2 10]] (seen [(child 1 30) (child 1 60) (child 2 10)])) "one after the other")
    (is (= [[1 30] [2 10] [1 60]] (seen [(child 1 30) (child 2 10) (child 1 60)]))
        "two at once repeat, neither is overwritten")))


;; ── what a task holds ───────────────────────────────────────────────────────

(defn retained-after
  "The whole state of a task after N rounds: a progress update and one event from one of
   100 peers each round. A structural check — it measures no memory."
  [n]
  (let [t (-> (task/->task :long
                           (fn [t]
                             (dotimes [i n]
                               (task/progress! t (mod i 101) "working")
                               (task/event! t {:type :seen :peer (mod i 100)}))))
              (task/with-reducer :peers
                (fn [peers event] (if (= :seen (:type event)) (assoc peers (:peer event) true) peers))
                {}))]
    (task/start!! t)
    @(:state* t)))


(defn bounded?
  "True when STATE holds only the snapshot: no slot larger than the 100 peers."
  [{:keys [snapshot] :as state}]
  (and (= #{:reducers :snapshot :cause} (set (keys state)))
       (every? #(or (not (coll? %)) (<= (count %) 100)) (vals snapshot))))


(deftest a-task-holds-its-snapshot-and-no-history
  (let [few  (retained-after 10)
        many (retained-after 50000)]
    (is (bounded? few))
    (is (bounded? many))
    (is (= (set (keys (:snapshot few))) (set (keys (:snapshot many)))))
    (is (= 10 (count (get-in few [:snapshot :peers]))))
    (is (= 100 (count (get-in many [:snapshot :peers]))) "100,000 events later: the same 100 entries")))


;; ── join ────────────────────────────────────────────────────────────────────

(deftest join!!-maps-a-child's-progress-onto-its-parent's
  (let [gate   (promise)
        child  (task/->task :child (fn [c] (task/progress! c 25 "a quarter") @gate :child-value))
        parent (task/->task :parent
                            (fn [p]
                              (task/progress! p 10 "before")
                              (task/join!! p (task/start! child) {:progress-target 50})
                              (progress-of p)))]
    (task/start! parent)

    (is (settle #(= 20 (get-in @parent [:progress :progress]))) "10 + a quarter of the 40 to go")
    (is (= "a quarter" (get-in @parent [:progress :message])))
    (is (= :running (:state @parent)))

    (deliver gate true)
    (is (settle #(task/finished? parent)))
    (is (= {:progress 50 :message "done"} (task/result! parent)) "the child's :done earns the target")
    (is (= :child-value (:value @child)))
    (is (empty? @(:followers* child)))))


(deftest join!!-leaves-the-message-alone-until-the-child-speaks
  (let [gate   (promise)
        child  (task/->task :child (fn [_] @gate nil))
        parent (task/->task :parent
                            (fn [p]
                              (task/progress! p 10 "disks ok")
                              (task/join!! p (task/start! child) {:progress-target 50})))]
    (task/start! parent)
    (is (settle #(= :running (:state @child))))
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
        parent (-> (task/->task :parent (fn [p] (task/join!! p child {:progress-target 80}) nil))
                   (task/with-reducer :joins (counting :join) 0)
                   (task/with-reducer :updates (counting :child) 0)
                   (task/start!))]

    (is (settle #(= 40 (get-in @parent [:progress :progress]))) "half of the 80 to go")
    (is (= 1 (:updates @parent)) "one event for where it stands, none for its history")

    (deliver gate true)
    (is (settle #(task/finished? parent)))
    (is (= 2 (:updates @parent)))
    (is (= 1 (:joins @parent)) "the join itself is told once")
    (is (= :done (:state @parent)))))


(deftest join!!-takes-a-finished-child-at-once
  (let [child  (doto (task/->task :child (fn [c] (task/progress! c 40 "was here") 7))
                 (task/start!!))
        parent (-> (task/->task :parent
                                (fn [p]
                                  (task/join!! p child {:progress-target 30})
                                  (progress-of p)))
                   (task/with-reducer :trace (task/recorder 10)))]
    (is (= :done (within #(:state (task/start!! parent)))))
    (is (= {:progress 30 :message "done"} (task/result! parent)))
    (let [events (get-in @parent [:trace :events])]
      (is (= [:started :join :child :done] (mapv :type events)))
      (is (= {:type :join :opts {:progress-target 30}} (dissoc (events 1) :time))
          "what the caller said of the join, and nothing of the child itself")
      (is (= {:type :child :child @child} (dissoc (events 2) :time))))))


(deftest the-progress-slot-shows-nothing-of-the-join-it-is-in
  (let [gate   (promise)
        child  (task/->task :child (fn [c] (task/progress! c 50 "half") @gate :ok))
        parent (-> (task/->task :parent
                                (fn [p]
                                  (task/progress! p 10 "before")
                                  (task/join!! p (task/start! child) {:progress-target 50})))
                   (task/with-reducer :joins (counting :join) 0)
                   (task/start!))]
    (is (settle #(= 1 (:joins @parent))))
    (is (settle #(= {:progress 30 :message "half"} (:progress @parent)))
        "mapped onto the 40 to go, and the slot holds those two keys alone")
    (deliver gate true)
    (is (settle #(task/finished? parent)))))


(deftest a-join-that-moves-nothing-publishes-nothing
  (let [gate     (promise)
        child    (task/->task :child (fn [_] @gate :ok))
        before   (promise)
        parent   (task/start! (task/->task :parent
                                           (fn [p]
                                             (deliver before @p)
                                             (task/join!! p (task/start! child) {:progress-target 50}))))]
    (is (settle #(= :running (:state @child))))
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
                   (task/with-reducer :took (took) 0)
                   (task/start!))
        go     (promise)
        senders (mapv (fn [_] (future @go (dotimes [_ 500] (task/event! t {:type :tick})))) (range 8))]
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
                                  (task/join!! p (children 0) {:progress-target 30})
                                  (task/join!! p (children 1) {:progress-target 60})
                                  (task/join!! p (children 2) {:progress-target 100})
                                  (mapv #(:value (deref %)) children))))]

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
    (is (every? #(empty? @(:followers* %)) children))))


(deftest a-finished-child-cannot-move-its-parent-again
  (let [child  (task/->task :child (fn [c] (task/progress! c 50 "half") :ok))
        gate   (promise)
        parent (task/start! (task/->task :parent
                                       (fn [p]
                                         (task/join!! p (task/start! child) {:progress-target 40})
                                         (task/progress! p 45 "on my own")
                                         @gate)))]
    (is (settle #(= {:progress 45 :message "on my own"} (progress-of parent))))
    (is (nil? (task/progress! child 99 "late")) "the child is over")
    (Thread/sleep 20)
    (is (= {:progress 45 :message "on my own"} (progress-of parent)))
    (is (empty? @(:followers* child)))
    (deliver gate true)
    (is (settle #(task/finished? parent)))))


(deftest join!!-gives-a-failed-child's-end-and-does-not-throw
  (let [boom   (ex-info "disk gone" {:type :disk/gone :disk "sda"})
        child  (task/->task :write (fn [c] (task/progress! c 50 "half written") (throw boom)))
        parent (task/->task :install
                            (fn [p]
                              (task/progress! p 10 "before")
                              (let [end (task/join!! p (task/start! child) {:progress-target 60})]
                                [(:state end) (get-in end [:error :message]) (progress-of p)])))]
    (is (= :done (:state (within #(task/start!! parent)))) "whether a failed child fails its parent is the parent's call")
    (is (= [:error "disk gone" {:progress 35 :message "half written"}] (task/result! parent))
        "the parent stands where the child left it")
    (is (identical? boom (try (task/result! child) (catch Throwable e e))))
    (is (empty? @(:followers* child)))))


(deftest an-event-that-changes-nothing-wakes-no-reader
  (let [gate  (promise)
        t     (task/start! (task/->task :install (fn [_] @gate :ok)))
        seen  (atom [])
        _     (future (run! #(swap! seen conj (:state %)) (task/snapshots t)))]
    (is (settle #(= [:running] @seen)))
    (dotimes [_ 50] (task/event! t {:type :nobody-listens}))
    (Thread/sleep 30)
    (is (= [:running] @seen))
    (deliver gate true)
    (is (settle #(= [:running :done] @seen)))))


(deftest join!!-needs-a-running-parent
  (let [gate  (promise)
        child (task/start! (task/->task :child (fn [_] @gate :ok)))]
    (testing "a cold parent"
      (let [parent (task/->task :parent (fn [_] nil))]
        (is (= :error/task-not-running
               (try (task/join!! parent child) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))

    (testing "a finished parent"
      (let [parent (doto (task/->task :parent (fn [_] nil)) (task/start!!))]
        (is (= :error/task-not-running
               (try (task/join!! parent child) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))

    (is (empty? @(:followers* child)) "and nobody was left reading the child")
    (deliver gate true)))


(deftest join!!-takes-a-started-child-only
  (let [child  (task/->task :child (fn [_] :ok))
        gate   (promise)
        parent (-> (task/->task :parent (fn [_] @gate nil))
                   (task/with-reducer :joins (counting :join) 0)
                   (task/start!))
        type-of #(try (%) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]
    (is (= :error/task-not-started (within #(type-of (fn [] (task/join!! child))))) "no waiting for a start")
    (is (= :error/task-not-started (type-of #(task/join!! parent child {:progress-target 50}))))
    (is (= 0 (:joins @parent)) "the parent heard of no join")
    (is (= :new (task/task->state child)) "and the child is not started for it")
    (deliver gate true)))


(deftest many-parents-can-join-one-running-child
  (let [runs    (atom 0)
        gate    (promise)
        child   (task/start! (task/->task :child (fn [_] (swap! runs inc) @gate :ok)))
        parents (mapv (fn [i]
                        (task/start! (task/->task (keyword (str "parent-" i))
                                                (fn [p] (task/join!! p child {:progress-target 100})
                                                  (:value @child)))))
                      (range 4))]
    (is (settle #(= 4 (count @(:followers* child)))))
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
                                                  {:progress-target 3})
                                     (deliver checked true)
                                     @hold-unpack)))
                               {:progress-target 90})
                             @hold-install
                             :installed))
                         (task/with-reducer :highest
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
    (is (= :running (:state @install)))

    (deliver hold-install true)
    (is (settle #(task/finished? install)))
    (is (= 100 (get-in @install [:progress :progress])))
    (is (= :installed (task/result! install)))))
