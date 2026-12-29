(ns is.simm.desktop.room-connections
  "Route commands to one room before checking the exact attachment. The
   registry holds provider controls only. Never serialize it to clients."
  (:require [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.slack :as slack]
            [is.simm.desktop.telegram-connection :as telegram]
            [is.simm.desktop.telegram-delivery :as delivery]))

(defn- start-reader [host executor external]
  (:external ((if (= "Slack" (:provider external)) slack/start! telegram/start!)
              (assoc host :external (dissoc external :resume)) executor (:resume external))))

(defn- room-id [external]
  (str (:room external)))

(defn- telegram-bot [external]
  (when (= "Telegram" (:provider external))
    (or (:bot external) (:bot (:resume external))
        (some-> external :polling deref) (:bot @(:state external)))))

(defn start! [{:keys [telegram-stores channels] :as host} executor]
  (let [saved (:saved telegram-stores)
        locked? (boolean (some :locked? saved))
        sources (concat channels (remove :locked? saved))
        registry (atom {})
        host (-> host (dissoc :channels :telegram-stores)
                 (assoc :connections registry :locked? locked?
                        :new-store (:create telegram-stores) :executor executor))]
    (doseq [ids [(map room-id sources) (keep telegram-bot sources)
                 (map (juxt :workspace :channel) (filter :channel sources))]]
      (when (not= (count ids) (count (set ids)))
        (throw (ex-info "Each connection needs its own room and dedicated bot or Slack channel" {}))))
    (reset! registry (into {} (map (juxt room-id #(start-reader host executor %))) sources))
    host))

(defn stop! [host]
  (doseq [external (vals @(:connections host))]
    (when-let [stopping (:stopping external)] (reset! stopping true))))

(defn- selected [host room]
  (when (string? room)
    (get @(:connections host) room)))

(defn- ensure-room! [{:keys [organization fence connections new-store locked? executor] :as host} actor room active?]
  (locking fence
    (when-let [id (and (string? room) (parse-uuid room))]
      (let [person (parse-uuid actor)]
        (when (and (= (str id) room) new-store (not locked?) (active?)
                   (org/can? @organization person :manage-people :organization)
                   (try (org/room-audience @organization person id)
                        (catch clojure.lang.ExceptionInfo _ nil)))
          (or (selected host room)
              (let [external (start-reader host executor (assoc (new-store id) :room id))]
                (swap! connections assoc room external)
                external)))))))

(defn change! [{:keys [fence] :as host} actor {:keys [action room path] :as data} active?]
  (if-let [external (if (= action :connect)
                      (ensure-room! host actor room active?)
                      (selected host (:room path)))]
    (let [host (assoc host :external external)]
      (case action
        (:connect :pair :cancel :resume :disconnect)
        ((if (= "Slack" (:provider external)) slack/change! telegram/change!) host actor data active?)
        (:send :review :edit :discard :suggest :resolve) (delivery/change! host actor data active?)
        :attach (source/attach! host actor data active?)
        (locking fence
          (if (active?) (source/change! host actor data) {:error :denied}))))
    {:error (if (= :connect action) :invalid :denied)}))

(defn settings [{:keys [new-store locked? organization] :as host} actor directory]
  (let [manager? (and new-store (org/can? @organization (parse-uuid actor) :manage-people :organization))]
    (not-empty
     (into {}
           (for [{:keys [id manage-room? personal?]} directory
                 :let [external (selected host id)
                       slot (assoc host :external external)
                       setup? (and manager? manage-room? (not personal?))
                       setting (cond
                                 (= "Slack" (:provider external)) (slack/settings slot actor)
                                 (and setup? locked? (not (:path (some-> external :state deref)))) {:phase :locked}
                                 (and (:managed? external) (or setup? (:audience @(:state external))))
                                 (telegram/settings slot actor directory)
                                 (and setup? (nil? external)) (telegram/available host))]
                 :when setting]
             [id setting])))))

(defn projections [host actor {:keys [rooms] :as data}]
  (when (vector? rooms)
    (not-empty
     (into {}
           (for [room (distinct rooms)
                 :let [external (selected host room)]
                 :when external
                 :let [view (source/projection (assoc host :external external) actor data)]
                 :when (and view (= room (:room view)))]
             [room view])))))

(defn response [host views]
  (when views
    (let [times (for [[room {:keys [expires]}] views :when expires]
                  (max 0 (- expires ((:now (selected host room))))))]
      (cond-> {:rooms (update-vals views #(dissoc % :expires))}
        (seq times) (assoc :remaining-ms (apply min times))))))
