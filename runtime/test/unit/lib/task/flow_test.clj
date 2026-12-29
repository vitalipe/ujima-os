(ns lib.task.flow-test
  (:require [clojure.test :refer [deftest is]]
            [lib.observe :as observe]
            [lib.task :as task]
            [lib.task.flow :refer [flow <join! <step!]]))


(defn- joins-seen
  "A reducer that keeps the :opts of every join, in the order they began."
  [joins {:keys [type opts]}]
  (if (= :join type)
    (conj joins opts)
    joins))


(defn- children-seen
  "A reducer that keeps the name of every child heard from, in the order they came."
  [names {:keys [type child]}]
  (let [name (get-in child [:opts :name])]
    (if (and (= :child type) (not= name (peek names)))
      (conj names name)
      names)))


(defn- settle [pred]
  (let [deadline (+ (System/currentTimeMillis) 3000)]
    (while (and (not (pred)) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 5))
    (pred)))


(defn- error-in
  "The error a snapshot ended on: its state without the state's name."
  [snapshot]
  (dissoc (:state snapshot) :state))


(defn- name-of [t]
  (get-in @t [:opts :name]))


(defn- ran
  "T, run to its end."
  [t]
  (task/start!! t)
  t)


(deftest flow-creates-a-cold-task-with-task*-bound-on-run
  (let [seen (atom nil)
        t    (flow :install
               (reset! seen (name-of task*))
               :ok)]
    (is (task/task? t))
    (is (= :install (name-of t)))
    (is (= :new (task/task->state t)))
    (is (nil? @seen) "made, not run")

    (task/start!! t)
    (is (= :install @seen))
    (is (= :ok (task/result! t)))))


(deftest start!!-runs-a-flow-to-its-end-and-gives-the-final-snapshot
  (let [t (flow :install {:ok true})]
    (is (= {:state :done :value {:ok true}} (:state (task/start!! t))))
    (is (= {:ok true} (task/result! t)))))


(deftest a-flow-records-a-failing-body-as-its-error
  (let [t (ran (flow :install (throw (ex-info "boom" {:x 1}))))]
    (is (= :error (task/task->state t)))
    (is (= {:error :task/failed :message "boom" :x 1 :exception {:class "clojure.lang.ExceptionInfo"}}
           (error-in @t)))
    (is (= "boom" (try (task/result! t) (catch clojure.lang.ExceptionInfo e (ex-message e)))))))


(deftest progress!-in-a-flow-is-the-task's-progress
  (let [seen (atom [])
        t    (ran (flow :install
                    (progress! 10)
                    (swap! seen conj (:progress @task*))
                    (progress! 40 "partitioned")
                    (swap! seen conj (:progress @task*))))]
    (is (= [{:progress 10 :message nil}
            {:progress 40 :message "partitioned"}]
           @seen))
    (is (= :done (task/task->state t)))))


(deftest error!-with-a-label-and-a-message-fails-the-flow-with-that-error
  (let [after (atom false)
        t     (ran (flow :install
                     (error! :disk/bad "bad disk")
                     (reset! after true)))]
    (is (false? @after))
    (is (= {:error :disk/bad :message "bad disk" :exception {:class "clojure.lang.ExceptionInfo"}}
           (error-in @t)))))


(deftest error!-with-a-throwable-fails-the-flow-with-what-it-holds
  (let [t (ran (flow :install (error! (ex-info "boom" {:error :disk/bad :x 1}))))]
    (is (= {:error :disk/bad :message "boom" :x 1 :exception {:class "clojure.lang.ExceptionInfo"}}
           (error-in @t)))))


(deftest <join!-evaluates-the-child-once-starts-it-joins-it-and-returns-it
  (let [evaluated (atom 0)
        child     (flow :external (progress! 50 "half") 7)
        t         (ran (flow :install
                         (let [joined (<join! 90 (do (swap! evaluated inc) child))]
                           [(identical? child joined)
                            (task/result! joined)
                            (:progress @task*)])))]
    (is (= 1 @evaluated))
    (is (= [true 7 {:progress 90 :message "done"}] (task/result! t)))))


(deftest <step!-creates-a-child-flow-joins-it-and-returns-it
  (let [t (ran (flow :install
                 (progress! 10 "disks ok")
                 (let [step (<step! 40 :partition
                              (progress! 50 "table written")
                              :partitioned)]
                   [(name-of step)
                    (task/result! step)
                    (:progress @step)
                    (:progress @task*)])))]
    (is (= [:partition
            :partitioned
            {:progress 100 :message "table written"}
            {:progress 40 :message "done"}]
           (task/result! t)))))


