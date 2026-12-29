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
       (try (= audience (org/room-audience @organization (:owner audience) (:room audience) (:policy audience :fixed)))
            (catch clojure.lang.ExceptionInfo _ false))))

(defn publish!
  "Called under the host fence. Publish or acknowledge only after storage succeeds."
  [{:keys [state write!]} next-state]
  (when (and write! (:path next-state)) (write! next-state))
  (reset! state next-state))

(defn retain
  "The rows that stay at hand. A history that is kept moves its oldest rows into a page, before
   the state that no longer has them is published. After a crash the same page is written again."
  [{:keys [write-page!]} {:keys [keep? rows pages] :as state}]
  (cond
    (not keep?) (assoc state :rows (vec (take-last capacity rows)))
    (< (count rows) (* 2 capacity)) state
    :else
    (let [page (vec (take capacity rows))
          ids (keep :remote page)]
      (write-page! (inc (count pages)) page)
      (assoc state :rows (vec (drop capacity rows))
             :pages (conj (vec pages) (if (seq ids) {:from (apply min ids) :to (apply max ids)} {}))))))

(defn forget-in-pages!
  "Remove the messages of a sender from what was kept. Before the snapshot, since a repetition does no harm."
  [{:keys [read-page write-page!]} {:keys [pages]} sender]
  (doseq [n (range 1 (inc (count pages)))
          :let [rows (read-page n)
                others (filterv #(not= sender (:sender %)) rows)]
          :when (not= (count rows) (count others))]
    (write-page! n others)))

(defn prune [now {:keys [hours keep?] :as state}]
  (if (or hours keep?)
    (let [rows (if keep? (:rows state)
                   (filterv #(> (:received %) (- now (* hours 3600000))) (:rows state)))
          {:keys [until reply]} (:draft state)]
      (cond-> (assoc state :rows rows)
        (or (and until (<= until now))
            (and reply (not-any? #(= reply (:id %)) rows))) (dissoc :draft)))
    state))

(defn- details [external state]
  (merge (select-keys external [:provider :title :handle :expires :live? :managed?])
         (select-keys state [:title :expires :handle :hours :voice? :assistant? :terminal? :keep?])
         (when (:fresh-until state) {:expires (min (:fresh-until state) (:expires state))})
         (when (:until state) {:expires (:until state)})
         (when (and (:managed? external) (= :bound (:phase state)))
           (let [deadlines (keep identity [(get-in state [:draft :until])
                                           (when (and (:hours state) (seq (:rows state)))
                                             (+ (apply min (map :received (:rows state)))
                                                (* 3600000 (:hours state))))])]
             (when (seq deadlines) {:expires (apply min deadlines)})))))

(defn- offer [{:keys [organization external] :as host} person]
  (when external
    (let [{:keys [phase audience version challenge reason] :as state} @(:state external)
          room (or (:room audience) (:room external))
          owner (or (:owner audience) (:owner external))
          db @organization]
      (when (and (not= :paused phase) (not (:path state)) owner (= owner person) (not= phase :bound) (or (:live? external) (= phase :matched))
                 (if (= :ready phase)
                   (try (org/room-audience db owner room) (catch clojure.lang.ExceptionInfo _ nil))
                   (current? host state)))
        (merge (details external state)
               {:room (str room) :version version :offer? true :phase phase
                :readers (mapv :name (org/room-people db room))}
               (when (and (:managed? external) (= phase :matched))
                 (select-keys state [:chat :admin :bot]))
               (when reason {:reason reason})
               (when (= :waiting phase) {:pair-command (str "/pair" (or (:handle state) (:handle external)) " " challenge)}))))))

(defn- bind! [{:keys [organization external notify!]} owner mode {matched :match}]
  (let [{:keys [audience]} matched
        room (:room audience)
        memory (random-uuid)]
    (org/change! organization owner {:op :attach-conversation :room room :command memory})
    (let [generation (:generation (org/conversation-path @organization owner memory audience {:standing? (:keep? matched)}))
          path {:memory (str memory) :room (str room) :generation generation}
          bound (merge (dissoc matched :until)
                       {:phase :bound :path path :mode mode :version (str (random-uuid))
                        :rows [] :seen #{} :commands {}}
                       (when-let [ttl (:freshness-ms external)] {:fresh-until (+ ((:now external)) ttl)})
                       (when (and (:live? external) (= "Telegram" (:provider external))) {:share-code (subs (str (random-uuid)) 0 8)}))]
      (try
        (publish! external (if (:managed? external)
                             (-> bound (dissoc :active? :expires)
                                 (assoc :online? true :members #{} :last-update ((:now external))))
                             bound))
        (catch Exception e
          (org/change! organization owner {:op :detach :command (random-uuid) :room room :memory memory})
          (throw e)))
      (notify!)
      path)))

(defn attach!
  "The provider has matched the owner's challenge. Review the actual group,
   room, readers and initial display, then consume that match under the fence."
  [{:keys [organization external fence] :as host} actor {:keys [path mode] :as data} active?]
  (let [{:keys [state provider expires managed?]} external
        owner (parse-uuid actor)
        prepare (fn []
                  (when (and (active?) (modes mode) (= #{:action :path :mode} (set (keys data))))
                    (when-let [pending (offer host owner)]
                      (when (and (= :matched (:phase pending)) (= path (select-keys pending [:room :version])))
                        (let [db @organization
                              room (parse-uuid (:room path))]
                          {:match @state
                           :display (merge {:provider provider :group (:title pending) :bot (:handle pending)
                                            :room (org/title db room) :room-id (str room) :mode mode :expires expires
                                            :readers (org/room-people db room)}
                                           (cond
                                             (= "Slack" provider)
                                             {:action "slack-read-v1" :bot-id (:bot @state)
                                              :workspace (:workspace external) :channel (:channel external)
                                              :expires (:expires @state) :audience "fixed" :storage "memory-only"}
                                             managed? (merge {:action "telegram-mirror-v1" :audience "fixed"
                                                              :storage "encrypted" :bot-id (:bot @state)
                                                              :chat-id (:chat @state) :admin-id (:admin @state)}
                                                             (when (:keep? @state) {:audience "members" :keep? true})
                                                             (select-keys @state [:hours :assistant? :voice?]))
                                             (:live? external)
                                             {:action "telegram-read-v1" :bot-id (:bot external)
                                              :chat-id (:chat @state) :admin-id (:admin @state)
                                              :expires (:expires @state) :audience "fixed" :storage "memory-only"}
                                             :else {:action "conversation-rehearsal" :simulation true}))})))))]
    (if (and managed? (not (get (:reviewers host) actor)))
      (locking fence
        (if-let [plan (prepare)] (bind! host owner mode plan) {:error :denied}))
      (review/decide! host actor prepare (partial bind! host owner mode)))))

(defn admitted
  "Check the reviewed roster and this exact attachment, including for intake."
  [{:keys [external organization]} person]
  (when (and external person)
    (let [{:keys [phase path audience keep?] :as binding} @(:state external)]
      (when (and path (or keep? (= :bound phase))
                 (cond
                   ;; The readers of a kept history do not depend on the bot.
                   keep? true
                   (:managed? external)
                   (and (:online? binding)
                        (org/can? @organization (get-in binding [:audience :owner]) :manage-people :organization))
                   :else (< ((:now external)) (or (:expires binding) (:expires external))))
                 (or (nil? (:fresh-until binding)) (< ((:now external)) (:fresh-until binding)))
                 (or (nil? (:active? binding)) ((:active? binding)))
                 (try
                   (= (:generation path)
                      (:generation (org/conversation-path @organization person (parse-uuid (:memory path)) audience {:standing? keep?})))
                   (catch clojure.lang.ExceptionInfo _ false)))
        (prune ((:now external)) binding)))))

(defn receiving?
  "Whether the group may still be recorded. Reading a kept history needs less than adding to it."
  [{:keys [external organization]}]
  (let [{:keys [keep? online? audience]} @(:state external)]
    (or (not keep?)
        (and online? (org/can? @organization (:owner audience) :manage-people :organization)))))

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
           (catch clojure.lang.ExceptionInfo _ nil)))
       (when-let [erase! (:write! external)] (erase! nil))))))

(defn pause!
  "Stop receiving, and keep what is here. Without a token its owner has to enter it again. The
   connection stops even if that cannot be written, since nothing else may take its place."
  [{:keys [external notify!]} & [{:keys [forget-token? reason received]}]]
  (let [{:keys [state write! now]} external
        paused (cond-> (-> @state
                           (dissoc :lease :online? :draft :working? :until :active? :reason :asks)
                           (assoc :phase :paused :version (str (random-uuid))))
                 received (assoc :floor received :last-update (now))
                 reason (assoc :reason reason)
                 forget-token? (dissoc :token))]
    (try (write! paused)
         (finally (reset! state paused) (notify!)))))

(defn- visible-rows [rows]
  (let [ids (into {} (keep #(when (:remote %) [(:remote %) (:id %)])) rows)]
    (mapv (fn [row]
            (let [reply (or (:reply row) (ids (:parent row)))]
              (cond-> (select-keys row [:id :author :text :time :edited? :simulated? :topic :sent? :voice? :suggest? :moved? :answer?])
                reply (assoc :reply reply))))
          rows)))

(def ^:private matches 50)

(defn- needle [query]
  (when (string? query)
    (let [text (str/lower-case (str/trim query))]
      (when (<= 2 (count text) 100) text))))

(defn- newest [needle n rows]
  (let [found? #(or (str/includes? (str/lower-case (:text %)) needle) (str/includes? (str/lower-case (:author %)) needle))]
    (map #(cond-> % n (assoc :page n)) (rseq (visible-rows (filterv found? rows))))))

(defn prepare!
  "Search what was kept for a reader who asks for it. Call this without the fence. The projection
   checks the reader again, and does not use a result that something has changed since."
  [{:keys [external] :as host} actor {:keys [conversation]}]
  (when-let [text (when (:keep? (some-> external :state deref)) (needle (:query conversation)))]
    (let [{:keys [pages]} (admitted host (some-> actor parse-uuid))]
      (when (seq pages)
        ((:find! external) [text (count pages)]
         (fn [read-page]
           (vec (take matches (mapcat #(newest text % (read-page %))
                                      ;; One after the other, only until there are enough.
                                      (take-while pos? (iterate dec (count pages))))))))))))

(defn- kept
  "One page of what was kept, or the newest matches in all of it. Searching the pages takes a while,
   so `prepare!` does it before, without holding up others."
  [{:keys [read-page found]} {:keys [pages rows]} {:keys [page query]}]
  (let [total (count pages)
        needle (needle query)]
    (cond
      (and (int? page) (<= 1 page total)) {:page page :messages (visible-rows (read-page page))}
      needle
      (if-let [older (if (zero? total) [] (found [needle total]))]
        {:query query :messages (vec (take matches (concat (newest needle nil rows) older)))}
        ;; What was kept changed since. The change wakes this reader again.
        {:query query :searching? true}))))

(defn projection
  "Part of the final response check. Never put the source in a room workspace."
  [{:keys [external organization] :as host} actor {:keys [rooms conversation]}]
  (when (and external (vector? rooms))
    (let [person (parse-uuid actor)]
      (if-let [pending (offer host person)]
        (when (some #{(:room pending)} rooms) pending)
        (when-let [{:keys [path audience rows version mode share-code] :as binding} (admitted host person)]
          (when (some #{(:room path)} rooms)
            (merge path (details external binding)
                   (when (and (:managed? external) (= person (:owner audience)))
                     (merge (select-keys binding [:outcome :chat :bot :working? :attempt])
                            {:readers (mapv :name (org/room-people @organization (:room audience)))
                             :joined (count (:members binding))
                             :code share-code
                             :draft (select-keys (:draft binding) [:id :text :reply :suggested? :editing?])}))
                   (when (and (not (:managed? external)) share-code (= person (:owner audience)))
                     {:share-command (str "/share" (:handle external) " " share-code)
                      :readers (mapv :name (org/room-people @organization (:room audience)))
                      :share-until (:expires binding)})
                   (when-let [view (:asking external)] (view binding person ((:now external))))
                   (when (:keep? binding)
                     {:pages (count (:pages binding)) :online? (boolean (:online? binding))
                      :history (when (map? conversation) (kept external binding conversation))})
                   {:mode mode :version version :owner? (= person (:owner audience))
                    :full? (and (not (:managed? external)) (>= (count rows) capacity)) :messages (visible-rows rows)})))))))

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
            (do (publish! external (-> binding (dissoc :draft) (assoc :mode mode :version (str (random-uuid)))))
                (notify!)
                {:changed true})
            {:error :denied})
          :simulate (simulate! host actor binding data)
          {:error :invalid})))))
