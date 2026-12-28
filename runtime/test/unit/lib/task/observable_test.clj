(ns lib.task.observable-test
  (:require [clojure.test :refer [deftest is testing]]
            [lib.observe :as observe]
            [lib.task :as task]))


(defn- within
  "What F gives on its own thread, or :timeout — a test never hangs on a reader."
  [f]
  (deref (future (f)) 3000 :timeout))


(defn- counting [type]
  (fn [n event] (if (= type (:type event)) (inc n) n)))


(defn- running
  "A started task that counts its :tick events and runs until GATE is delivered."
  [gate]
  (-> (task/->task :install (fn [_] @gate :ok))
      (observe/with-reducer :ticks (counting :tick) 0)
      (task/start!)))


(deftest a-task-reads-as-an-observable
  (let [gate (promise)
        t    (running gate)]
    (is (= @t (observe/snapshot t)))
    (deliver gate true)))


(deftest an-event-is-stamped-as-it-is-taken
  (let [gate  (promise)
        t     (-> (task/->task :install (fn [_] @gate :ok))
                  (observe/with-reducer :events conj [])
                  (task/start!))
        taken (observe/event! t {:type :tick :time :the-caller's})]
    (is (instance? java.time.Instant (:time taken)))
    (is (= taken (peek (:events @t))) "what the reducers got is what the caller gets back")
    (deliver gate true)))


(deftest next!!-gives-the-snapshot-once-it-is-not-the-one-seen
  (let [gate (promise)
        t    (running gate)]
    (testing "at once when nothing was seen, or when it moved on since"
      (is (= 0 (:ticks (within #(observe/next!! t nil)))))
      (let [seen @t]
        (observe/event! t {:type :tick})
        (is (= 1 (:ticks (within #(observe/next!! t seen)))))))

    (testing "otherwise it waits for a change"
      (let [waiting (future (observe/next!! t @t))]
        (Thread/sleep 30)
        (is (not (realized? waiting)))
        (observe/event! t {:type :nobody-listens})
        (Thread/sleep 30)
        (is (not (realized? waiting)) "an event that changes nothing wakes nobody")
        (observe/event! t {:type :tick})
        (is (= 2 (:ticks (deref waiting 3000 :timeout))))))
    (deliver gate true)))


(deftest readers-skip-and-still-reach-the-last-snapshot
  (let [total   2000
        gate    (promise)
        t       (running gate)
        follow  (fn []
                  (loop [seen nil reads 0]
                    (let [now (observe/next!! t seen)]
                      (if (= total (:ticks now)) (inc reads) (recur now (inc reads))))))
        readers (doall (repeatedly 4 #(future (follow))))]
    (dotimes [_ total] (observe/event! t {:type :tick}))
    (let [reads (mapv #(deref % 3000 :timeout) readers)]
      (is (every? number? reads) "none is left waiting")
      (is (every? #(<= 1 % (inc total)) reads)))
    (is (zero? (count (.getWatches ^clojure.lang.Atom (:state* t)))) "and none leaves a watch behind")
    (deliver gate true)))


(deftest a-task's-state-is-its-own
  (let [t (task/->task :install (fn [_] :ok))]
    (is (= {:error :task/state :task :install}
           (try (observe/with-reducer t :state (fn [state _] state) :paused)
                (catch clojure.lang.ExceptionInfo e (ex-data e)))))
    (is (= :done (:state (task/start!! t))) "and the task is as it was")))


(deftest with-reducer-gives-the-task-to-use-from-then-on
  (let [base  (task/->task :install (fn [_] :ok))
        extra (observe/with-reducer base :dones (counting :done) 0)
        bare  (observe/with-reducer base :last (fn [_ event] (:type event)))]
    (is (= 0 (:dones @extra)))
    (is (nil? (:last @bare)) "no initial value is nil")
    (is (not (contains? @base :dones)) "the one it came from is not touched")
    (is (not= (get-in @base [:opts :id]) (get-in @extra [:opts :id])) "it has an id of its own")
    (is (= :install (get-in @extra [:opts :name])))
    (task/start!! extra)
    (is (= 1 (:dones @extra)))
    (is (= :new (:state @base)))))
