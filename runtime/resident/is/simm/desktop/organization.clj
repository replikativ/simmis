(ns is.simm.desktop.organization
  "People, rooms, Memories and who may do what to them. The rows live in
   Dvergr's system database (`dvergr.system.db`): `:party/*`, `:room/*`,
   `:system/*` (a Memory is a `:repo` system) and `:grant/*` (a Memory attached
   to a room). This namespace adds account status, epochs and an audit trail.

   `can?` is the one permission predicate. It denies anything it does not
   recognize. The admin role manages people and never confers access to content:
   an admin cannot read a room or Memory, join a room uninvited, or take
   ownership of something they could not already read.

   Every change is one transaction that authorizes its actor against the value
   it changes, so a concurrent revocation cannot slip between check and write."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [dvergr.system.db :as system]
            [is.simm.memory :as memory]))

(def schema
  (mapv (fn [[ident type & [unique]]]
          (cond-> {:db/ident ident :db/valueType type :db/cardinality :db.cardinality/one}
            unique (assoc :db/unique unique)))
        [[:simmis.organization/key :db.type/keyword :db.unique/identity] ; always :self
         [:simmis.organization/id :db.type/uuid]
         ;; Counts accepted commands. A response cut at one version is stale at
         ;; the next. Dvergr writes other rows here, so a tx id would not do.
         [:simmis.organization/version :db.type/long]
         ;; Attachments made in a room so far. It outlives them, so a detached
         ;; and reattached Memory never gets an earlier generation back.
         [:simmis.room/attached :db.type/long]
         [:simmis.grant/generation :db.type/long]
         [:simmis.party/status :db.type/keyword]     ; :active | :suspended
         ;; Moves whenever access this person already holds may have changed. A
         ;; session or Run with an older epoch must stop. Gaining a new room or
         ;; Memory does not move it.
         [:simmis.party/epoch :db.type/long]
         [:simmis.party/home :db.type/ref]           ; the private assistants room
         [:simmis.room/memory :db.type/ref]          ; the Memory a room was created with
         ;; One row per accepted command. The id makes a retry return the first
         ;; outcome instead of repeating the change.
         [:simmis.audit/id :db.type/uuid :db.unique/identity]
         [:simmis.audit/op :db.type/keyword]
         [:simmis.audit/actor :db.type/uuid]
         [:simmis.audit/request :db.type/string]
         [:simmis.audit/result :db.type/uuid]
         [:simmis.audit/at :db.type/instant]]))

(defn install! [conn]
  (when-not (d/entity @conn [:db/ident :simmis.audit/id])
    (d/transact conn schema)))

