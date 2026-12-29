(ns is.simm.desktop.conversation-source
  "The attachment of an outside conversation to a room: a Telegram group, whose history is kept, or
   a Slack channel, shown for a while. The organization retains only an opaque reference."
  (:require [clojure.string :as str]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.trusted-review :as review]))

(def ^:private capacity 100)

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
  "The rows that stay at hand. The oldest move into a page, before
   the state that no longer has them is published. After a crash the same page is written again."
  [{:keys [write-page!]} {:keys [rows pages] :as state}]
  (if (< (count rows) (* 2 capacity))
    state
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

(defn- details [external state]
  (merge (select-keys external [:provider :title :handle :expires :managed?])
         (select-keys state [:title :expires :handle :voice?])
         (when (:fresh-until state) {:expires (min (:fresh-until state) (:expires state))})
         (when (:until state) {:expires (:until state)})))

(defn- offer [{:keys [organization external] :as host} person]
  (when external
    (let [{:keys [phase audience version challenge reason] :as state} @(:state external)
          room (or (:room audience) (:room external))
          owner (or (:owner audience) (:owner external))
          db @organization]
      (when (and (not= :paused phase) (not (:path state)) owner (= owner person) (not= phase :bound)
                 (if (= :ready phase)
                   (try (org/room-audience db owner room) (catch clojure.lang.ExceptionInfo _ nil))
                   (current? host state)))
        (merge (details external state)
               {:room (str room) :version version :offer? true :phase phase
                :readers (mapv :name (org/room-people db room))}
               (when (and (:managed? external) (= phase :matched))
                 (select-keys state [:chat :admin :bot]))
               (when reason {:reason reason})
               (when (= :waiting phase)
                 {:pair-link (str "https://t.me/" (subs (:handle state) 1) "?startgroup=" challenge)
                  :pair-command (str "/start" (:handle state) " " challenge) :problem (:problem state)}))))))

(defn- bind! [{:keys [organization external notify!] :as host} owner {matched :match}]
  (let [{:keys [audience]} matched
        {:keys [managed? begin freshness-ms now]} external
        room (:room audience)
        memory (random-uuid)]
    (org/change! organization owner {:op :attach-conversation :room room :command memory})
    (let [generation (:generation (org/conversation-path @organization owner memory audience {:standing? managed?}))
          path {:memory (str memory) :room (str room) :generation generation}
          bound (cond-> (assoc (dissoc matched :until) :phase :bound :path path :version (str (random-uuid)) :rows [])
                  freshness-ms (assoc :fresh-until (+ (now) freshness-ms))
                  managed? (-> (dissoc :active?) (assoc :online? true :last-update (now)) (begin host)))]
      (try
        (publish! external bound)
        (catch Exception e
          (org/change! organization owner {:op :detach :command (random-uuid) :room room :memory memory})
          (throw e)))
      (notify!)
      path)))

(defn attach!
  "The provider has matched the owner's challenge. Review the actual group,
   room and readers, then consume that match under the fence."
  [{:keys [organization external fence] :as host} actor {:keys [path] :as data} active?]
  (let [{:keys [state provider managed?]} external
        owner (parse-uuid actor)
        prepare (fn []
                  (when (and (active?) (= #{:action :path} (set (keys data))))
                    (when-let [pending (offer host owner)]
                      (when (and (= :matched (:phase pending)) (= path (select-keys pending [:room :version])))
                        (let [db @organization
                              room (parse-uuid (:room path))]
                          {:match @state
                           :display (merge {:provider provider :group (:title pending) :bot (:handle pending)
                                            :room (org/title db room) :room-id (str room) :bot-id (:bot @state)
                                            :readers (org/room-people db room)}
                                           (if managed?
                                             {:action "telegram-mirror-v2" :audience "members" :storage "encrypted"
                                              :chat-id (:chat @state) :admin-id (:admin @state) :voice? (:voice? @state)}
                                             {:action "slack-read-v1" :workspace (:workspace external) :channel (:channel external)
                                              :expires (:expires @state) :audience "fixed" :storage "memory-only"}))})))))]
    (if (and managed? (not (get (:reviewers host) actor)))
      (locking fence
        (if-let [plan (prepare)] (bind! host owner plan) {:error :denied}))
      (review/decide! host actor prepare (partial bind! host owner)))))

(defn admitted
  "Check the reviewed audience and this exact attachment, including for intake."
  [{:keys [external organization]} person]
  (when (and external person)
    (let [{:keys [now managed?]} external
          {:keys [phase path audience] :as binding} @(:state external)]
      ;; The readers of a kept history do not depend on the bot.
      (when (and path (or managed? (and (= :bound phase) (< (now) (min (:expires binding) (:fresh-until binding))) ((:active? binding))))
                 (try
                   (= (:generation path)
                      (:generation (org/conversation-path @organization person (parse-uuid (:memory path)) audience {:standing? managed?})))
                   (catch clojure.lang.ExceptionInfo _ false)))
        binding))))

(defn receiving?
  "Whether the group may still be recorded. Reading a kept history needs less than adding to it."
  [{:keys [external organization]}]
  (let [{:keys [online? audience]} @(:state external)]
    (and online? (org/can? @organization (:owner audience) :manage-people :organization))))

(defn withdraw!
  "Drop the projection first. The grant may already have been removed or the
   owner may have lost management rights. An orphan reference conveys no data."
  ([host] (withdraw! host :ended))
  ([{:keys [organization external fence notify!]} reason]
   (locking fence
     (let [{:keys [path audience]} @(:state external)]
       (reset! (:state external) {:phase :closed :reason reason})
       (notify!)
       (when path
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
                           (dissoc :lease :online? :until :active? :reason :problem :position :passed)
                           (assoc :phase :paused :version (str (random-uuid))))
                 received (assoc :floor received :last-update (now))
                 reason (assoc :reason reason)
                 forget-token? (dissoc :token))]
    (try (write! paused)
         (finally (reset! state paused) (notify!)))))

(defn- visible-rows [rows]
  (mapv #(select-keys % [:id :author :text :time :edited? :voice? :reply]) rows))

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
  (when-let [text (when (:managed? external) (needle (:query conversation)))]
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
        (when-let [{:keys [path audience rows version pages online?] :as binding} (admitted host person)]
          (when (some #{(:room path)} rooms)
            (merge path (details external binding)
                   (when-let [view (:view external)] (view binding person ((:now external))))
                   (when (:managed? external)
                     {:pages (count pages) :online? (boolean online?)
                      :history (when (map? conversation) (kept external binding conversation))})
                   {:version version :owner? (= person (:owner audience)) :messages (visible-rows rows)})))))))
