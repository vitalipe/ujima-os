(ns lib.task.flow-test
  (:require [clojure.test :refer [deftest is]]
            [lib.task :as task]
            [lib.task.flow :refer [flow flow! <join! <step!]]))


(defn- joins-seen
  "A reducer that keeps the :opts of every join, in the order they began."
  [joins {:keys [type opts]}]
  (if (= :join type)
    (conj joins opts)
    joins))


(deftest flow-creates-a-cold-task-with-task*-bound-on-run
  (let [seen (atom nil)
        t    (flow :install
               (reset! seen (:name task*))
               :ok)]
    (is (task/task? t))
    (is (= :install (:name t)))
    (is (= :new (task/task->state t)))
    (is (nil? @seen) "made, not run")

    (task/join!! t)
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


(deftest a-join's-name-and-target-reach-the-parent-as-its-opts
  (let [t (doto (-> (flow :install
                      (<join! 6 :boot (flow :unpack-to-partition :boot-hash))
                      (<join! 64 (flow :unpack-to-partition :root-hash))
                      (<step! 100 :record nil))
                    (task/with-reducer :joins joins-seen []))
            (task/join!!))]
    (is (= [{:name :boot :progress-target 6}
            {:name :unpack-to-partition :progress-target 64}
            {:name :record :progress-target 100}]
           (:joins @t))
        "a name given at the join; without one, the child's own")))


(deftest a-failed-step-stops-the-flow-and-keeps-what-earlier-steps-earned
  (let [after (atom false)
        t     (flow! :install
                (<join! 6 :boot (flow :unpack-to-partition :boot-hash))
                (<join! 64 :root (flow :unpack-to-partition (error! :error/medium "the medium is faulty")))
                (reset! after true))]
    (is (false? @after))
    (is (= {:message "the medium is faulty" :type :error/medium :data {:type :error/medium}} (:error @t)))
    (is (= 6 (get-in @t [:progress :progress])) "what the first step earned stays")))


(deftest a-failed-child's-error-is-the-flow's-error
  (let [boom  (ex-info "disk gone" {:type :disk/gone :disk "sda"})
        child (flow :write (progress! 50 "half written") (throw boom))
        t     (flow! :install
                (progress! 10 "before")
                (<join! 60 :boot child))]
    (is (= :error (:status @t)))
    (is (= {:progress 35 :message "half written"} (:progress @t)) "where the child left it")
    (is (= (:error @child) (:error @t)) "the same error, as data")
    (is (identical? boom (try (task/result! t) (catch Throwable e e))) "and the very same exception")))


(deftest a-flow-may-catch-a-failed-join-and-go-on
  (let [t (flow! :land
            (try
              (<join! 100 (flow :read (throw (ex-info "no answer" {}))))
              (catch clojure.lang.ExceptionInfo e
                (ex-message e))))]
    (is (= :done (:status @t)))
    (is (= "no answer" (task/result! t)))))


(deftest a-failure-comes-up-through-every-flow-unwrapped
  (let [boom    (ex-info "the medium is faulty" {:image :root})
        install (flow! :install
                  (<join! 90 (flow :unpack
                               (<join! 85 :root-check
                                 (flow :check (throw boom))))))]
    (is (= {:message "the medium is faulty" :data {:image :root}} (:error @install))
        "three tasks deep, and the root holds the one error, once")
    (is (identical? boom (try (task/result! install) (catch Throwable e e))))))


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