(def levels
  "What an attachment lets every member of the room do with the Memory."
  {:read #{:read} :propose #{:read :propose} :write #{:read :propose :decide}})

(def ^:private permission->level {:read :read :propose :propose :read-write :write})
(def ^:private level->permission (into {} (map (juxt val key)) permission->level))

(def ^:private self [:simmis.organization/key :self])

(defn- refuse! [reason] (throw (ex-info (name reason) {:reason reason})))
(defn- check [ok reason] (when-not ok (refuse! reason)))

(defn- person [db id] (when (uuid? id) (d/entity db [:party/id id])))
(defn- room [db id] (when (uuid? id) (d/entity db [:room/id id])))
(defn- memory [db id]
  (when-let [m (when (uuid? id) (d/entity db [:system/id id]))]
    (when (= :repo (:system/type m)) m)))

(defn active? [db id]
  (let [p (person db id)]
    (boolean (and p (= :human (:party/type p)) (= :active (:simmis.party/status p))))))

(defn admin? [db id]
  (and (active? db id) (= :admin (:party/role (person db id)))))

(defn- owns? [entity attr id] (= id (:party/id (attr entity))))
(defn- member? [r id] (boolean (some #(= id (:party/id %)) (:room/parties r))))

(defn- grants-of [db where id]
  (map #(d/entity db %)
       (d/q (into '[:find [?g ...] :in $ ?id :where] where) db id)))

(defn- memory-grants [db id]
  (grants-of db '[[?s :system/id ?id] [?g :grant/system ?s]] id))
(defn- room-grants [db id]
  (grants-of db '[[?r :room/id ?id] [?g :grant/room ?r]] id))

(defn- grant-rights
  "A room's own Memory follows the room: its owner decides, members propose.
   Any other attachment gives every member the attached level."
  [g id]
  (let [r (:grant/room g)]
    (when (member? r id)
      (if (= :owner (:grant/permission g))
        (if (owns? r :room/owner id) (levels :write) (levels :propose))
        (levels (permission->level (:grant/permission g)))))))

(defn memory-rights
  "The union of owning the Memory and every room path that reaches it."
  [db actor id]
  (if-not (and (active? db actor) (memory db id))
    #{}
    (into (if (owns? (memory db id) :system/owner actor)
            (conj (levels :write) :manage)
            #{})
          (mapcat #(grant-rights % actor))
          (memory-grants db id))))

(defn- home? [db id]
  (boolean (d/q '[:find ?p . :in $ ?id :where [?r :room/id ?id] [?p :simmis.party/home ?r]] db id)))

(defn can?
  "May `actor` do `action` to `resource`? A resource is `:organization`,
   `[:room id]` or `[:memory id]`. Ids are uuids the caller must take from the
   authenticated session or resolve here, never authority by themselves."
  [db actor action resource]
  (boolean
    (and (active? db actor)
         (if (= :organization resource)
           (case action
             (:signed-in :create-room :create-memory) true
             :manage-people (admin? db actor)
             false)
           (let [[kind id] (when (vector? resource) resource)]
             (case kind
               :room (when-let [r (room db id)]
                       (case action
                         (:read :contribute) (member? r actor)
                         :manage (and (member? r actor) (owns? r :room/owner actor))
                         false))
               :memory (contains? (memory-rights db actor id) action)
               false))))))

;; Commands. Each builder receives the value being changed.

(defn- epoch+ [db ids]
  (for [id (distinct ids)]
    {:party/id id :simmis.party/epoch (inc (or (:simmis.party/epoch (person db id)) 0))}))

(defn- members [r] (map :party/id (:room/parties r)))

(defn- text [s limit]
  (check (and (string? s) (not (str/blank? s)) (<= (count s) limit)
              (not (re-find #"\p{Cntrl}" s))) :invalid)
  (str/trim s))

(defn email [s]
  (let [s (str/lower-case (text s 254))]
    (check (re-matches #"[^@\s]+@[^@\s]+" s) :invalid)
    s))

(defn- admins [db]
  (d/q '[:find [?id ...] :where [?p :party/role :admin] [?p :party/type :human]
         [?p :simmis.party/status :active] [?p :party/id ?id]] db))

(defn- keep-an-admin [db id]
  (check (seq (remove #{id} (admins db))) :last-admin))

(defn- new-room [id memory title owner type]
  [{:db/id "memory" :system/id memory :system/type :repo :system/name title
    :system/scope (str "memory-" memory) :system/created (java.util.Date.)
    :system/owner [:party/id owner]}
   {:db/id "room" :room/id id :room/slug (str id) :room/name title :room/type type
    :room/created (java.util.Date.) :room/owner [:party/id owner]
    :room/parties [[:party/id owner]] :simmis.room/memory "memory" :simmis.room/attached 1
    :room/default-repository "memory"}
   {:grant/id (random-uuid) :grant/room "room" :grant/system "memory"
    :simmis.grant/generation 1 :grant/permission :owner :grant/created (java.util.Date.)}])

(defn- new-person [db {:keys [id home memory name role password-hash] :as request}]
  (let [address (email (:email request))]
    ;; Email and ids are identities. Writing an existing one would update that
    ;; person, so an account must be refused here rather than upserted.
    (check (and (every? uuid? [id home memory]) (apply distinct? [id home memory])) :invalid)
    (check (not (or (person db id) (d/entity db [:party/email address]))) :conflict)
    (check (contains? #{:admin :user} role) :invalid)
    (let [party (cond-> {:party/id id :party/type :human :party/email address
                         :party/display-name (text name 80) :party/role role
                         :party/created (java.util.Date.)
                         :simmis.party/status :active :simmis.party/epoch 0}
                  password-hash (assoc :party/password-hash password-hash))]
      {:result id
       :tx (into [(assoc party :db/id "person")]
                 (map (fn [row]
                        ;; The person does not exist yet, so refer to the row
                        ;; of this transaction instead of a lookup.
                        (cond-> row
                          (:system/owner row) (assoc :system/owner "person")
                          (:room/owner row) (assoc :room/owner "person" :room/parties ["person"]))))
                 (conj (new-room home memory "My assistants" id :personal)
                       {:db/id "person" :simmis.party/home "room"}))})))

(defmulti ^:private change (fn [_db _actor request] (:op request)))

(defmethod change :default [_ _ _] (refuse! :invalid))

(defmethod change :add-person [db actor request]
  (check (can? db actor :manage-people :organization) :denied)
  (new-person db request))

(defmethod change :set-role [db actor {:keys [person role]}]
  (check (can? db actor :manage-people :organization) :denied)
  (check (and (is.simm.desktop.organization/person db person) (#{:admin :user} role)) :invalid)
  (when (= role :user) (keep-an-admin db person))
  {:result person :tx (cons {:party/id person :party/role role} (epoch+ db [person]))})

(defmethod change :set-status [db actor {:keys [person status]}]
  (check (can? db actor :manage-people :organization) :denied)
  (check (and (is.simm.desktop.organization/person db person) (#{:active :suspended} status)) :invalid)
  (when (= status :suspended) (keep-an-admin db person))
  ;; Everything they own stays. Suspension only stops them from acting.
  {:result person :tx (cons {:party/id person :simmis.party/status status} (epoch+ db [person]))})

(defmethod change :create-room [db actor {:keys [id memory title]}]
  (check (can? db actor :create-room :organization) :denied)
  (check (and (uuid? id) (uuid? memory) (not= id memory)) :invalid)
  (check (not (or (room db id) (d/entity db [:system/id memory]))) :conflict)
  {:result id :tx (new-room id memory (text title 120) actor :project)})

(defmethod change :create-memory [db actor {:keys [id title]}]
  (check (can? db actor :create-memory :organization) :denied)
  (check (uuid? id) :invalid)
  (check (not (d/entity db [:system/id id])) :conflict)
  {:result id
   :tx [{:system/id id :system/type :repo :system/name (text title 120)
         :system/scope (str "memory-" id) :system/owner [:party/id actor]
         :system/created (java.util.Date.)}]})

(defmethod change :add-member [db actor {:keys [person] id :room}]
  (check (can? db actor :manage [:room id]) :denied)
  ;; A private assistants room is never shared, not even by its owner.
  (check (not (home? db id)) :private)
  (check (active? db person) :invalid)
  {:result id :tx (cons [:db/add [:room/id id] :room/parties [:party/id person]]
                        (epoch+ db [person]))})

(defmethod change :remove-member [db actor {:keys [person] id :room}]
  ;; The owner removes anyone else. Anyone may leave.
  (check (or (can? db actor :manage [:room id])
             (and (= actor person) (can? db actor :read [:room id]))) :denied)
  (check (not (owns? (room db id) :room/owner person)) :owner)
  (check (member? (room db id) person) :invalid)
  {:result id :tx (cons [:db/retract [:room/id id] :room/parties [:party/id person]]
                        (epoch+ db [person]))})

(defn- attachment [db room-id memory-id]
  (some #(when (= memory-id (:system/id (:grant/system %))) %) (room-grants db room-id)))

(defmethod change :attach [db actor {:keys [level] id :room memory :memory}]
  ;; Sharing needs both sides: the Memory is yours and you are in the room.
  (check (and (can? db actor :manage [:memory memory]) (can? db actor :contribute [:room id])) :denied)
  (check (levels level) :invalid)
  (let [prior (attachment db id memory)
        generation (inc (:simmis.room/attached (room db id) 0))]
    (check (not= :owner (:grant/permission prior)) :invalid)
    {:result id
     :tx (into (if prior [[:db/retractEntity (:db/id prior)]] [])
               ;; A fresh generation each time: work admitted under the previous
               ;; attachment cannot continue under this one.
               (cons {:grant/id (random-uuid) :grant/room [:room/id id] :grant/system [:system/id memory]
                      :simmis.grant/generation generation
                      :grant/permission (level->permission level) :grant/created (java.util.Date.)}
                     (cons {:room/id id :simmis.room/attached generation} (epoch+ db (members (room db id))))))}))

(defmethod change :detach [db actor {id :room memory :memory}]
  (check (or (can? db actor :manage [:memory memory]) (can? db actor :manage [:room id])) :denied)
  (let [prior (attachment db id memory)]
    (check (and prior (not= :owner (:grant/permission prior))) :invalid)
    {:result id :tx (cons [:db/retractEntity (:db/id prior)] (epoch+ db (members (room db id))))}))

(defmethod change :transfer [db actor {:keys [resource person]}]
  (let [[kind id] (when (vector? resource) resource)
        entity (case kind :room (room db id) :memory (memory db id) nil)
        attr (case kind :room :room/owner :system/owner)
        owner (when entity (:party/id (attr entity)))]
    ;; The owner hands over, or an admin does once the owner is suspended.
    (check (and entity (or (can? db actor :manage resource)
                           (and (can? db actor :manage-people :organization) (not (active? db owner)))))
           :denied)
    (check (not (home? db id)) :private)
    ;; Only to someone who can already read it. Otherwise an admin could reach
    ;; private content by suspending its owner and appointing themselves.
    (check (can? db person :read resource) :no-access)
    ;; A room's own Memory changes hands with the room.
    (check (not (and (= kind :memory) (some #(= :owner (:grant/permission %)) (memory-grants db id)))) :invalid)
    {:result id
     :tx (concat [[:db/add (:db/id entity) attr [:party/id person]]]
                 (when (= kind :room)
                   [[:db/add (:db/id (:simmis.room/memory entity)) :system/owner [:party/id person]]])
                 (epoch+ db [owner person]))}))

(defn- command [db actor {:keys [command] :as request}]
  (check (uuid? command) :invalid)
  (let [{:keys [result tx]} (change db actor request)]
    (concat tx
            [{:simmis.organization/key :self
              :simmis.organization/version (inc (:simmis.organization/version (d/entity db self) 0))}
             {:simmis.audit/id command :simmis.audit/op (:op request) :simmis.audit/actor actor
              :simmis.audit/result result :simmis.audit/at (java.util.Date.)
              :simmis.audit/request (pr-str (into (sorted-map) (dissoc request :password-hash)))}])))

(defn- receipt [db actor {:keys [command] :as request}]
  (when-let [row (when (uuid? command) (d/entity db [:simmis.audit/id command]))]
    (check (and (= actor (:simmis.audit/actor row))
                (= (pr-str (into (sorted-map) (dissoc request :password-hash)))
                   (:simmis.audit/request row))) :conflict)
    (:simmis.audit/result row)))

(defn change!
  "Apply one command as `actor` and return the id it changed or created. Throws
   ex-info with a `:reason`. Retrying the same command returns its first result."
  [conn actor request]
  (or (receipt @conn actor request)
      ;; Refuse an ordinary denial here, before the writer logs it as a failed
      ;; transaction. The check inside the transaction remains the authority.
      (do (command @conn actor request)
          (d/transact conn [[:db.fn/call (fn [db] (if (receipt db actor request) [] (command db actor request)))]])
          (receipt @conn actor request))))

(defn bootstrap!
  "Create the first admin. Refused as soon as any person exists."
  [conn request]
  (d/transact conn
    [[:db.fn/call (fn [db]
                    (check (nil? (d/q '[:find ?p . :where [?p :party/type :human]] db)) :initialized)
                    (cons {:simmis.organization/key :self :simmis.organization/id (random-uuid)
                           :simmis.organization/version 1}
                          (:tx (new-person db (assoc request :role :admin)))))]])
  (:id request))

(defn open!
  "The organization of the current Dvergr home."
  []
  (doto (system/get-conn) install!))

;; What a person may see. Built from `can?`, so a listing cannot reveal more
;; than opening the thing would.

(defn people
  "The directory everyone signed in can see. Only admins see account details."
  [db actor]
  (when (can? db actor :signed-in :organization)
    (let [admin (admin? db actor)]
      (->> (d/q '[:find [?id ...] :where [?p :party/type :human] [?p :party/id ?id]] db)
           (map #(person db %))
           (filter #(or admin (= :active (:simmis.party/status %))))
           (mapv #(cond-> {:id (:party/id %) :name (:party/display-name %)}
                    admin (assoc :email (:party/email %) :role (:party/role %)
                                 :status (:simmis.party/status %))))
           (sort-by (juxt :name :id)) vec))))

(defn directory
  "Rooms and Memories `actor` can open, with what they may do in each."
  [db actor]
  (when (can? db actor :signed-in :organization)
    (let [rooms (->> (d/q '[:find [?id ...] :in $ ?p :where [?e :party/id ?p] [?r :room/parties ?e] [?r :room/id ?id]] db actor)
                     (filter #(can? db actor :read [:room %])))
          owned (d/q '[:find [?id ...] :in $ ?p :where [?e :party/id ?p] [?s :system/owner ?e]
                       [?s :system/type :repo] [?s :system/id ?id]] db actor)
          reached (for [r rooms g (room-grants db r)] (:system/id (:grant/system g)))]
      {:rooms (->> rooms
                   (mapv (fn [id]
                           (let [r (room db id)]
                             {:id id :title (:room/name r) :personal? (home? db id)
                              :manage? (can? db actor :manage [:room id])
                              :members (vec (sort (members r)))
                              :memory (:system/id (:simmis.room/memory r))
                              :memories (->> (room-grants db id)
                                             (mapv (fn [g] {:id (:system/id (:grant/system g)) :generation (:simmis.grant/generation g)
                                                            :rights (grant-rights g actor)}))
                                             (sort-by :id) vec)})))
                   (sort-by (juxt (complement :personal?) :title :id)) vec)
       :memories (->> (distinct (concat owned reached))
                      (mapv (fn [id] {:id id :title (:system/name (memory db id))
                                      :rights (memory-rights db actor id)}))
                      (sort-by (juxt :title :id)) vec)})))

(defn view
  "The catalog and scope `is.simm.memory` admits work against, for one person.
   Ids are strings there. The catalog holds only rooms this person can read, so
   nothing else can leak through it. A room's own Memory is its default."
  [db actor]
  (when (can? db actor :signed-in :organization)
    (let [{:simmis.organization/keys [id version]} (d/entity db self)
          {:keys [rooms memories]} (directory db actor)
          epoch (:simmis.party/epoch (person db actor))
          paths (for [{room-id :id :keys [memories]} rooms, m memories]
                  (assoc m :room (str room-id) :target [(str (:id m)) :main]))]
      {:catalog
       (reduce (fn [c {:keys [room target generation] :as path}]
                 (let [g (attachment db (parse-uuid room) (:id path))]
                   (assoc-in c [:rooms room :links target]
                             {:generation generation
                              :ceiling (if (= :owner (:grant/permission g)) memory/actions
                                           (levels (permission->level (:grant/permission g))))})))
               {:organization (str id) :version version
                :rooms (into {} (map (fn [r] [(str (:id r)) {:title (:title r) :native (str (:memory r))
                                                             :personal? (:personal? r)
                                                             :manage? (:manage? r)
                                                             :default [(str (:memory r)) :main]}])) rooms)
                :memories (into {} (map (fn [m]
                                          (let [e (memory db (:id m))
                                                source (some #(when (= :owner (:grant/permission %)) (:room/id (:grant/room %)))
                                                             (memory-grants db (:id m)))]
                                            ;; The source room of a shared Memory
                                            ;; may be private to its owner.
                                            [(str (:id m)) (cond-> {:title (:title m)}
                                                             ;; Native Memories always use their room grant. Only
                                                             ;; standalone ownership admits a path without a room.
                                                             (and (nil? source) (owns? e :system/owner actor))
                                                             (assoc :owner (str actor) :generation (inc epoch))
                                                             (and source (can? db actor :read [:room source])) (assoc :source (str source)))])))
                                memories)}
               paths)
       :scope {:organization (str id) :actor (str actor)
               :grants (into {} (map (fn [{:keys [room target rights]}]
                                       [[room target] {:epoch epoch :revision 1 :rights rights}])) paths)}})))
