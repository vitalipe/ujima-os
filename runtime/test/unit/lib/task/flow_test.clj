(ns lib.task.flow-test
  (:require [clojure.test :refer [deftest is]]
            [lib.task :as task]
            [lib.task.flow :refer [flow flow! <join! <step!]]))


(defn- steps-seen
  "A reducer that keeps the :step of every join, in the order they began."
  [steps {:keys [type step]}]
  (if (and (= :join type) (not= step (peek steps)))
    (conj steps step)
    steps))


(deftest flow-creates-a-cold-task-with-task*-bound-on-run
  (let [seen (atom nil)
        t    (flow :install
               (reset! seen (:name task*))
               :ok)]
    (is (task/task? t))
    (is (= :install (:name t)))
    (is (= :new (task/task->state t)))
    (is (nil? @seen) "made, not run")

    (task/run!! t)
    (is (= :install @seen))
    (is (= :ok (task/result! t)))))


(deftest flow!-runs-at-once-and-returns-the-finished-task
  (let [ran (atom false)
        t   (flow! :install
              (reset! ran true)
              {:ok true})]
    (is (task/task? t) "the handle: nothing else holds it")
    (is (true? @ran))
    (is (= :done (:status @t)))
    (is (= {:ok true} (task/result! t)))))


(deftest flow!-records-a-failing-body-and-keeps-its-exception
  (let [boom (ex-info "boom" {:x 1})
        t    (flow! :install (throw boom))]
    (is (= :error (:status @t)))
    (is (= {:message "boom" :data {:x 1}} (:error @t)))
    (is (identical? boom (try (task/result! t) (catch Throwable e e))))))


(deftest progress!-in-a-flow-is-the-task's-progress
  (let [seen (atom [])
        t    (flow! :install
               (progress! 10)
               (swap! seen conj (:progress @task*))
               (progress! 40 "partitioned")
               (swap! seen conj (:progress @task*)))]
    (is (= [{:progress 10 :message nil}
            {:progress 40 :message "partitioned"}]
           @seen))
    (is (= :done (:status @t)))))


(deftest error!-with-type-and-message-fails-the-flow-with-structured-data
  (let [after (atom false)
        t     (flow! :install
                (error! :error/bad-disk "bad disk")
                (reset! after true))]
    (is (false? @after))
    (is (= {:message "bad disk" :type :error/bad-disk :data {:type :error/bad-disk}}
           (:error @t)))))


(deftest error!-with-a-throwable-fails-the-flow-with-that-error
  (let [boom (ex-info "boom" {:x 1})
        t    (flow! :install (error! boom))]
    (is (identical? boom (try (task/result! t) (catch Throwable e e))))))


(deftest <join!-evaluates-the-child-once-joins-it-and-returns-it
  (let [evaluated (atom 0)
        child     (flow :external (progress! 50 "half") 7)
        t         (flow! :install
                    (let [joined (<join! 90 (do (swap! evaluated inc) child))]
                      [(identical? child joined)
                       (:value @joined)
                       (:progress @task*)]))]
    (is (= 1 @evaluated))
    (is (= [true 7 {:progress 90 :message "done"}] (task/result! t)))))


(deftest <step!-creates-a-child-flow-joins-it-and-returns-it
  (let [t (flow! :install
            (progress! 10 "disks ok")
            (let [step (<step! 40 :partition
                         (progress! 50 "table written")
                         :partitioned)]
              [(:name step)
               (:value @step)
               (:progress @step)
               (:progress @task*)]))]
    (is (= [:partition
            :partitioned
            {:progress 100 :message "table written"}
            {:progress 40 :message "done"}]
           (task/result! t)))))


(deftest a-step's-body-has-its-own-task*
  (let [names (atom [])
        t     (flow! :install
                (swap! names conj (:name task*))
                (<step! 50 :partition
                  (swap! names conj (:name task*))
                  (<step! 50 :table
                    (swap! names conj (:name task*))))
                (swap! names conj (:name task*)))]
    (is (= [:install :partition :table :install] @names))
    (is (= :done (:status @t)))))


(deftest a-join's-name-and-target-reach-the-parent-as-its-step
  (let [t (doto (-> (flow :install
                      (<join! 6 :boot (flow :unpack-to-partition :boot-hash))
                      (<join! 64 (flow :unpack-to-partition :root-hash))
                      (<step! 100 :record nil))
                    (task/with-reducer :steps steps-seen []))
            (task/run!!))]
    (is (= [{:name :boot :progress-target 6}
            {:name :unpack-to-partition :progress-target 64}
            {:name :record :progress-target 100}]
           (:steps @t))
        "a name given at the join; without one, the child's own")))


(deftest a-failed-step-says-which-one-it-was
  (let [after (atom false)
        t     (flow! :install
                (<join! 6 :boot (flow :unpack-to-partition :boot-hash))
                (<join! 64 :root (flow :unpack-to-partition (error! :error/medium "the medium is faulty")))
                (reset! after true))]
    (is (false? @after))
    (is (= :error/child-error (get-in @t [:error :type])))
    (is (= {:name :root :progress-target 64} (get-in @t [:error :data :step])))
    (is (= "the medium is faulty" (get-in @t [:error :data :child-error :message])))
    (is (= 6 (get-in @t [:progress :progress])) "what the first step earned stays")))


(deftest values-of-earlier-steps-are-read-from-their-handles
  (let [order (atom [])
        write (fn [image] (flow :write (swap! order conj [:write image]) (str image "-hash")))
        check (fn [image written] (flow :check (swap! order conj [:check image written])))
        t     (flow! :unpack
                (let [boot (<join! 6 :boot (write "boot"))
                      root (<join! 64 :root (write "root"))]
                  (<join! 65 :boot-check (check "boot" (:value @boot)))
                  (<join! 85 :root-check (check "root" (:value @root))))
                nil)]
    (is (= :done (:status @t)))
    (is (= [[:write "boot"] [:write "root"] [:check "boot" "boot-hash"] [:check "root" "root-hash"]]
           @order))))
