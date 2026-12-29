(ns is.simm.desktop.conversation-source
  "A controlled external conversation. The organization retains only an opaque
   attachment. The host holds one bounded rehearsal and no delivery adapter."
  (:require [clojure.string :as str]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review]))

(def modes #{:separate :interleaved :mirror})
(def capacity 100)

(defn- fresh? [{:keys [now expires]}] (< (now) expires))

(defn- offer [{:keys [organization external]} person]
  (when (and external (fresh? external))
    (let [{:keys [phase audience version]} @(:state external)
          room (:room audience)
          db @organization]
      (when (and (= :matched phase) (= person (:owner audience))
                 (= audience (try (org/room-audience db person room)
                                  (catch clojure.lang.ExceptionInfo _ nil))))
        (merge (select-keys external [:provider :title :handle :expires])
               {:room (str room) :version version :offer? true
                :readers (mapv :name (org/room-people db room))})))))

(defn attach!
  "The provider has matched the owner's challenge. Review the actual group,
   room, readers and initial display, then consume that match under the fence."
  [{:keys [organization external notify!] :as host} actor {:keys [path mode] :as data} active?]
  (let [{:keys [state provider title handle expires]} external
        owner (parse-uuid actor)
        prepare (fn []
                  (when (and (active?) (modes mode) (= #{:action :path :mode} (set (keys data))))
                    (when-let [pending (offer host owner)]
                      (when (= path (select-keys pending [:room :version]))
                        (let [db @organization
                              room (parse-uuid (:room path))]
                          {:match @state
                           :display {:action "conversation-rehearsal" :provider provider :group title :bot handle
                                     :room (org/title db room) :room-id (str room) :mode mode :expires expires
                                     :readers (org/room-people db room) :simulation true}})))))]
    (review/decide! host actor prepare
      (fn [{{:keys [audience floor]} :match}]
        (let [room (:room audience)
              memory (random-uuid)]
          (org/change! organization owner {:op :attach-conversation :room room :command memory})
          (let [generation (:generation (org/conversation-path @organization owner memory audience))
                path {:memory (str memory) :room (str room) :generation generation}]
            (reset! state {:phase :bound :audience audience :path path :floor floor :mode mode
                           :version (str (random-uuid)) :rows [] :seen #{} :commands {}})
            (notify!)
            path))))))

(defn admitted
  "Check the reviewed roster and this exact attachment, including for intake."
  [{:keys [external organization]} person]
  (when (and external person (fresh? external))
    (let [{:keys [phase path audience] :as binding} @(:state external)]
      (when (and (= :bound phase)
                 (try
                   (= (:generation path)
                      (:generation (org/conversation-path @organization person (parse-uuid (:memory path)) audience)))
                   (catch clojure.lang.ExceptionInfo _ false)))
        binding))))

(defn withdraw! [{:keys [external fence notify!]}]
  (locking fence
    (reset! (:state external) {:phase :closed})
    (notify!)))

(defn- visible-rows [rows]
  (let [ids (into {} (keep #(when (:remote %) [(:remote %) (:id %)])) rows)]
    (mapv (fn [row]
            (let [reply (or (:reply row) (ids (:parent row)))]
              (cond-> (select-keys row [:id :author :text :time :edited? :simulated? :topic])
                reply (assoc :reply reply))))
          rows)))

(defn projection
  "Part of the final response check. Never put the source in a room workspace."
  [{:keys [external] :as host} actor {:keys [rooms]}]
  (when (and external (vector? rooms))
    (let [person (parse-uuid actor)]
      (if-let [pending (offer host person)]
        (when (some #{(:room pending)} rooms) pending)
        (when-let [{:keys [path audience rows version mode]} (admitted host person)]
          (when (some #{(:room path)} rooms)
            (merge path (select-keys external [:provider :title :handle :expires])
                   {:mode mode :version version :owner? (= person (:owner audience))
                    :full? (>= (count rows) capacity) :messages (visible-rows rows)})))))))

(defn- simulate! [{:keys [external organization notify!]} actor {:keys [rows commands] :as binding}
                  {:keys [text command reply] :as data}]
  (let [previous (get commands command)
        target (when reply (some #(when (= reply (:id %)) %) rows))
        envelope {:actor actor :reply reply :text text}]
    (cond
      (not (and (= :mirror (:mode binding))
                (org/can? @organization (parse-uuid actor) :contribute [:room (:room (:audience binding))])))
      {:error :denied}
      (not (and (= #{:action :path :text :reply :command} (set (keys data)))
                (string? command) (= command (str (parse-uuid command)))
                (string? text) (<= (count text) 4096) (not (str/blank? text))
                (or (nil? reply) target))) {:error :invalid}
      previous (if (= envelope (:envelope previous)) (:receipt previous) {:error :conflict})
      (>= (count rows) capacity) {:error :limit}
      :else
      (let [id (str (random-uuid))
            receipt {:simulated id}
            row {:id id :author (org/person-name organization actor) :text text
                 :time ((:now external)) :simulated? true :reply reply :topic (:topic target)}]
        (swap! (:state external)
               #(-> % (update :rows conj row)
                    (assoc-in [:commands command] {:envelope envelope :receipt receipt})))
        (notify!)
        receipt))))

(defn change!
  "Display affects the room, never provider authority. An old tab cannot
   submit to a replacement attachment or after a round trip through another mode."
  [{:keys [external notify! fence] :as host} actor {:keys [action path mode] :as data}]
  (locking fence
    (let [person (parse-uuid actor)
          binding (admitted host person)]
      (if-not (and binding (= path (assoc (:path binding) :version (:version binding))))
        {:error :denied}
        (case action
          :display
          (if (and (= person (get-in binding [:audience :owner])) (modes mode)
                   (= #{:action :path :mode} (set (keys data))))
            (do (swap! (:state external) assoc :mode mode :version (str (random-uuid)))
                (notify!)
                {:changed true})
            {:error :denied})
          :simulate (simulate! host actor binding data)
          {:error :invalid})))))
