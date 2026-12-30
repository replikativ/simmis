(ns is.simm.desktop.room-calendar
  "Independently shared team calendars. Keep approvals and observations in memory.
   The room reader separately admits each person to the timeline."
  (:require [clojure.string :as str]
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
    (let [start (max (:from interval) (:from snapshot))
          end (min (:until interval) (:until snapshot))
          events (take 201 (filter #(and (< (:from %) end) (> (:until %) start)) (:events snapshot)))]
      {:observed (:observed snapshot)
       :remaining-ms (- max-age-ms (- now (:observed snapshot)))
       :partial? (or (> (count events) 200) (> start (:from interval)) (< end (:until interval)))
       :events (if (< start end) (vec (take 200 events)) [])})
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
                                (map #(assoc % field scope :id (pr-str [scope (:id %)])) (:events view))))
                      (sort-by (juxt :from :id)) (take 201) vec)]
      (if (every? :unavailable? views)
        {:unavailable? true :sources labels}
        (cond-> {:sources labels :events (vec (take 200 events))
                 :partial? (boolean (or (> (count events) 200)
                                        (some #(or (:partial? %) (:unavailable? %)) views)))}
          (seq times) (assoc :remaining-ms (apply min times))
          (seq observed) (assoc :observed (apply min observed)))))))

(defn at-delivery
  "Measure freshness after assembling the entire response. The oldest
   observation sets the deadline, including across sequential room reads."
  [result path now]
  (if-let [observed (:observed (get-in result path))]
    (let [age (- now observed)]
      (if (<= 0 age (dec max-age-ms))
        (assoc-in result (conj path :remaining-ms) (- max-age-ms age))
        {:error :changed}))
    result))

(defn overview
  "The desktop supplies the current directory, never an authority from the
   browser. Read each room through the ordinary calendar operation."
  [read-room allowed {:keys [rooms date level] :or {level "week"}}]
  (if-not (and (vector? rooms) (every? (set allowed) rooms) (= rooms (vec (distinct rooms)))
               (or (nil? date) (and (string? date) (re-matches #"[0-9]{4}-[0-9]{2}-[0-9]{2}" date)))
               (#{"day" "week" "month" "year"} level))
    {:error :invalid}
    (let [interval (try (period/coordinates {:date date :level level})
                        (catch clojure.lang.ExceptionInfo _ nil))]
      (if-not interval
        {:error :invalid}
        (let [parts (mapv (fn [room] [room (read-room {:room room :date (:date interval) :level level})]) rooms)
              entries (fn [field]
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
              schedule (assoc :schedule schedule))))))))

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

(defn- schedule! [^ScheduledExecutorService workers refresh!]
  (.scheduleWithFixedDelay workers ^Runnable refresh! 0 300 TimeUnit/SECONDS))

(defn service
  "The host offers a fixed calendar and disclosure options. The browser can
   approve that offer or stop one specific attachment. No URLs or tokens cross."
  [{:keys [fence organization account-offers external-accounts] :as host}
   selections from-file wake! now]
  (doseq [[room sources] selections]
    (check (and (map? sources) (seq sources)))
    (doseq [[label selection] sources]
      (check (and (string? label) (not (str/blank? label)) (<= (count label) 80)
                  (not (re-find #"[\p{Cntrl}]" label))))
      (validate! account-offers [room selection])))
  (let [paths (fn [room] (map #(vector room %) (sort (keys (get selections room)))))
        states (atom {})
        stopped (atom false)
        workers (Executors/newScheduledThreadPool 2)]
    (letfn [(clear! [path]
              (when-let [^ScheduledFuture task (get-in @states [path :task])]
                (.cancel task false))
              (swap! states dissoc path))
            (basis [[room _ :as path]]
              (when-let [{:keys [person] :as connection} (:connection (get-in selections path))]
                (when-let [readers (audience @organization person room)]
                  (let [target (assoc connection :permission :calendar-read)]
                    (when-let [grant ((:current external-accounts) target)]
                      {:audience readers :target (assoc target :subject (:subject grant))
                       :revision (:revision grant)})))))
            ;; All state access holds the host fence, including delivery after encoding.
            (current [path]
              (when-let [{:keys [approval] :as state} (get @states path)]
                (if (and (not @stopped) (or (nil? approval) (= approval (basis path))))
                  state
                  (do (clear! path) nil))))
            (refresh! [path id]
              (let [allowed? #(locking fence (= id (:id (current path))))
                    selection (get-in selections path)]
                (when-let [state (locking fence (when (allowed?) (current path)))]
                  (let [start (now)
                        snapshot (try
                                   (if-let [{:keys [target revision]} (:approval state)]
                                     (let [observe ((:transport external-accounts) target revision allowed?)]
                                       (observe (dissoc selection :connection) start))
                                     (from-file selection start))
                                   (catch Exception _ nil))]
                    (locking fence
                      (when (allowed?)
                        (swap! states assoc-in [path :snapshot] snapshot)
                        (wake!)))))))
            (start! [path approval]
              (let [id (str (random-uuid))
                    task (schedule! workers #(refresh! path id))]
                (swap! states assoc path {:id id :approval approval :task task})
                (wake!)
                {:changed true}))
            (settings [actor]
              (locking fence
                (not-empty
                  (group-by :room
                    (for [room (keys selections)
                          [_ label :as path] (paths room)
                          :let [{:keys [connection] :as selection} (get-in selections path)]
                          :when (and connection (= actor (:person connection)) (audience @organization actor room))
                          :let [state (current path)]]
                      (merge {:room room :label label}
                             (select-keys selection [:calendar :room-calls? :titles?])
                             (select-keys connection [:address :provider])
                             (select-keys (basis path) [:revision])
                             (when-not (contains? (:reviewers host) actor) {:needs-terminal? true})
                             (when state {:sharing (:id state) :observed (get-in state [:snapshot :observed])})))))))
            (prepare [actor live? [room label :as path] revision]
              (let [{:keys [connection] :as selection} (get-in selections path)
                    approval (basis path)]
                (when (and (not @stopped) (live?) (= actor (:person connection))
                           revision (= revision (:revision approval)) (not (current path)))
                  {:approval approval
                   :display (merge (select-keys selection [:calendar :room-calls? :titles?])
                                   (select-keys connection [:address :provider])
                                   {:action "team-calendar-v1" :room-id room :label label
                                    :room (org/title @organization (parse-uuid room))
                                    :readers (org/room-people @organization (parse-uuid room))})})))
            (change! [actor live? {:keys [room label revision stop] :as data}]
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
                                  #(start! path (:approval %)))
                  :else {:error :invalid})))
            (visible [path]
              (when-let [{:keys [id snapshot]} (current path)]
                [id (when (fresh? snapshot (now)) snapshot)]))]
      (locking fence
        (doseq [room (keys selections) path (paths room) :when (:token-file (get-in selections path))]
          (start! path nil)))
      {:settings settings :change! change!
       :version (fn [room] (locking fence (mapv visible (paths room))))
       :events (fn [room interval]
                 (locking fence
                   (let [at (now)]
                     (combine :calendar-label
                              (for [[_ label :as path] (paths room)
                                    :let [state (current path)] :when state]
                                [label (project (:snapshot state) interval at)])))))
       :service (reify java.io.Closeable
                  (close [_]
                    (locking fence
                      (reset! stopped true)
                      (reset! states {}))
                    (.shutdownNow workers)))})))
