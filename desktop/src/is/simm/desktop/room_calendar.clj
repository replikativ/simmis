(ns is.simm.desktop.room-calendar
  "Independently shared team calendars. Keep approvals and observations in memory.
   The room reader separately admits each person to the timeline."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.external-accounts :as external]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review])
  (:import [java.util.concurrent Executors ScheduledExecutorService ScheduledFuture TimeUnit]))

(def ^:private max-age-ms 600000)

(defn- fresh? [snapshot now]
  (and (:observed snapshot) (<= 0 (- now (:observed snapshot)) (dec max-age-ms))))

(defn project [snapshot interval now]
  (if (fresh? snapshot now)
    (let [{:keys [from until civil-from civil-until]} interval
          day-start (or civil-from from) day-end (or civil-until until)
          visible? (fn [event]
                     (let [date? (:all-day? event)]
                       (< (max (:from snapshot) (:from event) (if date? day-start from))
                          (min (:until snapshot) (:until event) (if date? day-end until)))))
          events (take 201 (filter visible? (:events snapshot)))]
      {:observed (:observed snapshot)
       :remaining-ms (- max-age-ms (- now (:observed snapshot)))
       :partial? (or (> (count events) 200) (< (min from day-start) (:from snapshot))
                     (> (max until day-end) (:until snapshot)))
       :events (vec (take 200 events))})
    {:unavailable? true}))

