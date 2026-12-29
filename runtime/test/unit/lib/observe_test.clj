(ns lib.observe-test
  (:require [clojure.test :refer [deftest is testing]]
            [lib.observe :as observe]))


(defn- counting [type]
  (fn [n event] (if (= type (:type event)) (inc n) n)))


(defn- ticks []
  (observe/->observable {:ticks [(counting :tick) 0]
                         :last  [(fn [_ event] (:type event)) nil]}))


(deftest an-observable-starts-from-its-initial-values
  (is (= {:ticks 0 :last nil} (observe/snapshot (ticks)))))


(deftest every-reducer-takes-every-event-on-its-own-slot
  (let [o     (ticks)
        taken (observe/event! o {:type :tick :time :the-caller's})]
    (is (instance? java.time.Instant (:time taken)) "stamped as it is taken")
    (observe/event! o {:type :tock})
    (is (= {:ticks 1 :last :tock} (observe/snapshot o)))))


(deftest it-takes-every-event-and-never-ends
  (let [o (observe/->observable {:types [(fn [types event] (conj types (:type event))) []]})]
    (doseq [type [:done :error :started :done]]
      (is (some? (observe/event! o {:type type}))))
    (is (= [:done :error :started :done] (:types (observe/snapshot o))))))


(deftest an-event-that-changes-nothing-leaves-the-very-same-snapshot
  (let [o      (observe/->observable {:ticks [(counting :tick) 0]})
        before (observe/snapshot o)]
    (observe/event! o {:type :nobody-listens})
    (is (identical? before (observe/snapshot o)))))


(deftest a-reducer-that-throws-stops-the-event
  (let [o (observe/->observable
            {:ticks   [(counting :tick) 0]
             :fragile [(fn [n event] (if (:bad event) (throw (Exception. "no")) (inc n))) 0]})]
    (observe/event! o {:type :tick})
    (let [before (observe/snapshot o)
          thrown (try (observe/event! o {:type :tick :bad true})
                      (catch Exception e e))]
      (is (= [Exception "no"] [(class thrown) (ex-message thrown)]) "the sender gets the reducer's own throw")
      (is (identical? before (observe/snapshot o)) "nothing of the event is kept"))

    (testing "and the next event is taken as usual"
      (observe/event! o {:type :tick})
      (is (= {:ticks 2 :fragile 2} (observe/snapshot o))))))


(deftest with-reducer-gives-a-copy-and-leaves-the-original
  (let [base (ticks)
        _    (observe/event! base {:type :tick})
        more (observe/with-reducer base :tocks (counting :tock) 0)
        bare (observe/with-reducer base :seen (fn [_ _] true))]
    (is (= {:ticks 1 :last :tick :tocks 0} (observe/snapshot more)) "it starts from where the original stood")
    (is (nil? (:seen (observe/snapshot bare))) "no initial value is nil")
    (observe/event! more {:type :tock})
    (is (= 1 (:tocks (observe/snapshot more))))
    (is (= {:ticks 1 :last :tick} (observe/snapshot base)) "neither the slot nor the event reached the original")))


(deftest next!!-waits-for-a-snapshot-that-is-not-the-one-seen
  (let [o (ticks)]
    (is (= 0 (:ticks (observe/next!! o nil))) "at once when nothing was seen")
    (let [waiting (future (observe/next!! o (observe/snapshot o)))]
      (Thread/sleep 30)
      (is (not (realized? waiting)))
      (observe/event! o {:type :tick})
      (is (= 1 (:ticks (deref waiting 3000 :timeout))))
      (is (zero? (count (.getWatches ^clojure.lang.Atom (:state* o)))) "and it leaves no watch behind"))))


(deftest events-from-many-threads-are-taken-one-at-a-time
  (let [o       (observe/->observable {:ticks [(counting :tick) 0]})
        senders (mapv (fn [_] (future (dotimes [_ 1000] (observe/event! o {:type :tick}))))
                      (range 8))]
    (run! #(deref % 5000 :timeout) senders)
    (is (= 8000 (:ticks (observe/snapshot o))))))
