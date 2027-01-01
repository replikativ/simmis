(ns is.simm.desktop.google-calendar
  "Translate the selected calendar into the bounded room schedule."
  (:require [clojure.string :as str]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.connector-http :as http]
            [jsonista.core :as json]
            [hasch.core :as hasch])
  (:import [java.time Instant LocalDate LocalDateTime OffsetDateTime ZoneId ZoneOffset]
           [java.time.format DateTimeParseException]))

(def ^:private day 86400000)

(defn- millis [{:keys [date dateTime timeZone]}]
  (google/check (not= (some? date) (some? dateTime)) :invalid)
  (.toEpochMilli
    (if date
      (.toInstant (.atStartOfDay (LocalDate/parse date) ZoneOffset/UTC))
      (try
        (.toInstant (OffsetDateTime/parse dateTime))
        (catch DateTimeParseException _
          ;; A named zone alone cannot disambiguate a repeated or skipped hour.
          (google/check (not (str/blank? timeZone)) :invalid)
          (let [local (LocalDateTime/parse dateTime)
                offsets (.getValidOffsets (.getRules (ZoneId/of timeZone)) local)]
            (google/check (= 1 (count offsets)) :invalid)
            (.toInstant local (first offsets))))))))

(defn- event [{:keys [titles? room-calls? calendar]} {:keys [id start end summary location visibility status]}]
  (when-not (= status "cancelled")
    (let [from (millis start) until (millis end)
          details? (contains? #{nil "default" "public"} visibility)]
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

(defn calendars [fetch]
  (let [items (google/pages fetch "/calendar/v3/users/me/calendarList"
                            {:minAccessRole "reader" :maxResults 250
                             :fields "nextPageToken,items(id,summary,summaryOverride,primary,deleted,hidden,accessRole)"}
                            :items 8)
        choices (vec
                  (for [{:keys [id summary summaryOverride primary hidden deleted accessRole]} items
                        :when (and (not (or primary hidden deleted))
                                   (#{"owner" "writer" "writerWithoutPrivateAccess" "reader"} accessRole)
                                   (string? id) (not= "primary" id)
                                   (re-matches #"[^/\s\p{Cntrl}]{1,1024}" id)
                                   (not (str/includes? id "..")))
                        :let [title (some-> (if (str/blank? summaryOverride) summary summaryOverride)
                                            (str/replace #"[\p{Cntrl}\p{Cf}]" " ") str/trim)]
                        :when (seq title)]
                    {:calendar id :name (if (> (count title) 160)
                                          (str (subs title 0 (if (Character/isHighSurrogate (nth title 159)) 159 160)) "…")
                                          title)}))
        counts (frequencies (map :name choices))]
    (google/check (= (count choices) (count (set (map :calendar choices)))) :incomplete)
    (mapv (fn [{:keys [calendar name] :as choice}]
            (cond-> choice
              (> (counts name) 1) (update :name str " · " (subs (str (hasch/uuid calendar)) 0 8))))
          choices)))

(defn transport [token valid?]
  (let [fetch (google/calendar-reader token valid?)]
    (fn
      ([] (calendars fetch))
      ([{:keys [calendar private?] :as selection} now]
       (if (and private? (not= "primary" calendar))
         (let [title (some #(when (= calendar (:calendar %)) (:name %)) (calendars fetch))]
           (google/check title :invalid)
           (assoc (observe fetch selection now) :calendar-name title))
         (do
           (google/check (or private? (team-calendar? calendar)) :invalid)
           (observe fetch selection now)))))))

(defn from-file [{:keys [token-file] :as selection} now]
  (observe (google/reader token-file) selection now))

(defn insert!
  "One primary-calendar insertion. Never derive guests from a room entry."
  [token {:keys [id title from until guests]}]
  (let [event-id (str/replace id "-" "")
        stamp #(str (.toInstant (OffsetDateTime/parse %)))
        event (cond-> {:id event-id :summary title
                       :start {:dateTime (stamp from)} :end {:dateTime (stamp until)}}
                (seq guests) (assoc :attendees (mapv #(hash-map :email %) guests)
                                    :guestsCanInviteOthers false :guestsCanSeeOtherGuests false))
        {:keys [status body]} (http/request! "POST"
                                (str "https://www.googleapis.com/calendar/v3/calendars/primary/events?fields=id"
                                     (when (seq guests) "&sendUpdates=all"))
                                {"Authorization" (str "Bearer " token) "Content-Type" "application/json"}
                                (json/write-value-as-bytes event) 16384)]
    (cond
      (and (= status 200) (= event-id (:id (http/json-map body)))) :created
      (#{400 401 403 404 422} status) :rejected
      :else :unknown)))
