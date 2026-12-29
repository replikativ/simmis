(ns is.simm.desktop.conversation-source
  "A controlled external conversation. The organization retains only an opaque
   attachment. The host holds one bounded view and no delivery adapter."
  (:require [clojure.string :as str]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review]))

(def modes #{:separate :interleaved :mirror})
(def capacity 100)

(defn current?
  "A reviewed room audience cannot survive a change and restoration."
  [{:keys [organization external]} {:keys [audience active? until expires]}]
  (and external audience
       (< ((:now external)) (or until expires (:expires external)))
       (or (nil? active?) (active?))
       (try (= audience (org/room-audience @organization (:owner audience) (:room audience)))
            (catch clojure.lang.ExceptionInfo _ false))))

(defn- details [external state]
  (merge (select-keys external [:provider :title :handle :expires :live?])
         (select-keys state [:title :expires])
         (when (:until state) {:expires (:until state)})))

(defn- offer [{:keys [organization external] :as host} person]
  (when external
    (let [{:keys [phase audience version challenge reason] :as state} @(:state external)
          room (or (:room audience) (:room external))
          owner (or (:owner audience) (:owner external))
          db @organization]
      (when (and (= owner person) (not= phase :bound) (or (:live? external) (= phase :matched))
                 (if (= :ready phase)
                   (try (org/room-audience db owner room) (catch clojure.lang.ExceptionInfo _ nil))
                   (current? host state)))
        (merge (details external state)
               {:room (str room) :version version :offer? true :phase phase
                :readers (mapv :name (org/room-people db room))}
               (when reason {:reason reason})
               (when (= :waiting phase) {:pair-command (str "/pair" (:handle external) " " challenge)}))))))

(defn attach!
  "The provider has matched the owner's challenge. Review the actual group,
   room, readers and initial display, then consume that match under the fence."
  [{:keys [organization external notify!] :as host} actor {:keys [path mode] :as data} active?]
  (let [{:keys [state provider handle expires]} external
        owner (parse-uuid actor)
        prepare (fn []
                  (when (and (active?) (modes mode) (= #{:action :path :mode} (set (keys data))))
                    (when-let [pending (offer host owner)]
                      (when (and (= :matched (:phase pending)) (= path (select-keys pending [:room :version])))
                        (let [db @organization
                              room (parse-uuid (:room path))]
                          {:match @state
                           :display (merge {:provider provider :group (:title pending) :bot handle
                                            :room (org/title db room) :room-id (str room) :mode mode :expires expires
                                            :readers (org/room-people db room)}
                                           (if (:live? external)
                                             {:action "telegram-read-v1" :bot-id (:bot external)
                                              :chat-id (:chat @state) :admin-id (:admin @state)
                                              :expires (:expires @state) :audience "fixed" :storage "memory-only"}
                                             {:action "conversation-rehearsal" :simulation true}))})))))]
    (review/decide! host actor prepare
      (fn [{matched :match}]
        (let [audience (:audience matched)
              room (:room audience)
              memory (random-uuid)]
          (org/change! organization owner {:op :attach-conversation :room room :command memory})
          (let [generation (:generation (org/conversation-path @organization owner memory audience))
                path {:memory (str memory) :room (str room) :generation generation}]
            (reset! state (merge (dissoc matched :until)
                                 {:phase :bound :path path :mode mode :version (str (random-uuid))
                                  :rows [] :seen #{} :commands {}}
                                 (when (:live? external)
                                   {:share-code (subs (str (random-uuid)) 0 8)})))
            (notify!)
            path))))))

(defn admitted
  "Check the reviewed roster and this exact attachment, including for intake."
  [{:keys [external organization]} person]
  (when (and external person)
    (let [{:keys [phase path audience] :as binding} @(:state external)]
      (when (and (= :bound phase)
                 (< ((:now external)) (or (:expires binding) (:expires external)))
                 (or (nil? (:active? binding)) ((:active? binding)))
                 (try
                   (= (:generation path)
                      (:generation (org/conversation-path @organization person (parse-uuid (:memory path)) audience)))
                   (catch clojure.lang.ExceptionInfo _ false)))
        binding))))

(defn withdraw!
  "Drop the projection first. The grant may already have been removed or the
   owner may have lost management rights. An orphan reference conveys no data."
  ([host] (withdraw! host :ended))
  ([{:keys [organization external fence notify!]} reason]
   (locking fence
     (let [{:keys [path audience]} @(:state external)]
       (reset! (:state external) {:phase :closed :reason reason})
       (notify!)
       (when (and path (:live? external))
         (try
           (org/change! organization (:owner audience)
                        {:op :detach :command (random-uuid) :room (:room audience)
                         :memory (parse-uuid (:memory path))})
           (catch clojure.lang.ExceptionInfo _ nil)))))))

(defn- visible-rows [rows]
  (let [ids (into {} (keep #(when (:remote %) [(:remote %) (:id %)])) rows)]
    (mapv (fn [row]
            (let [reply (or (:reply row) (ids (:parent row)))]
              (cond-> (select-keys row [:id :author :text :time :edited? :simulated? :topic])
                reply (assoc :reply reply))))
          rows)))

(defn projection
  "Part of the final response check. Never put the source in a room workspace."
  [{:keys [external organization] :as host} actor {:keys [rooms]}]
  (when (and external (vector? rooms))
    (let [person (parse-uuid actor)]
      (if-let [pending (offer host person)]
        (when (some #{(:room pending)} rooms) pending)
        (when-let [{:keys [path audience rows version mode share-code] :as binding} (admitted host person)]
          (when (some #{(:room path)} rooms)
            (merge path (details external binding)
                   (when (and share-code (= person (:owner audience)))
                     {:share-command (str "/share" (:handle external) " " share-code)
                      :readers (mapv :name (org/room-people @organization (:room audience)))
                      :share-until (:expires binding)})
                   {:mode mode :version version :owner? (= person (:owner audience))
                    :full? (>= (count rows) capacity) :messages (visible-rows rows)})))))))

(defn- simulate! [{:keys [external organization notify!]} actor {:keys [rows commands] :as binding}
                  {:keys [text command reply] :as data}]
  (let [previous (get commands command)
        target (when reply (some #(when (= reply (:id %)) %) rows))
        envelope {:actor actor :reply reply :text text}]
    (cond
      (not (and (not (:live? external)) (= :mirror (:mode binding))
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