(deftest a-step's-title-is-what-it-says-from-its-start
  (let [gate (promise)
        t    (task/start!
               (flow :install
                 (progress! 10 "disks ok")
                 (let [step (<step! 50 :verify "fsck + grow the root fs"
                              (let [own (:progress @task*)]
                                @gate
                                own))]
                   [(:opts @step) (task/result! step)])))]
    (is (settle #(= {:progress 10 :message "fsck + grow the root fs"} (:progress @t)))
        "the parent shows it before the step has reported anything")
    (deliver gate true)
    (task/join!! t)
    (is (= [{:name :verify :title "fsck + grow the root fs"}
            {:progress 0 :message "fsck + grow the root fs"}]
           (task/result! t))
        "it is in the step's opts, and it is the step's own first message")))


(deftest a-step-whose-whole-body-is-a-string-returns-it
  (let [t (ran (flow :install
                 (let [step (<step! 100 :motto "just a value")]
                   [(task/result! step) (:progress @step)])))]
    (is (= ["just a value" {:progress 100 :message nil}] (task/result! t))
        "a title needs a body after it")))


(deftest a-step's-body-has-its-own-task*
  (let [names (atom [])
        t     (ran (flow :install
                     (swap! names conj (name-of task*))
                     (<step! 50 :partition
                       (swap! names conj (name-of task*))
                       (<step! 50 :table
                         (swap! names conj (name-of task*))))
                     (swap! names conj (name-of task*))))]
    (is (= [:install :partition :table :install] @names))
    (is (= :done (task/task->state t)))))


(deftest a-name-given-at-the-join-is-the-name-the-child-starts-under
  (let [boot (flow :unpack-to-partition :boot-hash)
        t    (ran (-> (flow :install
                        (<join! 6 :boot boot)
                        (<join! 64 (flow :unpack-to-partition :root-hash))
                        (<step! 100 :record nil))
                      (observe/with-reducer :joins joins-seen [])
                      (observe/with-reducer :children children-seen [])))]
    (is (= :boot (name-of boot)) "the child's own snapshot says so")
    (is (= [:boot :unpack-to-partition :record] (:children @t))
        "without a name at the join, the one it was made with")
    (is (= [{:progress-span [0 6]} {:progress-span [6 64]} {:progress-span [64 100]}]
           (:joins @t))
        "each join starts where the flow stands")))


(deftest <join!-starts-its-child-so-a-running-one-is-refused
  (let [gate    (promise)
        running (task/start! (flow :read @gate))
        t       (ran (flow :land (<join! 100 running)))]
    (is (= :task/running (get-in @t [:state :error])))
    (deliver gate :ok)
    (task/join!! running)))


(deftest a-running-task-is-joined-with-join!!-and-its-failure-is-not-thrown
  (let [gate    (promise)
        running (task/start! (flow :read (progress! 50 "asked") @gate (throw (ex-info "no answer" {}))))
        t       (task/start!
                  (flow :land
                    (let [{:keys [state message]} (:state (task/join!! task* running {:progress-span [0 80]}))]
                      [state message (:progress @task*)])))]
    (deliver gate :go)
    (task/join!! t)
    (is (= [:error "no answer" {:progress 40 :message "asked"}] (task/result! t)))))


(deftest a-failed-step-stops-the-flow-and-keeps-what-earlier-steps-earned
  (let [after (atom false)
        t     (ran (flow :install
                     (<join! 6 :boot (flow :unpack-to-partition :boot-hash))
                     (<join! 64 :root (flow :unpack-to-partition (error! :disk/medium "the medium is faulty")))
                     (reset! after true)))]
    (is (false? @after))
    (is (= {:error :disk/medium :message "the medium is faulty" :exception {:class "clojure.lang.ExceptionInfo"}}
           (error-in @t)))
    (is (= 6 (get-in @t [:progress :progress])) "what the first step earned stays")))


(deftest a-failed-child's-error-is-the-flow's-error
  (let [boom  (ex-info "disk gone" {:error :disk/gone :disk "sda"} (java.io.IOException. "I/O error"))
        child (flow :write (progress! 50 "half written") (throw boom))
        t     (ran (flow :install
                     (progress! 10 "before")
                     (<join! 60 :boot child)))]
    (is (= :error (task/task->state t)))
    (is (= {:progress 35 :message "half written"} (:progress @t)) "where the child left it")
    (is (= :disk/gone (get-in @child [:state :error])))
    (is (= (:state @child) (:state @t)) "the same error, the child's exception and its cause included")))


(deftest a-flow-may-catch-a-failed-join-and-go-on
  (let [t (ran (flow :land
                 (try
                   (<join! 100 (flow :read (throw (ex-info "no answer" {}))))
                   (catch clojure.lang.ExceptionInfo e
                     (ex-message e)))))]
    (is (= :done (task/task->state t)))
    (is (= "no answer" (task/result! t)))))


(deftest a-failure-comes-up-through-every-flow-unwrapped
  (let [boom    (ex-info "the medium is faulty" {:image :root})
        install (ran (flow :install
                       (<join! 90 (flow :unpack
                                    (<join! 85 :root-check
                                      (flow :check (throw boom)))))))]
    (is (= {:error     :task/failed
            :message   "the medium is faulty"
            :image     :root
            :exception {:class "clojure.lang.ExceptionInfo"}}
           (error-in @install))
        "three tasks deep, and the root holds the one error, once")
    (is (= (dissoc (error-in @install) :message)
           (try (task/result! install) (catch clojure.lang.ExceptionInfo e (ex-data e)))))))


(deftest values-of-earlier-steps-are-read-from-their-handles
  (let [order (atom [])
        write (fn [image] (flow :write (swap! order conj [:write image]) (str image "-hash")))
        check (fn [image written] (flow :check (swap! order conj [:check image written])))
        t     (ran (flow :unpack
                     (let [boot (<join! 6 :boot (write "boot"))
                           root (<join! 64 :root (write "root"))]
                       (<join! 65 :boot-check (check "boot" (task/result! boot)))
                       (<join! 85 :root-check (check "root" (task/result! root))))
                     nil))]
    (is (= :done (task/task->state t)))
    (is (= [[:write "boot"] [:write "root"] [:check "boot" "boot-hash"] [:check "root" "root-hash"]]
           @order))))
