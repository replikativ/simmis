(ns is.simm.desktop.room-connections
  "Route commands to one room before checking the exact attachment. The
   registry holds provider controls only. Never serialize it to clients."
  (:require [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.slack :as slack]
            [is.simm.desktop.telegram-bridge :as bridge]
            [is.simm.desktop.telegram-connection :as telegram]
            [replikativ.logging :as log])
  (:import [java.util.concurrent ExecutorService]))

(defn- start-reader [host executor external]
  (let [slot (assoc host :external (dissoc external :resume))]
    (:external (if (= "Slack" (:provider external))
                 (slack/start! slot executor)
                 (telegram/start! slot (:resume external))))))

(defn- room-id [external]
  (str (:room external)))

(defn- telegram-bot [external]
  (when (= "Telegram" (:provider external))
    (or (:bot external) (:bot (:resume external))
        (some-> external :polling deref) (:bot @(:state external)))))

(defn- audience-note
  "What an assistant should know about who reads the room."
  [connections room]
  (let [{:keys [managed? state]} (get @connections room)
        {:keys [phase title]} (when managed? @state)]
    (when (= :bound phase)
      (str "The main conversation of this room is also shown in the Telegram group “" title "”. Everybody in that group reads your answer, "
           "also people who are not in this room. Leave out what only the room should see, and say so."))))

(defn start! [{:keys [telegram-stores channels] :as host} ^ExecutorService executor]
  (let [saved (:saved telegram-stores)
        locked (into #{} (comp (filter :locked?) (map room-id)) saved)
        sources (concat channels (remove :locked? saved))
        registry (atom {})
        host (-> host (dissoc :channels :telegram-stores)
                 (assoc :connections registry :audience-note (partial audience-note registry) :locked-rooms locked :connections-stopped (atom false)
                        :new-store (:create telegram-stores) :executor executor))]
    (doseq [ids [(map room-id sources) (keep telegram-bot sources)
                 (map (juxt :workspace :channel) (filter :channel sources))]]
      (when (not= (count ids) (count (set ids)))
        (throw (ex-info "Each connection needs its own room and dedicated bot or Slack channel" {}))))
    (reset! registry (into {} (map (juxt room-id #(start-reader host executor %))) sources))
    ;; One timer per host. An empty slot never takes the admission lock.
    (when (or (:new-store host) (some :worker (vals @registry)))
      (.submit executor ^Runnable
               (fn []
                 (try
                   (loop []
                     (Thread/sleep 2000)
                     (doseq [external (vals @registry)
                             :when (and (:worker external) (not= :empty (:phase @(:state external))))]
                       (try (telegram/sweep! (assoc host :external external))
                            (catch InterruptedException e (throw e))
                            (catch Exception _
                              ;; A failed snapshot write must not stop cleanup for the other rooms.
                              (binding [*out* *err*] (println "Telegram cleanup failed. Check the profile storage.")))))
                     (recur))
                   (catch InterruptedException _ nil)))))
    (when (or (:new-store host) (some :managed? (vals @registry)))
      ;; Apart from the cleanup, since it waits for Telegram.
      (.submit executor ^Runnable
               (fn []
                 (try
                   (loop []
                     (Thread/sleep 2000)
                     (doseq [external (vals @registry)
                             :when (and (:managed? external) (not @(:connections-stopped host)))]
                       (try (bridge/drive! (assoc host :external external))
                            (catch InterruptedException e (throw e))
                            (catch Exception e
                              (log/warn ::stuck "Passing messages between a room and Telegram failed" {:error (class e) :data (:reason (ex-data e))}))))
                     (recur))
                   (catch InterruptedException _ nil)))))
    host))

(defn stop! [{:keys [connections fence connections-stopped]}]
  (let [threads (locking fence
                  (reset! connections-stopped true)
                  (doseq [external (vals @connections)]
                    (when-let [stopping (:stopping external)] (reset! stopping true)))
                  (into [] (keep #(some-> % :worker deref)) (vals @connections)))]
    (doseq [^Thread thread threads] (.interrupt thread))
    (doseq [^Thread thread threads] (.join thread))))

(defn- selected [host room]
  (when (string? room)
    (get @(:connections host) room)))

(defn- ensure-room! [{:keys [organization fence connections new-store locked-rooms executor] :as host} actor room active?]
  (locking fence
    (when-let [id (and (string? room) (parse-uuid room))]
      (let [person (parse-uuid actor)]
        (when (and (= (str id) room) new-store (not (locked-rooms room)) (active?)
                   (org/can? @organization person :manage-people :organization)
                   (try (org/room-audience @organization person id)
                        (catch clojure.lang.ExceptionInfo _ nil)))
          (or (selected host room)
              (let [external (start-reader host executor (assoc (new-store id) :room id))]
                (swap! connections assoc room external)
                external)))))))

(defn change! [host actor {:keys [action room path] :as data} signed-in?]
  (let [active? #(and (not @(:connections-stopped host)) (signed-in?))]
    (if-let [external (if (= action :connect)
                        (ensure-room! host actor room active?)
                        (selected host (:room path)))]
      (let [host (assoc host :external external)]
        (case action
          (:connect :pair :cancel :resume :disconnect :erase :erase-person :take-over :checked :link :unlink)
          ((if (= "Slack" (:provider external)) slack/change! telegram/change!) host actor data active?)
          :attach (source/attach! host actor data active?)
          {:error :invalid}))
      {:error (if (= :connect action) :invalid :denied)})))

(defn settings [{:keys [new-store locked-rooms organization] :as host} actor directory]
  (let [manager? (and new-store (org/can? @organization (parse-uuid actor) :manage-people :organization))]
    (not-empty
     (into {}
           (for [{:keys [id manage-room? personal?]} directory
                 :let [external (selected host id)
                       slot (assoc host :external external)
                       setup? (and manager? manage-room? (not personal?))
                       setting (cond
                                 (= "Slack" (:provider external)) (slack/settings slot actor)
                                 (and setup? (locked-rooms id) (nil? external)) {:phase :locked}
                                 (and (:managed? external) (or setup? (:audience @(:state external))))
                                 (telegram/settings slot actor directory)
                                 (and setup? (nil? external)) (telegram/available host))]
                 :when setting]
             [id setting])))))

(defn prepare! [host actor {:keys [rooms conversations]}]
  (when (and (vector? rooms) (map? conversations))
    (doseq [room (distinct rooms)
            :let [external (selected host room) request (get conversations room)]
            :when (and external (map? request))]
      (source/prepare! (assoc host :external external) actor {:conversation request}))))

(defn projections [host actor {:keys [rooms conversations]}]
  (when (vector? rooms)
    (not-empty
     (into {}
           (for [room (distinct rooms)
                 :let [external (selected host room)]
                 :when external
                 :let [view (source/projection (assoc host :external external) actor
                                                {:rooms [room] :conversation (get conversations room)})]
                 :when (and view (= room (:room view)))]
             [room view])))))

(defn response [host views]
  (when views
    (let [times (for [[room {:keys [expires]}] views :when expires]
                  (max 0 (- expires ((:now (selected host room))))))]
      (cond-> {:rooms (update-vals views #(dissoc % :expires))}
        (seq times) (assoc :remaining-ms (apply min times))))))
