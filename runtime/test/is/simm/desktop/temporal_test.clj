(ns is.simm.desktop.temporal-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.coverage :as coverage]
            [is.simm.desktop.rollup :as rollup]
            [is.simm.desktop.period :as period]))

(deftest immutable-batch-groups
  (let [batch (fn [i] {:run (str i) :maintenance {:posts [{:id (str i) :time (mod i 3)}]}})
        build #(reduce coverage/admit nil (map batch (range %)))
        before (build 4096)
        index (build 10001)
        state {:wiki-index index}
        view #(mapv :node (:rows (coverage/page state %)))
        leaves (fn leaves [id]
                 (if (get-in index [:nodes id :run]) [id] (mapcat leaves (view id))))]
    (is (<= (count (view nil)) 14))
    (is (= 10001 (reduce + (map :posts (:rows (coverage/page state nil))))))
    (is (= (map str (reverse (range 10001))) (mapcat leaves (view nil))))
    (is (= {:first-time 0 :last-time 2}
           (select-keys (last (:rows (coverage/page state nil))) [:first-time :last-time])))
    (is (= (select-keys (:nodes index) (keys (:nodes before))) (:nodes before)))
    (is (identical? index (coverage/admit index (batch 10000))))
    (is (thrown? clojure.lang.ExceptionInfo (coverage/page state "missing")))))

(deftest weeks-cross-month-and-year-boundaries
  (let [week #(period/coordinates {:date % :level "week"})
        {:keys [from until previous next]} (week "2026-01-01")]
    (is (= ["2025-12-22" "2026-01-05"] [previous next]))
    (is (= from (:from (period/coordinates {:date "2025-12-29"}))))
    (is (= until (:until (week "2026-01-04"))))
    (is (= until (:from (week next))))
    (is (nil? (:previous (week "0001-01-01"))))
    (is (= (:until (period/coordinates {:date "9999-12-31"})) (:until (week "9999-12-31"))))
    (is (nil? (:next (week "9999-12-31"))))))

(deftest calendar-boundaries
  (let [{:keys [from until previous next] :as month}
        (period/coordinates {:date "2024-02-29" :level "month"})
        check (fn [at] {:plan {:id at :state :enabled :next-fire at :kind :wiki}})]
    (is (= (* 29 86400000) (- until from)))
    (is (= ["2024-01-01" "2024-03-01"] [previous next]))
    (is (thrown? clojure.lang.ExceptionInfo (period/coordinates {:date "2023-02-29"})))
    (is (= [from (dec until)]
           (mapv :time (period/planned month [(check until) (check (dec until)) (check from)
                                              (assoc (check from) :fault? true)
                                              (assoc (check from) :progress :review)
                                              (assoc-in (check from) [:plan :state] :paused)]))))))

