(ns console.jobs-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [console.jobs :as jobs]
            [lib.observe :as observe]
            [lib.task :as task]
            [lib.task.flow :refer [flow]]))


(use-fixtures :each (fn [test]
                      (reset! @#'jobs/jobs* {})
                      (test)))


(defn- settle [pred]
  (let [deadline (+ (System/currentTimeMillis) 3000)]
    (while (and (not (pred)) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 5))
    (pred)))


(defn- finished? [id] (:finished (jobs/job id)))


(defn- counting-results
  "Runs F while every :peer-result a task takes is noted in PUBLISHED, by peer."
  [published f]
  (let [event! observe/event!]
    (with-redefs [observe/event! (fn [t event]
                                (let [taken (event! t event)]
                                  ;; the task hands it on to the observable inside it
                                  (when (and taken (task/task? t) (= :peer-result (:type event)))
                                    (swap! published conj (:peer event)))
                                  taken))]
      (f))))


(deftest every-peer-gets-one-result-as-its-reply-comes
  (let [published (atom [])
        gate      (promise)
        send!     (fn [peer _ _] (when (= "b" peer) @gate) :ok)]
    (counting-results
      published
      (fn []
        (let [id (jobs/act! send! :circle :lock ["a" "b"] {})]
          (is (settle #(= :ok (get-in (jobs/job id) [:peers "a"]))))
          (is (= {:job id :verb :lock :app :circle :finished false :peers {"a" :ok "b" :pending}}
                 (jobs/job id))
              "a partial result, while b is still out")

          (deliver gate true)
          (is (settle #(finished? id)))
          (is (= {"a" :ok "b" :ok} (:peers (jobs/job id))))
          (is (= ["a" "b"] @published) "one result each"))))))


(deftest a-silent-peer-is-noreply-at-the-deadline-and-its-late-reply-is-not-heard
  (let [published (atom [])
        gate      (promise)
        sent      (promise)
        send!     (fn [peer _ _]
                    (if (= "slow" peer)
                      (do @gate (deliver sent true) :ok)
                      :ok))]
    (with-redefs [jobs/reply-timeout-ms 60]
      (counting-results
        published
        (fn []
          (let [id (jobs/act! send! :circle :lock ["quick" "slow"] {})]
            (is (settle #(finished? id)))
            (is (= {"quick" :ok "slow" :noreply} (:peers (jobs/job id))))

            (deliver gate true)
            (is (deref sent 3000 false) "the reply did come, after the deadline")
            (Thread/sleep 30)
            (is (= {"quick" :ok "slow" :noreply} (:peers (jobs/job id))))
            (is (= ["quick" "slow"] @published) "and nothing was published for it")))))))


(deftest a-reply-just-ahead-of-the-deadline-is-the-result
  (let [published (atom [])
        send!     (fn [_ _ _] (Thread/sleep 20) :ok)]
    (with-redefs [jobs/reply-timeout-ms 2000]
      (counting-results
        published
        (fn []
          (let [id (jobs/act! send! :circle :lock ["a"] {})]
            (is (settle #(finished? id)))
            (is (= {"a" :ok} (:peers (jobs/job id))))
            (is (= ["a"] @published))))))))


(deftest the-deadline-is-one-for-all-peers-not-one-each
  (let [gate  (promise)
        send! (fn [_ _ _] @gate :ok)
        start (System/currentTimeMillis)]
    (with-redefs [jobs/reply-timeout-ms 150]
      (let [id (jobs/act! send! :circle :lock ["a" "b" "c" "d" "e" "f"] {})]
        (is (settle #(finished? id)))
        (is (< (- (System/currentTimeMillis) start) 600) "six silent peers, one wait")
        (is (= #{:noreply} (set (vals (:peers (jobs/job id))))))))
    (deliver gate true)))


(deftest a-peer-named-twice-is-asked-once
  (let [published (atom [])
        asked     (atom [])
        send!     (fn [peer _ _] (swap! asked conj peer) :ok)]
    (counting-results
      published
      (fn []
        (let [id (jobs/act! send! :circle :lock ["a" "a" "b"] {})]
          (is (settle #(finished? id)))
          (is (= ["a" "b"] (sort @asked)))
          (is (= ["a" "b"] (sort @published)))
          (is (= {"a" :ok "b" :ok} (:peers (jobs/job id)))))))))


(deftest a-send-that-throws-fails-that-peer-and-no-other
  (let [published (atom [])
        send!     (fn [peer _ _]
                    (if (= "broken" peer)
                      (throw (ex-info "socket closed" {}))
                      (do (Thread/sleep 20) :ok)))]
    (counting-results
      published
      (fn []
        (let [id (jobs/act! send! :circle :lock ["broken" "fine"] {})]
          (is (settle #(finished? id)))
          (is (= {"broken" :fail "fine" :ok} (:peers (jobs/job id))))
          (is (= ["broken" "fine"] (sort @published))))))))


(deftest a-reply-with-data-keeps-it-by-peer
  (let [send! (fn [peer _ _]
                (if (= "a" peer)
                  {:status :ok :data {:disk "ok"}}
                  :fail))
        id    (jobs/act! send! :setup :check ["a" "b"] {})]
    (is (settle #(finished? id)))
    (is (= {"a" :ok "b" :fail} (:peers (jobs/job id))))
    (is (= {"a" {:disk "ok"}} (:data (jobs/job id))))))


(deftest a-send-that-gave-up-reads-as-a-plain-noreply
  (let [send! (fn [peer _ _]
                (if (= "gone" peer)
                  {:status :noreply :data {:reason :unknown-machine}}
                  :ok))
        id    (jobs/act! send! :circle :lock ["gone" "here"] {})]
    (is (settle #(finished? id)))
    (is (= {"gone" :noreply "here" :ok} (:peers (jobs/job id))))
    (is (not (contains? (jobs/job id) :data)))))


(deftest restart-and-poweroff-read-ok-as-accepted
  (doseq [verb [:restart :poweroff]]
    (let [id (jobs/act! (fn [peer _ _] (if (= "a" peer) :ok :fail)) :circle verb ["a" "b"] {})]
      (is (settle #(finished? id)))
      (is (= {"a" :accepted "b" :fail} (:peers (jobs/job id)))))))


(deftest a-job-with-no-targets-ends-at-once
  (let [id (jobs/act! (fn [_ _ _] :ok) :circle :lock [] {})]
    (is (settle #(finished? id)))
    (is (= {} (:peers (jobs/job id))))))


(deftest each-app-sees-its-own-actions
  (let [gate   (promise)
        circle (jobs/act! (fn [_ _ _] @gate :ok) :circle :lock ["a"] {})
        setup  (jobs/act! (fn [_ _ _] :ok) :setup :clock/set ["a"] {})]
    (is (settle #(finished? setup)))
    (is (= circle (:job (jobs/active-action :circle))))
    (is (nil? (jobs/active-action :setup)) "finished: nothing active")
    (is (= setup (:job (jobs/latest-action :setup))) "but still the latest")
    (is (= [circle setup] (mapv :job (jobs/jobs))))

    (deliver gate true)
    (is (settle #(finished? circle)))
    (is (nil? (jobs/active-action :circle)))))


(deftest a-local-job-shows-its-own-progress-and-how-it-ended
  (let [gate (promise)
        id   (jobs/run-local! :setup :install
                              (flow :install
                                (progress! 40 "writing")
                                @gate
                                {:pack "a.pack"}))]
    (is (settle #(= 40 (:progress (jobs/job id)))))
    (is (= {:job id :verb :install :app :setup :finished false :peers {}
            :progress 40 :message "writing"}
           (jobs/job id)))

    (deliver gate true)
    (is (settle #(finished? id)))
    (is (= {:progress 100 :message "writing" :result {:pack "a.pack"}}
           (select-keys (jobs/job id) [:progress :message :result :error]))))

  (let [id (jobs/run-local! :setup :install
                            (flow :install
                              (progress! 40 "writing")
                              (throw (ex-info "the medium is faulty" {}))))]
    (is (settle #(finished? id)))
    (is (= {:progress 40 :message "writing" :error "the medium is faulty"}
           (select-keys (jobs/job id) [:progress :message :result :error])))))
