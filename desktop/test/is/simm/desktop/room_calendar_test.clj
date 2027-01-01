(ns is.simm.desktop.room-calendar-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.review.week :as week]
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
    (is (every? #(= [true "UTC"] ((juxt :singleEvents :timeZone) (second %))) @requests))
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

(deftest calendar-instances-use-their-own-offset
  (let [time #(hash-map :dateTime % :timeZone "America/New_York")
        instance (fn [id start end]
                   {:id id :summary "Shift" :location "Simmis" :start (time start) :end (time end)})
        first-shift (instance "1" "2026-03-08T01:30:00" "2026-03-08T03:30:00")
        second-shift (instance "2" "2026-03-15T01:30:00" "2026-03-15T03:30:00")
        now (:from (period/coordinates {:date "2026-03-08"}))
        observe #(google-calendar/observe (constantly (json/write-value-as-bytes {:items %}))
                                           {:calendar "team" :titles? true :room-calls? true} now)
        snapshot (observe [first-shift second-shift])
        [a b] (:events snapshot)]
    (is (not= (:id a) (:id b)))
    (is (= [3600000 7200000] (map #(- (:until %) (:from %)) [a b])))
    (is (= [a] (:events (calendar/project snapshot (period/coordinates {:date "2026-03-08" :level "week"}) now))))
    (is (= ["Busy" false] ((juxt :title :room-call?) (first (:events (observe [(assoc first-shift :visibility "unknown")]))))))
    (let [fall (instance "3" "2026-11-01T01:30:00-04:00" "2026-11-01T01:30:00-05:00")
          event (first (:events (observe [fall])))]
      (is (= 3600000 (- (:until event) (:from event))))
      (doseq [invalid [(assoc fall :start (time "2026-11-01T01:30:00"))
                       (assoc first-shift :start (time "2026-03-08T02:30:00"))
                       (assoc first-shift :start {:dateTime "2026-03-08T01:30:00"})
                       (assoc-in first-shift [:start :date] "2026-03-08")]]
        (is (thrown? clojure.lang.ExceptionInfo (observe [invalid])))))))

(deftest busy-weeks-stay-bounded
  (let [{:keys [from] :as week} (period/coordinates {:date "2026-04-02" :level "week"})
        event {:from from :until (inc from)}
        snapshot (assoc week :events (mapv #(assoc event :id %) (range 201)) :observed from)
        result (calendar/project snapshot week from)]
    (is (:partial? result))
    (is (= 200 (count (:events result))))))

(defn- overview [read-room allowed request]
  ((calendar/capture-overview read-room allowed request) identity))

(deftest only-selected-readable-rooms-compose
  (let [calls (atom [])
        read-room (fn [{:keys [room]}]
                    (swap! calls conj room)
                    {:rows [{:id "post" :time 1}] :planned [{:id "check" :time 2}]
                     :schedule (if (= room "lost")
                                 {:unavailable? true}
                                 {:observed 100 :remaining-ms (if (= room "a") 12 30)
                                  :events [{:id "same" :from 2 :until 3}]})})
        view #(overview read-room ["a" "b" "lost"] {:rooms % :date "2026-04-01"})]
    (is (:error (view ["a" "hidden"])))
    (is (:error (view ["a" "a"])))
    (is (empty? @calls))
    (let [{:keys [schedule rows planned]} (view ["a" "b" "lost"])]
      (is (= ["a" "b" "lost"] (mapv :room rows) (mapv :room planned)))
      (is (= 12 (:remaining-ms schedule)))
      (is (:partial? schedule))
      (is (= #{"a" "b"} (set (map :room (:events schedule)))))
      (is (= 2 (count (distinct (map :id (:events schedule)))))))
    (is (empty? (:rows (view []))))
    (is (= ["b"] (mapv :room (:rows (view ["b"])))))))

(deftest named-sources-outlive-empty-event-lists
  (let [empty-view {:events [] :partial? false :observed 1 :remaining-ms 100}
        unavailable {:unavailable? true}
        mixed (calendar/combine :calendar-label [["Design" empty-view] ["Support" unavailable]])
        lost (calendar/combine :calendar-label [["Planning" unavailable]])
        overview (calendar/combine :room [["a" mixed] ["b" lost]])]
    (is (:unavailable? lost))
    (is (empty? (:events overview)))
    (is (:partial? overview))
    (is (= [{:room "a" :calendar-label "Design" :partial? false}
            {:room "a" :calendar-label "Support" :unavailable? true}
            {:room "b" :calendar-label "Planning" :unavailable? true}]
           (:sources overview)))))

(deftest freshness-after-sequential-reads
  (let [now (atom 600000)
        read-room (fn [{:keys [room]}]
                    (when (= room "b") (swap! now + 900))
                    {:schedule {:observed (if (= room "a") 1000 @now)
                                :remaining-ms (if (= room "a") 1000 600000) :events []}})
        result {:activity {:data (overview read-room ["a" "b"] {:rooms ["a" "b"]})}}
        path [:activity :data :schedule]]
    (is (= 100 (get-in (calendar/at-delivery result path @now) (conj path :remaining-ms))))
    (is (= {:error :changed} (calendar/at-delivery result path (swap! now + 100))))))

(deftest primary-calendar-is-private-only
  (let [paths (atom [])
        observe (with-redefs [google/calendar-reader
                              (fn [_ _]
                                (fn [path _ _]
                                  (swap! paths conj path)
                                  (json/write-value-as-bytes {:items []})))]
                  (google-calendar/transport "fixture" (constantly true)))]
    (is (thrown? clojure.lang.ExceptionInfo (observe {:calendar "primary"} 0)))
    (is (thrown? clojure.lang.ExceptionInfo (observe {:private? true :calendar "other"} 0)))
    (is (empty? (:events (observe {:private? true :calendar "primary"} 0))))
    (is (= ["/calendar/v3/users/me/calendarList" "/calendar/v3/calendars/primary/events"] @paths))))

(deftest discover-readable-calendars
  (let [pages (atom [])
        fetch (fn [path params _]
                (swap! pages conj [path params])
                (json/write-value-as-bytes
                  (if (:pageToken params)
                    {:items [{:id "project" :accessRole "reader" :summary "Default" :summaryOverride "Design"}]}
                    {:nextPageToken "2"
                     :items [{:id "me" :primary true :summary "Me" :accessRole "owner"}
                             {:id "secret" :hidden true :summary "Hidden" :accessRole "reader"}
                             {:id "old" :deleted true :summary "Old" :accessRole "owner"}
                             {:id "busy" :summary "Busy only" :accessRole "freeBusyReader"}
                             {:id "../events" :summary "Invalid" :accessRole "reader"}]})))]
    (is (= [{:calendar "project" :name "Design"}] (google-calendar/calendars fetch)))
    (is (= [nil "2"] (mapv (comp :pageToken second) @pages)))
    (is (every? #(= "reader" (:minAccessRole (second %))) @pages))
    (is (thrown? clojure.lang.ExceptionInfo
                 (google-calendar/calendars (fn [& _] (json/write-value-as-bytes {:items [] :nextPageToken "again"})))))))

(deftest secondary-calendar-rechecks-visibility
  (let [visible? (atom true)
        event-reads (atom 0)
        fetch (fn [path _ _]
                (json/write-value-as-bytes
                  (case path
                    "/calendar/v3/users/me/calendarList"
                    {:items (if @visible? [{:id "staff@example.org" :summary "Staff" :accessRole "owner"}] [])}
                    "/calendar/v3/calendars/staff%40example.org/events"
                    (do (swap! event-reads inc) {:items []}))))
        observe (with-redefs [google/calendar-reader (fn [_ _] fetch)]
                  (google-calendar/transport "fixture" (constantly true)))
        read! #(observe {:private? true :calendar "staff@example.org"} 0)]
    (is (= [{:calendar "staff@example.org" :name "Staff"}] (observe)))
    (is (= {:calendar-name "Staff" :events []} (select-keys (read!) [:calendar-name :events])))
    (reset! visible? false)
    (is (thrown? clojure.lang.ExceptionInfo (read!)))
    (is (= 1 @event-reads))))

(deftest calendar-identities-survive-filtering
  (let [schedule (fn [room title]
                   (calendar/named-schedule room [["Schedule" {:events [{:id "original" :title title}]}]]))
        uid #(-> % :events first :uid)
        a (schedule "a" "Planning")
        b (schedule "b" "Busy")]
    (is (uuid? (parse-uuid (uid a))))
    (is (= (uid a) (uid (schedule "a" "New title"))))
    (is (= (uid a) (uid (calendar/combine :room [["a" a]]))))
    (is (not= (uid a) (uid b)))
    (let [personal (fn [key label]
                     (uid (calendar/named-schedule "home" [[label {:source-key key :events [{:id "one"}]}]])))]
      (is (= (personal "a" "Design") (personal "a" "Studio")))
      (is (not= (personal "a" "Design") (personal "b" "Design"))))))

(deftest weekly-event-columns
  (let [event (fn [id start end] {:id id :from (* start week/hour) :until (* end week/hour)})
        [mon tue wed :as days] (week/days 0 [(event "a" -1 1) (event "b" 0 2)
                                             (event "c" 1 3) (event "d" 3 4)
                                             (event "e" 23.9 25)
                                             (assoc (event "holiday" 0 48) :all-day? true)])]
    (is (= 7 (count days)))
    (is (= [[0 2] [1 2] [0 2] [0 1] [0 1]] (mapv (juxt :column :columns) (:slots mon))))
    (is (= [0 0] (mapv #(-> % :slots first :top) [mon tue])))
    (is (= week/day (-> mon :slots last :bottom)))
    (is (= ["e"] (mapv :id (:slots tue))))
    (is (= [1 1 0] (mapv #(count (:all-day %)) [mon tue wed])))))

(deftest local-dates-and-clock-changes
  (let [ms #(.toEpochMilli (java.time.Instant/parse %))
        read-room (fn [cmd] (is (= "Asia/Tokyo" (:zone cmd))) {})
        view (overview read-room ["a"] {:rooms ["a"] :date "2027-03-14" :level "day" :zone "Asia/Tokyo"})
        now (:from view)
        snapshot {:observed now :from (- now week/day) :until (+ now (* 2 week/day))
                  :events [{:id "previous" :all-day? true :from (- (:civil-from view) week/day) :until (:civil-from view)}
                           {:id "early" :from now :until (inc now)}
                           {:id "today" :all-day? true :from (:civil-from view) :until (:civil-until view)}
                           {:id "late" :from (:until view) :until (inc (:until view))}]}]
    (is (= (ms "2027-03-13T15:00:00Z") now))
    (is (= ["early" "today"] (mapv :id (:events (calendar/project snapshot view now)))))
    (is (:partial? (calendar/project (assoc snapshot :until (:until view)) view now)))
    (is (= :invalid (:error (overview read-room ["a"] {:rooms ["a"] :zone "Bad/Zone"}))))
    (let [sunday (fn [date from until]
                   (let [{:keys [segments civil-from]} (period/coordinates {:date date :level "week" :zone "America/New_York"})
                         event {:id "meeting" :from (ms from) :until (ms until)}
                         slots (:slots (last (week/days civil-from (week/wall-events segments [event]))))]
                     (is (= [event event] (mapv :occurrence slots)))
                     (mapv (juxt #(/ (:top %) week/hour) #(/ (:bottom %) week/hour) :columns) slots)))]
      (is (= [[3/2 2 1] [3 7/2 1]]
             (sunday "2027-03-14" "2027-03-14T06:30:00Z" "2027-03-14T07:30:00Z")))
      (is (= [[1 2 2] [1 2 2]]
             (sunday "2027-11-07" "2027-11-07T05:00:00Z" "2027-11-07T07:00:00Z"))))))

(deftest agenda-keeps-chronology
  (let [ms #(.toEpochMilli (java.time.Instant/parse %))
        {:keys [segments civil-from]} (period/coordinates {:date "2027-11-07" :zone "America/New_York"})
        later {:from (ms "2027-11-07T06:10:00Z")}
        earlier {:from (ms "2027-11-07T05:50:00Z")}
        holiday {:from civil-from :all-day? true}]
    (is (= [[civil-from [holiday earlier later]]]
           (week/agenda segments [later earlier holiday])))))

(deftest room-entries-preserve-coverage
  (let [interval (period/coordinates {:date "2027-01-04"})
        start (:from interval)
        slot (fn [n offset]
               (let [from (+ start offset) id (str n)]
                 [[from id] {:id id :uid id :from from :until (+ from 3600000) :title "Review"}]))
        entries (into (sorted-map) [(slot 1 -3600000) (slot 2 -60000) (slot 3 86400000)])
        unavailable {:unavailable? true :sources [{:calendar-label "Shared" :unavailable? true}]}
        mixed (period/room-schedule entries interval unavailable)
        displayed (overview (constantly {:schedule mixed}) ["r"] {:date "2027-01-04" :rooms ["r"] :level "day"})
        dense (into (sorted-map) (map #(slot % 0) (range 201)))
        limited (period/room-schedule dense interval nil)]
    (is (= ["2"] (mapv :uid (:events mixed))))
    (is (:partial? mixed))
    (is (= ["2"] (mapv :uid (get-in displayed [:schedule :events]))))
    (is (get-in displayed [:schedule :partial?]))
    (is (= 200 (count (:events limited))))
    (is (:partial? limited))
    (is (= unavailable (period/room-schedule nil interval unavailable)))
    (let [host {:lookup (fn [_] {:state (atom {:appointments entries})}) :fence (Object.)}
          service (calendar/service host {} nil (fn []) (constantly start))]
      (with-open [_ (:service service)]
        (is (= [["2027-01-04T00:59:00Z" "2027-01-04T02:00:00Z"]]
               (:gaps ((:gaps service) "r" nil {:from "2027-01-04T00:00Z" :until "2027-01-04T02:00Z" :minutes 30}))))))))
