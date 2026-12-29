(ns lib.task.probe-test
  (:require [clojure.test :refer [deftest is]]
            [lib.task       :as task]
            [lib.task.flow  :refer [flow]]
            [lib.task.probe :as probe]))


(defn- settle [pred]
  (let [deadline (+ (System/currentTimeMillis) 3000)]
    (while (and (not (pred)) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 10))
    (pred)))


(deftest a-probe-is-cold-and-each-run-is-one-attempt
  (let [asked (atom [])
        p     (probe/->probe (fn [n] (flow :count (swap! asked conj n) (* n 10))))]
    (is (= :new (probe/probe->state p)))
    (is (nil? (probe/probe->task p)))
    (is (nil? @p))
    (is (= [] @asked) "made, not run")

    (is (= :done (get-in (task/join!! (probe/start! p 1)) [:state :state])) "start! gives the attempt, a task to join")
    (is (= :done (probe/probe->state p)))
    (is (= 10 @p))
    (is (task/finished? (probe/probe->task p)) "the attempt is a task")

    (task/join!! (probe/start! p 2))
    (is (= 20 @p))
    (is (= [1 2] @asked) "two asks, two attempts")))


(deftest the-last-answer-holds-while-the-next-attempt-runs-or-fails
  (let [gate (promise)
        p    (probe/->probe (fn [mode]
                              (flow :ask
                                (case mode
                                  :ok   :answer
                                  :slow (do @gate :late)
                                  :bad  (error! :probe/bad "no")))))]
    (task/join!! (probe/start! p :ok))
    (is (= :answer @p))

    (let [attempt (probe/start! p :slow)]
      (is (= :running (probe/probe->state p)))
      (is (= :answer @p) "the old answer, while the new attempt runs")
      (deliver gate :go)
      (is (settle #(task/finished? attempt)))
      (is (= :late @p)))

    (task/join!! (probe/start! p :bad))
    (is (= :error (probe/probe->state p)))
    (is (= :late @p) "a failed attempt leaves the last answer in place")

    (task/join!! (probe/start! p :ok))
    (is (= :done (probe/probe->state p)))
    (is (= :answer @p))))



(deftest an-attempt-that-was-replaced-cannot-bring-its-answer-back
  (let [gate (promise)
        p    (probe/->probe (fn [mode]
                              (flow :ask
                                (case mode
                                  :slow (do @gate :stale)
                                  :new  :fresh))))
        old  (probe/start! p :slow)]
    (task/join!! (probe/start! p :new))
    (is (= :fresh @p))

    (deliver gate :go)
    (is (settle #(task/finished? old)))
    (is (= :stale (task/result! old)) "the old attempt did finish, with its own answer")
    (is (= :fresh @p) "and the probe never shows it")
    (is (= :done (probe/probe->state p)))))


(deftest a-failed-attempt-says-when-it-ended
  (let [p      (probe/->probe (fn [] (flow :ask (error! :probe/bad "no"))))
        before (java.time.Instant/now)
        ended  (:finished-at (task/join!! (probe/start! p)))]
    (is (= :error (probe/probe->state p)))
    (is (not (.isBefore ^java.time.Instant ended before)))
    (is (= ended (:finished-at @(probe/probe->task p))))))