(deftest recursive-summaries-stop-at-gaps
  (let [add #(coverage/admit %1 {:run %2 :maintenance {:posts [{:time 1}]}})
        before (reduce add nil ["a" "b" "c"])
        inputs (rollup/inputs before #(str "Prior " (:batches %)))
        after (add before "d")
        root (get-in after [:nodes (first (:roots after))])
        render #(rollup/render "d" inputs %)
        lines (render "1 | Copy.\n2 | June reported.\n4 | Disputed March or June.")
        notes [{:path "day.md" :after (clojure.string/join "\n" lines)}]]
    (is (= [1 2] (mapv :batches inputs)))
    (is (= "Disputed March or June." (rollup/excerpt root notes "day.md")))
    (is (= 1 (count (rollup/inputs before #(when (= 1 (:batches %)) "ok")))))
    (is (empty? (rollup/inputs before #(when (= 2 (:batches %)) "older"))))
    (is (= 1 (count (render "1 | A\n4 | No pair."))))
    (is (empty? (render "1 | [[forged]]")))
    (is (empty? (render "1 | https://example.org")))
    (is (empty? (render (str "1 | " (apply str (repeat 241 "x"))))))
    (is (empty? (render "1 | ")))
    (is (nil? (rollup/render "d" nil "1 | Manual.")))))

(deftest only-complete-schedules-have-gaps
  (let [request {:from "2027-01-04T09:00-08:00" :until "2027-01-04T12:00-08:00" :minutes 30}
        projection {:observed 1000 :events []}
        gaps #(period/calendar-gaps request (constantly %) (constantly true))
        minutes #(+ (.toEpochMilli (java.time.Instant/parse "2027-01-04T17:00:00Z")) (* 60000 %))
        event (fn [a b] {:from (minutes a) :until (minutes b)})]
    (is (= [["2027-01-04T17:00:00Z" "2027-01-04T20:00:00Z"]] (:gaps (gaps projection))))
    (is (= [["2027-01-04T17:15:00Z" "2027-01-04T17:45:00Z"]
            ["2027-01-04T18:30:00Z" "2027-01-04T19:30:00Z"]]
           (:gaps (gaps (assoc projection :events [(event 45 75) (event 60 90) (event -30 15)
                                                    (event 57 60) (event 150 151) (event 151 210)])))))
    (is (= [] (:gaps (gaps (assoc projection :events [(event -100 500)])))))
    (doseq [schedule [nil {} (assoc projection :partial? true) (assoc projection :unavailable? true)]]
      (is (= {:status :unknown} (gaps schedule))))
    (doseq [start ["2027-01-04T09:00" "2027-01-05T10:00Z" "2027-01-03T19:59Z"]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (period/calendar-gaps (assoc request :from start) (fn [_] (is false)) (constantly true)))))))

(deftest working-hours-follow-local-dates
  (let [ms #(.toEpochMilli (java.time.Instant/parse %))
        reads (atom [])
        request {:from "2027-03-12" :until "2027-03-16" :minutes 30
                 :working_hours {:zone "America/New_York" :start "09:00" :end "12:00"}}
        search (fn [r events]
                 (period/calendar-gaps r
                   (fn [interval] (swap! reads conj interval) {:observed 1000 :events events})
                   (constantly true)))
        result (search request [{:from (ms "2027-03-15T12:30:00Z") :until (ms "2027-03-15T14:00:00Z")}
                                {:from (ms "2027-03-12T15:00:00Z") :until (ms "2027-03-12T15:30:00Z")}])]
    (is (= [["2027-03-12T09:00-05:00" "2027-03-12T10:00-05:00"]
            ["2027-03-12T10:30-05:00" "2027-03-12T12:00-05:00"]
            ["2027-03-15T10:00-04:00" "2027-03-15T12:00-04:00"]] (:gaps result)))
    (is (= [{:from (ms "2027-03-12T00:00:00Z") :until (ms "2027-03-16T00:00:00Z")}] @reads))
    (let [tokyo (assoc request :working_hours {:zone "Asia/Tokyo" :start "07:00" :end "09:00" :days [6 7]})]
      (is (= [["2027-03-14T07:00+09:00" "2027-03-14T09:00+09:00"]]
             (:gaps (search tokyo [{:all-day? true :from (ms "2027-03-13T00:00:00Z")
                                    :until (ms "2027-03-14T00:00:00Z")}]))))
      (is (= (ms "2027-03-12T22:00:00Z") (:from (last @reads)))))
    (is (= {:status :unknown}
           (period/calendar-gaps request (constantly {:observed 1 :events [] :partial? true}) (constantly true))))
    (is (= {:status :unknown}
           (period/calendar-gaps request (constantly {:observed 1 :events []}) (constantly false))))
    (reset! reads [])
    (doseq [r [(assoc request :until "2027-03-20")
               (assoc-in request [:working_hours :zone] "Unknown/Zone")
               (assoc-in request [:working_hours :zone] "-05:00")
               (assoc-in request [:working_hours :zone] "GMT-05:00")
               (assoc-in request [:working_hours :start] "13:00")
               (assoc request :working_hours {:zone "America/New_York" :days [7] :start "02:30" :end "04:00"})
               (assoc request :from "2027-11-07" :until "2027-11-08"
                      :working_hours {:zone "America/New_York" :days [7] :start "01:30" :end "04:00"})]]
      (is (thrown? clojure.lang.ExceptionInfo (search r []))))
    (is (empty? @reads))))

(deftest local-calendar-boundaries
  (let [local #(period/coordinates {:date % :level %2 :zone "America/New_York"})
        hours (fn [{:keys [from until]}] (quot (- until from) 3600000))]
    (is (= 23 (hours (local "2027-03-14" "day"))))
    (is (= 25 (hours (local "2027-11-07" "day"))))
    (is (= 167 (hours (local "2027-03-14" "week"))))
    (doseq [level ["day" "week" "month" "year"]]
      (let [{:keys [civil-from civil-until previous next from until segments]}
            (local "2027-03-14" level)]
        (is (= [civil-from civil-until]
               ((juxt :from :until) (period/coordinates {:date "2027-03-14" :level level}))))
        (is (= from (:until (local previous level)) (ffirst segments)))
        (is (= until (:from (local next level)) (second (last segments))))))
    (doseq [zone ["-05:00" "unknown" ""]]
      (is (thrown? clojure.lang.ExceptionInfo (period/coordinates {:zone zone}))))))

(deftest skipped-date-keeps-navigation
  (let [day #(period/coordinates {:date % :zone "Pacific/Apia"})
        skipped (day (:next (day "2011-12-29")))]
    (is (= "2011-12-30" (:date skipped)))
    (is (= (:from skipped) (:until skipped)))
    (is (= 86400000 (- (:civil-until skipped) (:civil-from skipped))))
    (is (= "2011-12-31" (:next skipped)))))

(deftest room-entry-export-range
  (let [entry #(period/appointment {:title "Call" :from %1 :until %2})]
    (is (thrown? clojure.lang.ExceptionInfo (entry "0001-01-01T00:30+01:00" "0001-01-01T01:30+01:00")))
    (is (thrown? clojure.lang.ExceptionInfo (entry "9999-12-31T15:30-08:00" "9999-12-31T16:30-08:00")))
    (is (= "Call" (:title (entry "0001-01-01T01:00+01:00" "0001-01-01T02:00+01:00"))))
    (is (= "Call" (:title (entry "9999-12-31T15:30-08:00" "9999-12-31T15:59-08:00"))))))