(defn combine
  "Combine authorized projections. Scope identity, occurrence keys and expiry
   travel together. A failed source never makes the rest appear complete."
  [field sources]
  (when (seq sources)
    (let [views (map second sources)
          labels (vec (mapcat (fn [[scope view]]
                                (if (= field :room)
                                  (map #(assoc % :room scope) (:sources view))
                                  [(assoc (select-keys view [:partial? :unavailable?]) field scope)]))
                              sources))
          times (keep :remaining-ms views)
          observed (keep :observed views)
          events (->> sources
                      (mapcat (fn [[scope view]]
                                (map #(assoc % field scope :id (pr-str [(or (:source-key view) scope) (:id %)])) (:events view))))
                      (sort-by (juxt :from :id)) (take 201) vec)]
      (if (every? :unavailable? views)
        {:unavailable? true :sources labels}
        (cond-> {:sources labels :events (vec (take 200 events))
                 :partial? (boolean (or (> (count events) 200)
                                        (some #(or (:partial? %) (:unavailable? %)) views)))}
          (seq times) (assoc :remaining-ms (apply min times))
          (seq observed) (assoc :observed (apply min observed)))))))

(defn named-schedule [room sources]
  ;; Derive the UID before combining rooms. Never put provider IDs, account
  ;; addresses or visible labels into an exported identifier.
  (let [schedule (combine :calendar-label sources)]
    (if (seq (:events schedule))
      (update schedule :events
              #(mapv (fn [event] (assoc event :uid (str (hasch/uuid [room (:id event)])))) %))
      schedule)))

(defn expired? [schedule now]
  (and (:observed schedule) (not (fresh? schedule now))))

(defn at-delivery
  "Measure freshness after assembling the entire response. The oldest
   observation sets the deadline, including across sequential room reads."
  [result path now]
  (if-let [observed (:observed (get-in result path))]
    (let [age (- now observed)]
      (if (fresh? (get-in result path) now)
        (assoc-in result (conj path :remaining-ms) (- max-age-ms age))
        {:error :changed}))
    result))

(defn- merge-rooms [interval parts]
  (let [entries (fn [field]
                  (->> parts (mapcat (fn [[room part]] (map #(assoc % :room room) (field part))))
                       (sort-by (juxt :time :room :id)) (take 31) vec))
        rows (entries :rows)
        planned (entries :planned)
        schedule (combine :room (keep (fn [[room part]] (when-let [v (:schedule part)] [room v])) parts))]
    (if (some (comp :error second) parts)
      {:error :unavailable}
      (cond-> (assoc interval :rows (vec (take 30 rows)) :planned (vec (take 30 planned)))
        (or (> (count rows) 30) (> (count planned) 30) (some (comp :after second) parts))
        (assoc :more? true)
        schedule (assoc :schedule schedule)))))

(defn capture-overview
  "Validate the entire selection before reading any room. Capture through
   the ordinary calendar operation, then render and merge outside admission."
  [read-room allowed {:keys [rooms date level zone] :or {level "week" zone "UTC"}}]
  (let [interval (when (and (vector? rooms) (every? (set allowed) rooms) (= rooms (vec (distinct rooms)))
                            (or (nil? date) (and (string? date) (re-matches #"[0-9]{4}-[0-9]{2}-[0-9]{2}" date)))
                            (#{"day" "week" "month" "year"} level))
                   (try (period/coordinates {:date date :level level :zone zone})
                        (catch clojure.lang.ExceptionInfo _ nil)))]
    (if interval
      (let [parts (mapv (fn [room] [room (read-room {:room room :date (:date interval) :level level :zone zone})]) rooms)]
        (fn [render] (merge-rooms interval (mapv (fn [[room part]] [room (render part)]) parts))))
      (constantly {:error :invalid}))))

(defn- check [ok]
  (when-not ok (throw (ex-info "Invalid room calendar" {}))))

(defn- validate! [offers [room {:keys [connection calendar token-file titles? room-calls?] :as selection}]]
  (check (and (string? room) (= room (str (parse-uuid room)))
              (string? calendar) (not (str/blank? calendar)) (not= calendar "primary")
              (every? #(or (nil? %) (boolean? %)) [titles? room-calls?])
              (every? #{:calendar :titles? :room-calls? :token-file :connection} (keys selection))
              (not= (contains? selection :connection) (contains? selection :token-file))))
  (if (contains? selection :connection)
    (let [fields [:person :provider :address]
          offer (some #(when (and (= :calendar-read (:permission %))
                                  (:accepts-calendar? %))
                         (if-let [for-address (:for-address %)]
                           (for-address (:address connection)) %))
                      (external/offers-for offers (:person connection)))]
      (check (= connection (select-keys offer fields)))
      (check (and (:accepts-calendar? offer) ((:accepts-calendar? offer) calendar))))
    (check (and (string? token-file) (.isAbsolute (java.io.File. token-file))))))

(defn- audience [db owner room]
  (try (org/room-audience db (parse-uuid owner) (parse-uuid room) :members)
       (catch clojure.lang.ExceptionInfo _ nil)))

(defn- member-version [db actor room]
  (let [person (parse-uuid actor)
        target (when (string? room) (parse-uuid room))]
    (when (and target (= room (str target)) (not= target (org/home db person))
               (org/can? db person :read [:room target]))
      (org/room-version db person target))))

(defn- room-grant [db actor state room]
  ;; Losing access ends a grant even if the person is later added again.
  (when-let [{:keys [id version]} (get-in state [:gap-rooms room])]
    (when (= version (member-version db actor room)) id)))

(defn- room-grants [db actor state]
  (into {} (keep (fn [room] (when-let [id (room-grant db actor state room)] [room id])))
        (keys (:gap-rooms state))))

(defn- schedule! [^ScheduledExecutorService workers refresh!]
  (.scheduleWithFixedDelay workers ^Runnable refresh! 0 300 TimeUnit/SECONDS))

(defn service
  "Team calendars come from host offers. Personal calendars come from verified
   accounts, always in the account owner's home. Both use the same refresh,
   expiry and revocation checks. Only the owner's desktop can read a private source."
  [{:keys [fence organization account-offers external-accounts] :as host}
   selections from-file wake! now]
  (doseq [[room sources] selections]
    (check (and (map? sources) (seq sources)))
    (doseq [[label selection] sources]
      (check (and (string? label) (not (str/blank? label)) (<= (count label) 80)
                  (not (re-find #"[\p{Cntrl}]" label))))
      (validate! account-offers [room selection])))
  (let [team-paths (fn [room] (map #(vector room %) (sort (keys (get selections room)))))
        states (atom {})
        stopped (atom false)
        workers (Executors/newScheduledThreadPool 2)]
    (letfn [(personal [actor]
              (when-let [accounts (:personal-calendars external-accounts)]
                (when-let [choices (seq (accounts actor))]
                  (let [room (str (org/home @organization (parse-uuid actor)))]
                    (for [{:keys [account connection] :as choice} choices]
                      [[room [actor account]] (assoc choice :private? true :titles? true
                                                     :label (:address connection))])))))
            (paths [room]
              (concat (team-paths room)
                      (for [k (keys (get @states room)) :when (vector? k)] [room k])))
            (notify! [[_ key]]
              (if (vector? key) ((:wake! host) (first key)) (wake!)))
            (clear! [path]
              (when-let [^ScheduledFuture task (get-in @states (conj path :task))]
                (.cancel task false))
              (swap! states update (first path) dissoc (second path))
              (when (empty? (get @states (first path))) (swap! states dissoc (first path))))
            (basis [[room _] {:keys [connection private?]}]
              (when-let [person (:person connection)]
                (when-let [readers (if private?
                                     (when (= room (str (org/home @organization (parse-uuid person))))
                                       {:owner person :home room})
                                     (audience @organization person room))]
                  (let [target (assoc connection :permission :calendar-read)]
                    (when-let [grant ((:current external-accounts) target)]
                      {:audience readers :target (assoc target :subject (:subject grant))
                       :revision (:revision grant)})))))
            ;; All state access holds the host fence, including delivery after encoding.
            (current [path]
              (when-let [{:keys [approval] :as state} (get-in @states path)]
                (if (and (not @stopped) (or (nil? approval) (= approval (basis path (:selection state)))))
                  state
                  (do (clear! path) nil))))
            (relabel [selection title]
              (assoc selection :name title :label (str title " · " (get-in selection [:connection :address]))))
            (refresh! [path id]
              (let [allowed? #(locking fence (= id (:id (current path))))]
                (when-let [state (locking fence (when (allowed?) (current path)))]
                  (let [start (now)
                        selection (:selection state)
                        snapshot (try
                                   (if-let [{:keys [target revision]} (:approval state)]
                                     (let [observe ((:transport external-accounts) target revision allowed?)]
                                       (observe (select-keys selection [:calendar :private? :titles? :room-calls?]) start))
                                     (from-file selection start))
                                   (catch Exception _ nil))]
                    (locking fence
                      (when (allowed?)
                        (swap! states update-in path
                               (fn [state]
                                 (cond-> (assoc state :snapshot snapshot)
                                   (and (:source-key selection) (:calendar-name snapshot))
                                   (update :selection relabel (:calendar-name snapshot)))))
                        (notify! path)))))))
            (start! [path approval selection]
              (let [id (str (random-uuid))
                    task (schedule! workers #(refresh! path id))]
                (swap! states assoc-in path {:id id :approval approval :selection selection :task task})
                (notify! path)
                {:changed true}))
            (additional [room actor account]
              (for [[_ k :as path] (paths room)
                    :when (and (vector? k) (= [actor account] (take 2 k)) (nth k 2 nil))
                    :let [state (current path)] :when state]
                state))
            (settings [actor]
              (locking fence
                (not-empty
                  (group-by :room
                    (concat
                      (for [[[room _ :as path] {:keys [account revision connection label calendar-list?]}] (personal actor)
                            :let [state (current path)]]
                        (merge {:room room :account account :revision revision :label label
                                :password? (not (contains? (:reviewers host) actor))}
                               (when calendar-list?
                                 {:calendar-list? true
                                  :additional (mapv (fn [{:keys [selection id snapshot gap-grant] :as extra}]
                                                      (assoc (select-keys selection [:choice :source-key :name])
                                                             :sharing id :observed (:observed snapshot) :gap-grant gap-grant
                                                             :gap-rooms (room-grants @organization actor extra)))
                                                    (additional room actor account))})
                               (select-keys connection [:address :provider])
                               (when state {:sharing (:id state) :gap-grant (:gap-grant state)
                                            :gap-rooms (room-grants @organization actor state)
                                            :observed (get-in state [:snapshot :observed])})))
                      (for [room (keys selections)
                            [_ label :as path] (team-paths room)
                            :let [{:keys [connection] :as selection} (get-in selections path)]
                            :when (and connection (= actor (:person connection)) (audience @organization actor room))
                            :let [state (current path)]]
                        (merge {:room room :label label}
                               (select-keys selection [:calendar :room-calls? :titles?])
                               (select-keys connection [:address :provider])
                               (select-keys (basis path selection) [:revision])
                               (when-not (contains? (:reviewers host) actor) {:needs-terminal? true})
                               (when state {:sharing (:id state) :observed (get-in state [:snapshot :observed])}))))))))
            (prepare [actor live? [room label :as path] revision]
              (let [{:keys [connection] :as selection} (get-in selections path)
                    approval (basis path selection)]
                (when (and (not @stopped) (live?) (= actor (:person connection))
                           revision (= revision (:revision approval)) (not (current path)))
                  {:approval approval
                   :display (merge (select-keys selection [:calendar :room-calls? :titles?])
                                   (select-keys connection [:address :provider])
                                   {:action "team-calendar-v1" :room-id room :label label
                                    :room (org/title @organization (parse-uuid room))
                                    :readers (org/room-people @organization (parse-uuid room))})})))
            (discover [actor live? {:keys [room account revision]}]
              ;; Only a verified connection in this person's home can list.
              ;; Resolve again on selection. Keep provider IDs on the server.
              (let [path [room [actor account]]
                    deadline (+ (now) 120000)
                    approved (fn []
                               (locking fence
                                 (when (and revision (< (now) deadline) (live?) (not @stopped))
                                   (let [item (get (into {} (personal actor)) path)]
                                     (when (and (:calendar-list? item) (= revision (:revision item)))
                                       (basis path item))))))
                    plan (approved)]
                (when plan
                  (let [allowed? #(= plan (approved))
                        list! ((:transport external-accounts) (:target plan) revision allowed?)
                        rows (list!)]
                    (when (allowed?)
                      (mapv (fn [{:keys [calendar name]}]
                              (let [key (str (hasch/uuid [account calendar]))]
                                {:calendar calendar :source-key key
                                 :choice (str (hasch/uuid [revision key name]))
                                 :name name}))
                            rows))))))
            (enable! [actor live? {:keys [room account revision confirm]} option]
              (let [primary [room [actor account]]
                    path (if option [room [actor account (:choice option)]] primary)
                    prepare! (fn []
                               (when-let [base (get (into {} (personal actor)) primary)]
                                 (let [selection (if option
                                                   (relabel (merge base option) (:name option))
                                                   base)
                                       approval (basis path selection)]
                                   (when (and (live?) (not @stopped) revision
                                              (= revision (:revision selection) (:revision approval))
                                              (not (current path))
                                              (or (nil? option)
                                                  (not-any? #(= (:calendar option) (get-in % [:selection :calendar]))
                                                            (additional room actor account))))
                                     {:selection selection :approval approval
                                      :display (assoc (select-keys (:connection selection) [:address :provider])
                                                      :action "personal-calendar-v1" :room-id room
                                                      :calendar (:calendar selection) :label (:label selection))}))))]
                (review/personal! host actor confirm prepare! #(start! path (:approval %) (:selection %)))))
            (allow-gaps! [actor live? path sharing target confirm]
              (review/personal! host actor confirm
                (fn []
                  (when-let [{:keys [id selection approval gap-grant] :as state} (current path)]
                    (let [db @organization
                          version (when target (member-version db actor target))]
                      (when (and (live?) (:private? selection) (= id sharing)
                                 (if target
                                   (and version (not (room-grant db actor state target)))
                                   (nil? gap-grant)))
                        {:sharing id :approval approval :version version
                         :display (merge (select-keys (:connection selection) [:address :provider])
                                         (select-keys selection [:calendar :label])
                                         (if target
                                           {:action "group-gaps-v1" :room-id target
                                            :room (org/title db (parse-uuid target))}
                                           {:action "personal-gaps-v1" :room-id (first path)}))}))))
                (fn [{:keys [version]}]
                  (let [id (str (random-uuid))]
                    (if target
                      (swap! states assoc-in (into path [:gap-rooms target]) {:id id :version version})
                      (swap! states assoc-in (conj path :gap-grant) id)))
                  (notify! path)
                  {:changed true})))
            (personal-change! [actor live? {:keys [room account choice stop discover? allow-gaps stop-gaps target] :as data}]
              (let [fields (set (keys (dissoc data :confirm)))
                    gap-fields (cond-> #{:room :account} choice (conj :choice) (string? target) (conj :target))
                    path [room (cond-> [actor account] choice (conj choice))]]
                (cond
                  (and (string? allow-gaps) (= (conj gap-fields :allow-gaps) fields))
                  (allow-gaps! actor live? path allow-gaps target (:confirm data))
                  (and (string? stop-gaps) (= (conj gap-fields :stop-gaps) (set (keys data))))
                  (locking fence
                    (let [state (current path)]
                      (if (and (live?) (= stop-gaps (if target (get-in state [:gap-rooms target :id]) (:gap-grant state))))
                        (do (if target
                              (swap! states update-in (conj path :gap-rooms) dissoc target)
                              (swap! states update-in path dissoc :gap-grant))
                            (notify! path)
                            {:changed true})
                        {:error :changed})))
                  (and stop (= (cond-> #{:room :account :stop} choice (conj :choice)) (set (keys data))))
                  (locking fence
                    (if (and (live?) (= stop (:id (current path))))
                      (do (clear! path) (notify! path) {:changed true})
                      {:error :changed}))
                  (= #{:room :account :revision} fields)
                  (enable! actor live? data nil)
                  (or (and (true? discover?) (= #{:room :account :revision :discover?} (set (keys data))))
                      (and (string? choice) (= #{:room :account :revision :choice} fields)))
                  (if-let [options (try (discover actor live? data) (catch Exception _ nil))]
                    (if discover?
                      {:choices (mapv #(select-keys % [:choice :source-key :name]) options)}
                      (if-let [option (some #(when (= choice (:choice %)) %) options)]
                        (enable! actor live? data option)
                        {:error :changed}))
                    {:error :unavailable})
                  :else {:error :invalid})))
            (team-change! [actor live? {:keys [room label revision stop] :as data}]
              (let [path [room label]]
                (cond
                  (and stop (= #{:room :label :stop} (set (keys data))))
                  (locking fence
                    (if (and (live?) (= actor (get-in selections [room label :connection :person]))
                             (= stop (:id (current path))))
                      (do (clear! path) (wake!) {:changed true})
                      {:error :changed}))
                  (= #{:room :label :revision} (set (keys data)))
                  (review/decide! host actor #(prepare actor live? path revision)
                                  #(start! path (:approval %) (get-in selections path)))
                  :else {:error :invalid})))
            (events [actor room interval]
              (locking fence
                (let [at (now)]
                  (named-schedule room
                    (for [[_ key :as path] (paths room)
                          :when (or (string? key) (= actor (first key)))
                          :let [state (current path)] :when state]
                      [(if (string? key) key (get-in state [:selection :label]))
                       (cond-> (project (:snapshot state) interval at)
                         (get-in state [:selection :source-key])
                         (assoc :source-key (get-in state [:selection :source-key])))])))))
            (private-sources [actor target interval at]
              ;; Only time ranges enter the common projection. Never mix
              ;; a person's own permission with a grant for a shared room.
              (let [home (str (org/home @organization (parse-uuid actor)))]
                (for [[_ k :as path] (paths home)
                      :when (and (vector? k) (= actor (first k)))
                      :let [state (current path)]
                      :when (if target (room-grant @organization actor state target) (:gap-grant state))]
                  [(:id state) (update (project (:snapshot state) interval at) :events
                                       #(mapv (fn [event] (select-keys event [:from :until :all-day?])) %))])))
            (personal-times [actor room interval]
              (when (= room (str (org/home @organization (parse-uuid actor))))
                (combine :calendar-label (private-sources actor nil interval (now)))))
            (group-times [actor room handles interval]
              (let [db @organization]
                (when (member-version db actor room)
                  (let [members (into {} (map (fn [{:keys [id handle]}] [(str "@" handle) (str id)]))
                                      (org/room-people db (parse-uuid room)))
                        people (into [actor] (map members) handles)
                        at (now)]
                    (when (and (seq handles) (every? some? people) (apply distinct? people))
                      (let [sources (mapv #(private-sources % room interval at) people)]
                        (when (every? seq sources)
                          (combine :calendar-label (apply concat sources)))))))))
            (visible [path]
              (when-let [{:keys [id snapshot]} (current path)]
                [id (when (fresh? snapshot (now)) snapshot)]))]
      (locking fence
        (doseq [room (keys selections) path (team-paths room) :when (:token-file (get-in selections path))]
          (start! path nil (get-in selections path))))
      {:settings settings
       :change! (fn [actor live? data]
                  (if (contains? data :account)
                    (personal-change! actor live? data)
                    (team-change! actor live? data)))
       :version (fn [room] (locking fence (into [] (keep visible) (paths room))))
       :events (partial events nil)
       :gaps (fn [room person request]
               (locking fence
                 (let [read (cond
                              (:with request) (partial group-times person room (:with request))
                              person (partial personal-times person room)
                              :else (fn [interval]
                                      (let [external (events nil room interval)
                                            entries (when-let [lookup (:lookup host)] (some-> (lookup room) :state deref :appointments))]
                                        (period/room-schedule entries interval
                                          (or external (when (seq entries) {:observed (now)}))))))
                       result (period/calendar-gaps request read #(fresh? % (now)))]
                   (if (and person (> (count (:gaps result)) 5))
                     (assoc result :gaps (vec (take 5 (:gaps result))) :more? true)
                     result))))
       :desktop-events events
       :service (reify java.io.Closeable
                  (close [_]
                    (locking fence
                      (reset! stopped true)
                      (reset! states {}))
                    (.shutdownNow workers)))})))
