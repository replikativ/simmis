(ns is.simm.desktop.room-calendar
  "One team calendar per room. Keep approvals and observations in memory.
   The room reader separately admits each person to the timeline."
  (:require [clojure.string :as str]
            [is.simm.desktop.external-accounts :as external]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review])
  (:import [java.util.concurrent Executors ScheduledExecutorService ScheduledFuture TimeUnit]))

(def ^:private max-age-ms 600000)

(defn- fresh? [snapshot now]
  (and (:observed snapshot) (<= 0 (- now (:observed snapshot)) max-age-ms)))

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
  (run! (partial validate! account-offers) selections)
  (let [states (atom {})
        stopped (atom false)
        workers (Executors/newScheduledThreadPool 2)]
    (letfn [(clear! [room]
              (when-let [^ScheduledFuture task (get-in @states [room :task])]
                (.cancel task false))
              (swap! states dissoc room))
            (basis [room]
              (when-let [{:keys [person] :as connection} (:connection (get selections room))]
                (when-let [readers (audience @organization person room)]
                  (let [target (assoc connection :permission :calendar-read)]
                    (when-let [grant ((:current external-accounts) target)]
                      {:audience readers :target (assoc target :subject (:subject grant))
                       :revision (:revision grant)})))))
            ;; All state access holds the host fence, including delivery after encoding.
            (current [room]
              (when-let [{:keys [approval] :as state} (get @states room)]
                (if (and (not @stopped) (or (nil? approval) (= approval (basis room))))
                  state
                  (do (clear! room) nil))))
            (refresh! [room id]
              (let [allowed? #(locking fence (= id (:id (current room))))
                    selection (get selections room)]
                (when-let [state (locking fence (when (allowed?) (current room)))]
                  (let [start (now)
                        snapshot (try
                                   (if-let [{:keys [target revision]} (:approval state)]
                                     (let [observe ((:transport external-accounts) target revision allowed?)]
                                       (observe (dissoc selection :connection) start))
                                     (from-file selection start))
                                   (catch Exception _ nil))]
                    (locking fence
                      (when (allowed?)
                        (swap! states assoc-in [room :snapshot] snapshot)
                        (wake!)))))))
            (start! [room approval]
              (let [id (str (random-uuid))
                    task (schedule! workers #(refresh! room id))]
                (swap! states assoc room {:id id :approval approval :task task})
                (wake!)
                {:changed true}))
            (settings [actor]
              (locking fence
                (not-empty
                 (into {}
                   (for [[room {:keys [connection] :as selection}] selections
                         :when (and (= actor (:person connection)) (audience @organization actor room))
                         :let [state (current room)]]
                     [room (merge (select-keys selection [:calendar :room-calls? :titles?])
                                  (select-keys connection [:address :provider])
                                  (select-keys (basis room) [:revision])
                                  (when-not (contains? (:reviewers host) actor) {:needs-terminal? true})
                                  (when state {:sharing (:id state) :observed (get-in state [:snapshot :observed])}))])))))
            (prepare [actor live? room revision]
              (let [{:keys [connection] :as selection} (get selections room)
                    approval (basis room)]
                (when (and (not @stopped) (live?) (= actor (:person connection))
                           revision (= revision (:revision approval)) (not (current room)))
                  {:approval approval
                   :display (merge (select-keys selection [:calendar :room-calls? :titles?])
                                   (select-keys connection [:address :provider])
                                   {:action "team-calendar-v1" :room-id room
                                    :room (org/title @organization (parse-uuid room))
                                    :readers (org/room-people @organization (parse-uuid room))})})))
            (change! [actor live? {:keys [room revision stop] :as data}]
              (cond
                (and stop (= #{:room :stop} (set (keys data))))
                (locking fence
                  (if (and (live?) (= actor (get-in selections [room :connection :person]))
                           (= stop (:id (current room))))
                    (do (clear! room) (wake!) {:changed true})
                    {:error :changed}))
                (= #{:room :revision} (set (keys data)))
                (review/decide! host actor #(prepare actor live? room revision)
                                #(start! room (:approval %)))
                :else {:error :invalid}))
            (visible [room]
              (when-let [{:keys [id snapshot]} (current room)]
                [id (when (fresh? snapshot (now)) snapshot)]))]
      (locking fence
        (doseq [[room {:keys [token-file]}] selections :when token-file]
          (start! room nil)))
      {:settings settings :change! change!
       :version (fn [room] (locking fence (visible room)))
       :events (fn [room interval]
                 (locking fence
                   (when-let [state (current room)]
                     (project (:snapshot state) interval (now)))))
       :service (reify java.io.Closeable
                  (close [_]
                    (locking fence
                      (reset! stopped true)
                      (reset! states {}))
                    (.shutdownNow workers)))})))
