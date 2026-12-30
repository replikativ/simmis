(ns is.simm.desktop.usage-test
  "What rooms used of this server."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.room.capacity :as capacity]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.programs :as programs]
            [is.simm.desktop.usage :as usage]
            [taoensso.trove :as trove])
  (:import [java.time Instant]))

(def ^:private none (zipmap usage/measures (repeat 0)))

(defn- with-meter
  "Call `f` with a server whose clock, rooms and programs are the test's."
  [f]
  (c/with-organization (c/id) "Ada Admin"
    (fn [conn]
      (let [rooms (atom []) used (atom {}) nanos (atom 0) clock (atom (Instant/parse "2026-12-28T10:00:00Z"))
            start! #(do (reset! used {}) (usage/meter {:rooms (fn [] @rooms) :spent (fn [] @used)}))
            meter (atom nil)]
        (with-redefs [credit/this-month (constantly "2026-12")]
          (reset! nanos (System/nanoTime))
          (reset! meter (start!))
          (f {:conn conn :rooms rooms :used used
              :restart! #(do (reset! nanos (System/nanoTime)) (reset! meter (start!)))
              :pass! (fn [seconds]
                       (swap! clock #(.plusSeconds ^Instant % seconds))
                       (usage/measure! @meter @clock (swap! nanos + (* seconds 1000000000))))
              :write! (fn [& [all?]] (usage/write! @meter conn @clock all?))
              :rows #(count (d/q '[:find ?e :where [?e :simmis.usage/id]] @conn))
              :of #(mapv (fn [row] (dissoc row :room)) (usage/statement @conn %))}))))))

(defn- about? [n x] (<= (* 0.98 n) x (* 1.02 n)))

(deftest usage-is-counted-once
  (with-meter
    (fn [{:keys [conn rooms used pass! write! restart! rows of]}]
      (let [sam (random-uuid) kim (random-uuid) room {:account "a" :room (random-uuid) :person sam :code 0}]
        (reset! rooms [room])
        (reset! used {"a" {:cpu-us 5000 :byte-seconds 100 :sent 7}})
        (pass! 60)
        (write!)
        (is (= [(assoc none :cpu 5000 :memory 100 :sent 7)] (of sam)))
        (testing "nothing new is nothing more"
          (write! true) (pass! 60) (write! true)
          (is (= [5000 1] [(:cpu (first (of sam))) (rows)])))
        (testing "an hour has a row of its own"
          (swap! used assoc-in ["a" :cpu-us] 8000)
          (pass! 3600)
          (write!)
          (is (= [8000 2] [(:cpu (first (of sam))) (rows)])))
        (testing "a new start counts from the beginning"
          (restart!)
          (swap! used assoc-in ["a" :cpu-us] 1000)
          (pass! 60)
          (write!)
          (is (= [9000 3] [(:cpu (first (of sam))) (rows)])))
        (testing "a room that was closed is charged for the last of its programs"
          (reset! rooms [])
          (swap! used assoc-in ["a" :cpu-us] 1500)
          (pass! 60)
          (write!)
          (is (= 9500 (:cpu (first (of sam))))))
        (testing "the next owner pays from then on"
          (reset! rooms [(assoc room :person kim)])
          (swap! used assoc-in ["a" :cpu-us] 1700)
          (pass! 60)
          (write!)
          (is (= [9500 200] (map #(:cpu (first (of %))) [sam kim]))))
        (is (= {sam 9500 kim 200} (update-vals (usage/totals @conn) :cpu)))))))

(deftest what-is-held-counts-by-time
  (with-meter
    (fn [{:keys [rooms used pass! write! of rows]}]
      (let [sam (random-uuid)]
        (reset! rooms [{:account "a" :room (random-uuid) :person sam :code 1000}])
        (reset! used {"a" {:disk 500}})
        (dotimes [_ 10] (pass! 60) (write!))
        (is (zero? (rows)) "it is written with the hour")
        (pass! 3000)
        (write!)
        ;; the last step counts for five minutes at most: a computer that slept held nothing
        (let [hour (first (of sam))]
          (is (about? 600000 (:code hour)))
          (is (about? 300000 (:disk hour))))
        (write! true)
        (is (about? 900000 (:code (first (of sam)))))))))

(deftest owners-see-their-rooms-and-admins-only-how-much
  (let [used (atom {})]
    (try
      (programs/keep-in! {:spent #(deref used) :end! (fn [_]) :forget! identity :memory 1048576})
      (c/with-company {:prepare c/team}
        (fn [{:keys [admin sam kim room open]}]
          (let [account (atom nil)]
            (open (fn [host]
                    (reset! account (capacity/account (get-in ((:lookup host) room) [:control :ctx])))
                    (swap! used assoc @account {:cpu-us 2000000 :byte-seconds 300})))
            (open (fn [host]
                    (let [settings #(:settings (ops/invoke! host % :rooms {}))
                          mine (get-in (settings sam) [:personal :usage])
                          people (get-in (settings admin) [:organization :people])]
                      (testing "written when the server stopped"
                        (is (= [[room "Launch" 2000000 300]] (map (juxt :room :title :cpu :memory) (filter (comp pos? :cpu) mine)))))
                      (is (empty? (filter (comp pos? :cpu) (get-in (settings kim) [:personal :usage]))) "a member is not the owner")
                      (is (= 2000000 (:cpu (:usage (some #(when (= sam (:id %)) %) people)))))
                      (is (not (re-find (re-pattern room) (pr-str (dissoc (settings admin) :personal)))) "an admin does not learn where")
                      (is (not-any? :usage (:people (settings sam))))))))))
      (finally (programs/keep-in! nil)))))

(deftest usage-errors-omit-exception-contents
  (let [events (atom [])
        stop! (usage/start! nil {:spent (constantly {}) :rooms (constantly [])})]
    (binding [trove/*log-fn* (fn [_ _ level _ event] (swap! events conj [level @event]))]
      (with-redefs [usage/write! (fn [& _] (throw (java.io.IOException. "private path")))]
        (stop!)))
    (is (= [[:error {:stage :usage :reason :io :exception "java.io.IOException"}]]
           (mapv (fn [[level event]] [level (:data event)]) @events)))
    (is (not (.contains (pr-str @events) "private path")))))
