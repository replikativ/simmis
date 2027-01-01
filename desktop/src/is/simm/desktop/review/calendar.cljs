(ns is.simm.desktop.review.calendar
  "One selected interval for messages, published journals, planned work and optional team events."
  (:require [clojure.string :as str]
            [is.simm.desktop.review.week :as week]
            [is.simm.desktop.review.icalendar :as ical]
            [is.simm.desktop.ui.date-picker :as dates]
            [is.simm.desktop.ui.icons :as icons]
            [is.simm.desktop.ui.controls :refer [choice jump]]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(def ^:private day 86400000)

(defn- browser-zone []
  (aget (.resolvedOptions (js/Intl.DateTimeFormat.)) "timeZone"))

(defn- today [zone]
  (let [now (js/Date.)]
    (dates/day (if (= zone "UTC") (.getTime now)
                   (- (.getTime now) (* 60000 (.getTimezoneOffset now)))))))

(defn- grid-view [{:keys [civil-from civil-until segments schedule] :as result}]
  (if segments
    (cond-> (assoc result :from civil-from :until civil-until)
      schedule (update-in [:schedule :events] #(week/wall-events segments %)))
    result))

(defn- date-label [ms]
  (.toLocaleDateString (js/Date. ms) "en-GB"
                       #js {:timeZone "UTC" :weekday "short" :day "numeric" :month "short" :year "numeric"}))

(defn- clock [ms] (subs (.toISOString (js/Date. ms)) 11 16))

(defn- period-title [{:keys [date level from until]}]
  (case level
    "year" (subs date 0 4)
    "month" (.toLocaleDateString (js/Date. from) "en-GB" #js {:timeZone "UTC" :month "long" :year "numeric"})
    "week" (let [label #(.toLocaleDateString (js/Date. %) "en-GB"
                                               #js {:timeZone "UTC" :day "numeric" :month "short" :year "numeric"})]
             (str (label from) " – " (label (dec until))))
    (date-label from)))

(defn- day-button [ms today {:keys [date schedule]} journals checks messages move]
  (let [d (dates/day ms)
        events (->> (:events schedule)
                    (filter #(and (< (:from %) (+ ms day)) (> (:until %) ms)))
                    (map #(or (:occurrence %) %)) distinct)
        known? (and schedule (not (:unavailable? schedule)))
        n (count events)
        preview (or (some #(when (not= "Busy" (:title %)) (:title %)) events) (:title (first events)))
        markers (cond-> []
                  (journals d) (conj [:note "Journal"])
                  (checks d) (conj [:history "Scheduled check"])
                  (messages d) (conj [:room "Messages on this page"]))]
    (el/button {:key d :class "calendar-day" :aria-pressed (str (= d date))
                :aria-current (when (= today d) "date")
                :aria-label (str d
                                 (when known? (str ", " n (if (= 1 n) " listed event" " listed events")
                                                   (when (:partial? schedule) ", partial results")))
                                 (when preview (str ", " preview))
                                 (when (seq markers) (str ", " (str/join ", " (mapv second markers)))))
                :on-click #(move d "day")}
      (el/span {:class "calendar-day-number"} (str (.getUTCDate (js/Date. ms))))
      (when (pos? n)
        (el/span {:class "calendar-count"} (str n (when (:partial? schedule) "+"))))
      (when preview (el/span {:class "calendar-preview"} preview))
      (when (seq markers)
        (el/span {:class "calendar-activity"}
          (mapv (fn [[kind label]]
                  (el/span {:key kind :title label} (icons/icon kind))) markers))))))

(defn- date-grid [{:keys [from until journal planned rows zone segments] :as result} move]
  (let [today (today zone)
        offset (mod (+ 6 (.getUTCDay (js/Date. from))) 7)
        journals (set (map :date (:children journal)))
        checks (set (map #(dates/day (week/wall-time segments (:time %))) planned))
        messages (set (map #(dates/day (week/wall-time segments (:time %))) rows))]
    (el/div {:class "calendar-grid" :role "group" :aria-label (str "Calendar in " zone)}
      (mapv #(el/span {:key %} %) ["Mon" "Tue" "Wed" "Thu" "Fri" "Sat" "Sun"])
      (mapv #(el/span {:key %} "") (range offset))
      (mapv #(day-button % today result journals checks messages move)
            (range from until day)))))

(defn- event-time [heading {:keys [from until all-day?]}]
  (if all-day?
    (str "All day" (when (not= (dates/day from) (dates/day (dec until)))
                     (str " · through " (date-label (dec until)))))
    (str (when (not= (dates/day heading) (dates/day from)) (str (date-label from) " "))
         (clock from) " – "
         (when (not= (dates/day from) (dates/day until)) (str (date-label until) " "))
         (clock until) " UTC")))

(defn- local-time [{:keys [from until all-day?]}]
  (let [start (js/Date. from) end (js/Date. until)]
    (when-not (or all-day? (and (zero? (.getTimezoneOffset start)) (zero? (.getTimezoneOffset end))))
      (let [format #(.toLocaleString % "en-GB" #js {:month "short" :day "numeric" :hour "2-digit"
                                                    :minute "2-digit" :timeZoneName "short"})]
        (if (and (= (.toDateString start) (.toDateString end))
                 (= (.getTimezoneOffset start) (.getTimezoneOffset end)))
          (str (.toLocaleString start "en-GB" #js {:month "short" :day "numeric" :hour "2-digit" :minute "2-digit"})
               " – " (.toLocaleTimeString end "en-GB" #js {:hour "2-digit" :minute "2-digit" :timeZoneName "short"}))
          (str (format start) " – " (format end)))))))

(defn- room-link [context room]
  (when-let [title (get-in context [:rooms room :title])]
    (el/button {:class "calendar-origin" :on-click #((:scope! context) room)}
      (el/span {:style {:background-color (str "hsl(" (mod (hash room) 360) " 60% 48%)")}})
      title)))

(defn- agenda-day [context [start group] dispatch!]
  (let [local-zone? (not= "UTC" (:zone context))]
    (el/div {:class "agenda-day" :key (dates/day start)}
      (el/strong {} (date-label start))
      (mapv (fn [{:keys [id title room-call? room calendar-label] :as event}]
              (let [desk (or (get-in context [:rooms room]) (:desk context))
                    utc (event-time start event)
                    local (local-time event)
                    local? (and local local-zone?)]
                (el/div {:key id :class "agenda-event"}
                  (el/div {:class "agenda-details"}
                    (when room (room-link context room))
                    (when calendar-label (el/element :small {} calendar-label))
                    (el/span {:class "agenda-title"} title)
                    (when-let [people (:people event)] (el/element :small {} (str "Suggested participants · " people)))
                    (el/element :time {} (if local? local utc))
                    (when local
                      (el/element :small {} (if local? utc (str "Your time · " local)))))
                  (el/div {:class "activity-links"}
                    (when (and room-call? (:meeting? desk))
                      (el/button {:class "thread-action" :on-click #(dispatch! [:meeting (:id desk)])}
                        "Join room call"))
                    (when (:uid event)
                      (icons/tool :download (str "Download " title " (.ics)") #(ical/download! [event]))))))) group))))

(defn- week-grid [context from events move]
  (let [zone (:zone context)
        days (week/days from events)
        slots (mapcat :slots days)
        first-hour (if (seq slots) (max 0 (dec (int (/ (apply min (map :top slots)) week/hour)))) 0)
        last-hour (if (seq slots) (min 24 (inc (js/Math.ceil (/ (apply max (map :bottom slots)) week/hour)))) 0)
        pixels #(str (* 48 (/ % week/hour)) "px")
        chip (fn [start {:keys [id title calendar-label room top bottom column columns] :as event}]
               (let [label (str/join " · " (remove nil? [title (date-label start)
                                                          (when-let [raw (:occurrence event)] (local-time raw))
                                                          (event-time start (or (:occurrence event) event))
                                                          (get-in context [:rooms room :title]) calendar-label]))
                     color (mod (hash (or room calendar-label)) 360)]
                 (el/button {:key id :class "week-event" :title label :aria-label label
                             :style (cond-> {:border-inline-start-color (str "hsl(" color " 60% 48%)")
                                             :background-color (str "hsl(" color " 65% 52% / 14%)")}
                                      top (assoc :position "absolute"
                                                 :top (pixels (- top (* first-hour week/hour)))
                                                 :height (pixels (- bottom top))
                                                 :left (str (/ (* 100 column) columns) "%")
                                                 :width (str (/ 100 columns) "%")))
                             :on-click #(move (dates/day start) "day")}
                   (el/strong {} title)
                   (when (and top (>= (- bottom top) week/hour))
                     (el/span {} (clock (max start (:from event))))))))]
    (el/details {:class "week-schedule"}
      (el/summary {} (str "Week by hour · " zone))
      (el/div {:class "week-scroll" :tabindex 0 :role "region" :aria-label (str "Weekly schedule in " zone)}
        (el/div {:class "week-hours"
                 :style {:grid-template-columns
                         (str "52px " (str/join " " (map #(str "minmax(" (max 88 (* 40 (:columns %))) "px, 1fr)") days)))}}
          (el/span {:class "week-label"} (if (= zone "UTC") "UTC" "Local"))
          (mapv (fn [{:keys [start]}]
                  (el/button {:key (str "day-" start) :class "week-date"
                              :on-click #(move (dates/day start) "day")}
                    (.toLocaleDateString (js/Date. start) "en-GB"
                                         #js {:weekday "short" :day "numeric" :month "short" :timeZone "UTC"}))) days)
          (when (some (comp seq :all-day) days)
            (into [(el/span {:class "week-label"} "All day")]
                  (map (fn [{:keys [start all-day]}]
                         (el/div {:class "week-all-day" :key (str "all-" start)}
                           (mapv #(chip start %) all-day))) days)))
          (when (seq slots)
            (el/div {:class "week-times"}
              (mapv (fn [h] (el/span {:key h} (clock (* h week/hour)))) (range first-hour last-hour))))
          (when (seq slots)
            (mapv (fn [{:keys [start slots]}]
                    (el/div {:class "week-column" :key (str "slots-" start)}
                      (mapv #(chip start %) slots))) days)))))))

(defn- schedule [context {:keys [events partial? unavailable? observed sources]} dispatch!]
  (let [days (week/agenda (:segments context) events)]
    (el/section {:class "calendar-agenda"}
      (el/div {:class "calendar-heading"}
        (el/h3 {} "Calendar events")
        (when (and (seq events) (every? :uid events))
          (el/button {:class "thread-action" :on-click #(ical/download! events)}
            (if partial? "Download listed events (.ics)" "Download events (.ics)")))
        (when observed
          (el/span {} (str "Updated " (dates/day observed) " · " (clock observed) " UTC"))))
      (when (seq sources)
        (el/div {:class "calendar-sources"}
          (mapv (fn [{:keys [room calendar-label unavailable? partial? native?]}]
                  (el/span {:key (pr-str [room calendar-label native?])}
                    (when room (str (get-in context [:rooms room :title]) " · "))
                    calendar-label
                    (cond unavailable? " (unavailable)" partial? " (partial)"))) sources)))
      (cond
        unavailable? (el/p {:class "team-note" :role "status"} "Calendar unavailable. Check the connection.")
        partial? (el/p {:class "team-note" :role "status"}
                   "Only part of this period is available. Unlisted times may still be busy.")
        (empty? events) (el/p {:class "team-note"} "No events in this period."))
      (when (and (:week context) (seq events))
        (week-grid context (:week context) (:grid-events context) (:move context)))
      (mapv #(agenda-day context % dispatch!) days))))

(defn view [{:keys [desk mount result trail cursor picker directory]} dispatch! select!]
  (let [{:keys [date level previous next journal rows after]} result
        room (:id desk)
        zone (or (:zone result) "UTC")
        local (browser-zone)
        grid (grid-view result)
        position {:date date :level level :zone zone}
        move (fn [d l] (select! {:cursor {:date d :level l :zone zone}}))
        stamp #(subs (.toISOString (js/Date. (week/wall-time (:segments result) %))) 0 16)
        context {:desk desk :move move :zone zone :week (when (= "week" level) (:from grid))
                 :grid-events (get-in grid [:schedule :events])
                 :segments (:segments result)
                 :rooms (into {} (map (juxt :id identity)) directory)
                 :scope! #(select! {:room % :rooms nil :cursor position})}
        page (:page journal)
        open (fn [{:keys [path]} label]
               (jump dispatch! (layout/address (layout/attachment room mount)
                                               {:path path :revision (:revision journal)}) label))]
    (el/div {:class "room-calendar"}
      (el/div {:class "calendar-heading"}
        (el/strong {:aria-live "polite"} (period-title grid))
        (choice "Period" level [["day" "Day"] ["week" "Week"] ["month" "Month"] ["year" "Year"]] #(move date %)))
      (el/div {:class "activity-links calendar-controls"}
        (el/button {:class "thread-action" :disabled (nil? previous)
                    :aria-label "Previous period" :on-click #(move previous level)} "‹")
        (dates/field (str "Calendar date (" zone ")") date picker
                     #(select! {:cursor cursor :trail trail :picker %})
                     #(if % (move % "day") (select! {:cursor {:zone zone}})) (today zone))
        (el/button {:class "thread-action" :disabled (nil? next)
                    :aria-label "Next period" :on-click #(move next level)} "›")
        (el/button {:class "thread-action" :on-click #(select! {:cursor {:level level :zone zone}})} "Today")
        (if (and local (not= local "UTC"))
          (choice "Time zone" zone [["UTC" "UTC"] [local local]]
                  #(select! {:cursor (assoc (select-keys cursor [:date]) :level level :zone %)}))
          (el/span {} "UTC")))
      (when (#{"month" "week"} level) (date-grid grid move))
      (when-let [data (:schedule result)] (schedule context data dispatch!))
      (when (:more? result)
        (el/p {:class "team-note" :role "status"} "Showing a selection of activity. Open a room for its full timeline."))
      (when page
        (el/div {:class "briefing-row"}
          (open page "Open published journal")
          (el/p {} (:excerpt page))))
      (when (seq (:children journal))
        (el/div {}
          (el/h3 {} "Published summaries")
          (mapv (fn [{child :date :as item}]
                  (el/div {:key child :class "briefing-row"}
                    (el/button {:class "thread-action"
                                :on-click #(move child (if (= level "year") "month" "day"))}
                      (subs child 0 (if (= level "year") 7 10)))
                    (open item (or (not-empty (:excerpt item)) "Open journal"))))
                (:children journal))))
      (when (seq (:planned result))
        (el/div {}
          (el/h3 {} "Scheduled checks")
          (mapv (fn [{:keys [id time label room]}]
                  (el/div {:class "briefing-row" :key (str room id)}
                    (when room (room-link context room))
                    (el/element :small {} (str (stamp time) " " zone))
                    (el/span {} label))) (:planned result))))
      (el/h3 {} "Recorded messages")
      (when (seq trail)
        (el/button {:class "thread-action"
                    :on-click #(select! {:cursor (peek trail) :trail (pop trail)})} "Earlier in period"))
      (if (seq rows)
        (mapv (fn [{:keys [id author time summary] origin :room}]
                (let [stamp (stamp time)]
                  (el/div {:key (str origin id) :class "briefing-row"}
                    (when origin (room-link context origin))
                    (el/element :small {} (str (subs stamp 0 10) " · " (subs stamp 11 16) " · " author))
                    (jump dispatch! (layout/address (layout/pane :room (or origin room)) {:anchor id})
                          (or (not-empty summary) "Open message"))))) rows)
        (el/p {:class "team-note"} "No messages in this period."))
      (when after
        (el/button {:class "thread-action"
                    :on-click #(select! {:cursor (assoc position :after after)
                                         :trail (conj (vec trail) (merge cursor position))})}
          "Later in period")))))
