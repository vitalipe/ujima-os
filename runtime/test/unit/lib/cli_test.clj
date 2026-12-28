(ns lib.cli-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [lib.cli :as cli]
            [lib.task.flow :refer [flow <step!]]))


(defn- settle [pred]
  (let [deadline (+ (System/currentTimeMillis) 3000)]
    (while (and (not (pred)) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 5))
    (pred)))


(defn- lines
  "The whole lines printed so far: the last one may still be on its way."
  [out]
  (let [text (str out)
        end  (str/last-index-of text "\n")]
    (->> (str/split-lines (if end (subs text 0 end) ""))
         (remove str/blank?)
         (mapv edn/read-string))))


(defn- running
  "F on its own thread, printing into a writer this test can read while it runs."
  [f]
  (let [out (java.io.StringWriter.)]
    {:out    out
     :result (future
               (binding [*out* out]
                 (try (f) (catch Throwable e e))))}))


(deftest the-stream-shows-scaled-progress-while-a-child-still-runs
  (let [gate    (promise)
        install (flow :install
                  (progress! 10 "disks ok")
                  (<step! 50 :unpack
                    (progress! 25 "writing boot")
                    @gate)
                  {:slot :b})
        {:keys [out result]} (running #(cli/run-and-stream! install))
        scaled  {:type :progress :path [:install] :progress 20 :message "writing boot"}]

    (is (settle #(some #{scaled} (lines out)))
        "10 + a quarter of the 40 to go, on the wire before the step is over")
    (is (not-any? #(contains? #{:done :error} (:type %)) (lines out)))

    (deliver gate true)
    (is (= {:slot :b} (deref result 3000 :timeout)) "returns the value")

    (let [lines (lines out)]
      (is (= {:type :done :path [:install] :value {:slot :b}} (last lines)))
      (is (= 1 (count (filter #(contains? #{:done :error} (:type %)) lines))) "one ending")
      (is (every? #(= [:install] (:path %)) lines) "the root alone: no line of the child's own")
      (is (= lines (dedupe lines))))))


(deftest the-stream-ends-a-failed-task-on-one-error-line-and-rethrows
  (let [boom    (ex-info "the medium is faulty" {:type :error/medium :image (java.io.File. "/dev/sda2")})
        install (flow :install
                  (progress! 10 "disks ok")
                  (throw boom))
        {:keys [out result]} (running #(cli/run-and-stream! install))]
    (is (= ["the medium is faulty" :error/medium]
           ((juxt ex-message (comp :type ex-data)) (deref result 3000 :timeout)))
        "the task's error, thrown with what the body threw")
    (is (= {:type :error :path [:install] :message "the medium is faulty"}
           (last (lines out)))
        "the message alone: the failure holds a File, which would not read back")
    (is (= 1 (count (filter #(= :error (:type %)) (lines out)))))))


(deftest the-display-is-one-updating-line
  (let [gate    (promise)
        install (flow :install
                  (<step! 50 :unpack
                    (progress! 50 "writing boot")
                    @gate)
                  :installed)
        {:keys [out result]} (running #(cli/run-and-display! install))]

    (is (settle #(str/includes? (str out) "25%  writing boot"))
        "half of the 50 this step is worth, shown while it runs")
    (is (not (str/includes? (str out) "\n")) "still the same line")

    (deliver gate true)
    (is (= :installed (deref result 3000 :timeout)))
    (is (str/includes? (str out) "100%"))
    (is (str/starts-with? (str out) "\r:install"))
    (is (= 1 (count (re-seq #"\n" (str out)))) "one newline, when it is over")))


(deftest the-display-rethrows-a-failure
  (let [boom (ex-info "disk gone" {})
        {:keys [result]} (running #(cli/run-and-display! (flow :install (throw boom))))]
    (is (= "disk gone" (ex-message (deref result 3000 :timeout))))))
