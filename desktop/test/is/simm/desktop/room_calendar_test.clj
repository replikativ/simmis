(ns is.simm.desktop.room-calendar-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.room-calendar :as calendar]
            [is.simm.desktop.google-calendar :as google-calendar]
            [is.simm.desktop.google-read :as google]
            [jsonista.core :as json]))

(deftest one-complete-room-schedule
  (let [interval (period/coordinates {:date "2026-04-02"})
        now (:from interval)
        selection {:calendar "room@company.invalid" :titles? true :room-calls? true}
        requests (atom [])
        all-day {:id "a" :start {:date "2026-04-01"} :end {:date "2026-04-03"}
                 :visibility "private" :location "Simmis" :summary "Do not disclose"}
        meeting {:id "b" :start {:dateTime "2026-04-01T23:30:00-07:00"}
                 :end {:dateTime "2026-04-02T00:30:00-07:00"} :summary "Design" :location "Simmis"}
        fetch (fn [path query _]
                (swap! requests conj [path query])
                (json/write-value-as-bytes
                  (if (:pageToken query) {:items [meeting {:id "c" :status "cancelled"}]}
                      {:items [all-day] :nextPageToken "second"})))
        snapshot (google-calendar/observe fetch selection now)
        view (calendar/project snapshot interval now)]
    (is (= 2 (count @requests)))
    (is (= "/calendar/v3/calendars/room%40company.invalid/events" (ffirst @requests)))
    (is (= ["Busy" "Design"] (map :title (:events view))))
    (is (= [false true] (map :room-call? (:events view))))
    (is (not (re-find #"Do not disclose|company.invalid|second" (pr-str snapshot))))
    (is (empty? (:events (calendar/project snapshot (period/coordinates {:date "2026-04-03"}) now))))
    (is (= 10 (:remaining-ms (calendar/project snapshot interval (+ now 599990)))))
    (is (:unavailable? (calendar/project snapshot interval (+ now 600001))))
    (is (:partial? (calendar/project snapshot (period/coordinates {:date "2026-04-01" :level "year"}) now)))
    (is (= ["Busy" "Busy"] (map :title (:events (google-calendar/observe fetch (select-keys selection [:calendar]) now)))))
    (is (thrown? Exception (google-calendar/observe (constantly (json/write-value-as-bytes
                                                          {:items [] :nextPageToken "loop"})) selection now)))))

(deftest connected-calendar-rechecks-between-pages
  (let [requests (atom [])
        observe (with-redefs [google/fixed-reader
                              (fn [origin pattern token!]
                                (fn [path _ _]
                                  (is (= "https://www.googleapis.com" origin))
                                  (is (re-matches pattern path))
                                  (let [token (token!)] (is (= "fixture" token)))
                                  (swap! requests conj path)
                                  (json/write-value-as-bytes {:items [] :nextPageToken "second"})))]
                  (google-calendar/transport "fixture" #(empty? @requests)))]
    (doseq [id ["primary" "ada@example.invalid" "a/b@group.calendar.google.com"]]
      (is (thrown? clojure.lang.ExceptionInfo (observe {:calendar id} 0))))
    (is (empty? @requests))
    (is (thrown? clojure.lang.ExceptionInfo (observe {:calendar "team@group.calendar.google.com"} 0)))
    (is (= ["/calendar/v3/calendars/team%40group.calendar.google.com/events"] @requests))))
