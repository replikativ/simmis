(ns is.simm.desktop.room-calendar
  "An operator can dedicate a team calendar to a room. Only a complete
   bounded observation is served. No invitation or attendee data is retained."
  (:require [clojure.string :as str]
            [is.simm.desktop.google-read :as google]
            [hasch.core :as hasch])
  (:import [java.time Instant LocalDate OffsetDateTime ZoneOffset]
           [java.util.concurrent Executors TimeUnit]))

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

(defn project [snapshot interval now]
  (if (and (:observed snapshot) (<= 0 (- now (:observed snapshot)) 600000))
    (let [start (max (:from interval) (:from snapshot))
          end (min (:until interval) (:until snapshot))
          events (take 201 (filter #(and (< (:from %) end) (> (:until %) start)) (:events snapshot)))]
      {:observed (:observed snapshot) :partial? (or (> (count events) 200)
                                                   (> start (:from interval)) (< end (:until interval)))
       :events (if (< start end) (vec (take 200 events)) [])})
    {:unavailable? true}))

(defn service [selections wake!]
  (doseq [[room {:keys [calendar token-file titles? room-calls?] :as s}] selections]
    (google/check (and (string? room) (= room (str (parse-uuid room)))
                       (string? calendar) (not (str/blank? calendar)) (not= calendar "primary")
                       (string? token-file) (.isAbsolute (java.io.File. token-file))
                       (every? #(or (nil? %) (boolean? %)) [titles? room-calls?])
                       (every? #{:calendar :token-file :titles? :room-calls?} (keys s))) :invalid))
  (let [cache (atom {})
        workers (Executors/newScheduledThreadPool 2)]
    (doseq [[room selection] selections]
      (.scheduleWithFixedDelay workers
        ^Runnable (fn []
                    (let [result (try (observe (google/reader (:token-file selection)) selection (System/currentTimeMillis))
                                      (catch Exception _ nil))]
                      (swap! cache assoc room result)
                      (wake!)))
        0 300 TimeUnit/SECONDS))
    {:service (reify java.io.Closeable (close [_] (.shutdownNow workers)))
     :events (fn [room interval]
               (when (contains? selections room)
                 (project (get @cache room) interval (System/currentTimeMillis))))}))
