(ns is.simm.desktop.google-calendar
  "Translate the selected calendar into the bounded room schedule."
  (:require [clojure.string :as str]
            [is.simm.desktop.google-read :as google]
            [hasch.core :as hasch])
  (:import [java.time Instant LocalDate OffsetDateTime ZoneOffset]))

(def ^:private day 86400000)

(defn- millis [{:keys [date dateTime]}]
  (if date
    (.toEpochMilli (.toInstant (.atStartOfDay (LocalDate/parse date) ZoneOffset/UTC)))
    (.toEpochMilli (.toInstant (OffsetDateTime/parse dateTime)))))

(defn- event [{:keys [titles? room-calls? calendar]} {:keys [id start end summary location visibility status]}]
  (when-not (= status "cancelled")
    (let [from (millis start) until (millis end)
          details? (not (#{"private" "confidential"} visibility))]
      (google/check (and (seq id) (< from until) (= (some? (:date start)) (some? (:date end)))) :invalid)
      {:id (str (hasch/uuid [calendar id])) :from from :until until :all-day? (some? (:date start))
       :title (if (and titles? details? (not (str/blank? summary))) (subs summary 0 (min 200 (count summary))) "Busy")
       :room-call? (boolean (and details? room-calls? (= "Simmis" location)))})))

(defn observe [fetch {:keys [calendar] :as selection} now]
  (let [today (* day (quot now day))
        from (- today (* 31 day)) until (+ today (* 91 day))
        items (google/pages fetch (str "/calendar/v3/calendars/" (google/encode calendar) "/events")
                            {:timeMin (str (Instant/ofEpochMilli from)) :timeMax (str (Instant/ofEpochMilli until))
                             :timeZone "UTC" :singleEvents true :maxResults 250
                             :fields (str "nextPageToken,items(id,status,start,end,visibility"
                                          (when (:titles? selection) ",summary")
                                          (when (:room-calls? selection) ",location") ")")}
                            :items 20)
        events (into [] (keep (partial event selection)) items)]
    (google/check (= (count events) (count (set (map :id events)))) :incomplete)
    {:observed now :from from :until until :events (vec (sort-by (juxt :from :id) events))}))

(defn team-calendar? [id]
  (boolean (and (string? id) (re-matches #"[^@\s/]+@group\.calendar\.google\.com" id))))

(defn transport [token valid?]
  (let [fetch (google/calendar-reader token valid?)]
    (fn [selection now]
      (google/check (team-calendar? (:calendar selection)) :invalid)
      (observe fetch selection now))))

(defn from-file [{:keys [token-file] :as selection} now]
  (observe (google/reader token-file) selection now))
