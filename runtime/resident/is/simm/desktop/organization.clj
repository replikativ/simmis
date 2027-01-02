(ns is.simm.desktop.organization
  "People, rooms, Memories and who may do what to them. The rows live in
   Dvergr's system database (`dvergr.system.db`): `:party/*`, `:room/*`,
   `:system/*` (a file Memory is a `:repo` system) and `:grant/*` (a Memory attached
   to a room). This namespace adds account status, epochs and an audit trail.

   `can?` is the one permission predicate. It denies anything it does not
   recognize. The admin role manages people and never confers access to content:
   an admin cannot read a room or Memory, join a room uninvited, or take
   ownership of something they could not already read.

   Every change is one transaction that authorizes its actor against the value
   it changes, so a concurrent revocation cannot slip between check and write."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [datahike.dependency-tracking :as deps]
            [dvergr.system.db :as system]
            [hasch.core :as hasch]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.usage :as usage]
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
         ;; The model route new rooms start with, and the one this room did.
         ;; A later default never changes a room that exists.
         [:simmis.organization/room-model :db.type/string]
         [:simmis.room/start-model :db.type/string]
         ;; Whether rooms may run programs on this server, and which ones this
         ;; room chose, as names with spaces between.
         [:simmis.organization/programs? :db.type/boolean]
         [:simmis.room/programs :db.type/string]
         ;; The image that these are from, by name, or empty for those of the server.
         [:simmis.room/image :db.type/string]
         ;; What these reach outside: one of `networks`, and the sites that the owner named.
         ;; Whether owners may choose any site is the admins' decision.
         [:simmis.room/network :db.type/string]
         [:simmis.room/sites :db.type/string]
         [:simmis.organization/any-site? :db.type/boolean]
         [:simmis.room/monthly-limit :db.type/long] ; microdollars its agents may spend
         ;; Megabytes of the server's memory that the code of a room may keep, and its
         ;; programs: every room, and this one if it has a limit of its own.
         [:simmis.organization/room-megabytes :db.type/long]
         [:simmis.room/memory-megabytes :db.type/long]
         [:simmis.organization/program-megabytes :db.type/long]
         [:simmis.room/program-megabytes :db.type/long]
         ;; Attachments made in a room so far. It outlives them, so a detached
         ;; and reattached Memory never gets an earlier generation back.
         [:simmis.room/attached :db.type/long]
         ;; A temporary join and departure can leave the same set of people.
         [:simmis.room/roster :db.type/long]
         [:simmis.grant/generation :db.type/long]
         [:simmis.party/status :db.type/keyword]     ; :active | :suspended
         [:simmis.party/handle :db.type/string :db.unique/identity] ; without the @
         ;; Moves on suspension and restoration. Work admitted and sessions
         ;; opened under an older epoch stay ended.
         [:simmis.party/epoch :db.type/long]
         ;; Each private selection has independent consent, even after disconnect.
         [:simmis.mail/generation :db.type/long]
         [:simmis.mail/window :db.type/long]
         [:simmis.mail/epoch :db.type/long]
         [:simmis.mail/connected? :db.type/boolean]
         [:simmis.mail/revision :db.type/uuid]
         ;; An unused invitation. Only the hash of its secret is kept.
         [:simmis.party/invite :db.type/string :db.unique/identity]
         [:simmis.party/invite-until :db.type/instant]
         ;; Lets a program such as Git act as this person. Only the hash of its
         ;; secret is kept. It ends with the epoch it was made in.
         [:simmis.token/id :db.type/uuid :db.unique/identity]
         [:simmis.token/person :db.type/ref]
         [:simmis.token/secret-hash :db.type/string :db.unique/identity]
         [:simmis.token/name :db.type/string]
         [:simmis.token/epoch :db.type/long]
         [:simmis.token/created :db.type/instant]
         [:simmis.token/until :db.type/instant]
         ;; A browser that stays signed in. Only the hash of its cookie is kept.
         [:simmis.browser/secret-hash :db.type/string :db.unique/identity]
         [:simmis.browser/person :db.type/ref]
         [:simmis.browser/epoch :db.type/long]
         [:simmis.browser/until :db.type/instant]
         ;; A credential for another service belongs to one person. Only the
         ;; host can open its envelope. A revision is fresh on each replacement.
         [:simmis.github/id :db.type/uuid :db.unique/identity]
         [:simmis.github/person :db.type/ref]
         [:simmis.github/epoch :db.type/long]
         [:simmis.github/name :db.type/string]
         [:simmis.github/revision :db.type/uuid]
         [:simmis.github/sealed :db.type/string]
         [:simmis.memory/ownership :db.type/uuid]
         ;; Private approvals must not survive even a temporary room grant.
         [:simmis.memory/last-attachment :db.type/uuid]
         ;; Moves when this person loses rights in this one room, so that being
         ;; removed and added again does not revive work from before.
         [:simmis.membership/id :db.type/uuid :db.unique/identity]
         [:simmis.membership/person :db.type/ref]
         [:simmis.membership/epoch :db.type/long]
         ;; Somebody asked that a large file of a Memory is erased for good. The row goes
         ;; once that is done or withdrawn, and with it the name of the file.
         [:simmis.erasure/id :db.type/uuid :db.unique/identity]
         [:simmis.erasure/key :db.type/string :db.unique/identity] ; Memory and file
         [:simmis.erasure/memory :db.type/ref]
         [:simmis.erasure/oid :db.type/string]
         [:simmis.erasure/path :db.type/string]
         [:simmis.erasure/size :db.type/long]
         [:simmis.erasure/by :db.type/ref]
         [:simmis.erasure/at :db.type/instant]
         [:simmis.erasure/status :db.type/keyword] ; :asked | :approved | :refused
         [:simmis.erasure/decided-by :db.type/ref]
         [:simmis.memory/git? :db.type/boolean]      ; somebody has used Git with it
         ;; Grouping only. A parent never confers access.
         [:simmis.room/parent :db.type/ref]
         [:simmis.memory/parent :db.type/ref]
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

;; Cover every namespace read by view, including changes outside change!.
;; Financial statements and usage are separate projections.
(def ^:private view-selector
  {:namespaces #{"party" "room" "system" "grant" "simmis.organization" "simmis.room"
                 "simmis.party" "simmis.memory" "simmis.grant" "simmis.membership"}})

(defn view-token
  "An opaque certificate for view on this db. Never authority by itself."
  [db]
  (deps/token db ::view view-selector))

(defn same-view?
  "Can a directory prepared on before be reused on after?"
  [before after]
  (or (identical? before after)
      (deps/valid? (view-token before) after ::view view-selector)))

(defn install! [conn]
  (let [db @conn
        missing (remove #(d/entity db [:db/ident (:db/ident %)]) schema)]
    (when (or (seq missing) (not (view-token db)))
      (d/transact conn {:tx-data (vec missing)
                        :tx-options {:track-dependencies {::view view-selector}}})))
  (credit/install! conn)
  (usage/install! conn))

(def levels
  "What an attachment lets every member of the room do with the Memory."
  {:read #{:read} :propose #{:read :propose} :write #{:read :propose :decide}})

(def ^:private permission->level {:read :read :propose :propose :read-write :write})
(def ^:private level->permission (into {} (map (juxt val key)) permission->level))

(def ^:private self [:simmis.organization/key :self])

(defn- refuse! [reason] (throw (ex-info (name reason) {:reason reason})))
(defn- check [ok reason] (when-not ok (refuse! reason)))

(defn secret
  "A new random secret to give to one person."
  []
  (let [bytes (byte-array 32)]
    (.nextBytes (java.security.SecureRandom.) bytes)
    (.encodeToString (.withoutPadding (java.util.Base64/getUrlEncoder)) bytes)))

(defn digest
  "How the secret of an invitation or access token is stored. It is long and random, so a plain
   hash is enough."
  [text]
  (when (string? text)
    (.formatHex (java.util.HexFormat/of)
                (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))

(defn- person [db id] (when (uuid? id) (d/entity db [:party/id id])))
(defn- room [db id] (when (uuid? id) (d/entity db [:room/id id])))
(defn- memory [db id]
  (when-let [m (when (uuid? id) (d/entity db [:system/id id]))]
    (when (= :repo (:system/type m)) m)))

(defn active? [db id]
  (let [p (person db id)]
    (boolean (and p (= :human (:party/type p)) (= :active (:simmis.party/status p))))))

(defn joined?
  "Whether this person has set a password. Until then an admin holds, or can
   renew, the link that signs in as them. So nothing private may be shared
   with them yet."
  [db id]
  (some? (:party/password-hash (person db id))))

(defn admin? [db id]
  (and (active? db id) (= :admin (:party/role (person db id)))))

(defn- owns? [entity attr id] (= id (:party/id (attr entity))))
(defn- member? [db r id]
  ;; Test the exact reference in this value. A partial EAVT key would
  ;; match other members, so both entities must be present.
  (let [rid (:db/id r) pid (:db/id (person db id))]
    (boolean (and rid pid (seq (d/datoms db :eavt rid :room/parties pid))))))

(defn- grants-of [db where id]
  (map #(d/entity db %)
       (d/q (into '[:find [?g ...] :in $ ?id :where] where) db id)))

(defn- memory-grants [db id]
  (grants-of db '[[?s :system/id ?id] [?g :grant/system ?s]] id))
(defn- room-grants [db id]
  (grants-of db '[[?r :room/id ?id] [?g :grant/room ?r]] id))

(defn- grant-rights
  "A room's own Memory follows the room: its owner decides, also what is hidden
   from everybody, and members propose.
   Any other attachment gives every member the attached level."
  [db g id]
  (let [r (:grant/room g)]
    (when (member? db r id)
      (if (= :owner (:grant/permission g))
        (if (owns? r :room/owner id) (conj (levels :write) :hide) (levels :propose))
        (levels (permission->level (:grant/permission g)))))))

(defn memory-rights
  "The union of owning the Memory and every room path that reaches it."
  [db actor id]
  (let [m (when (and (uuid? id) (active? db actor)) (d/entity db [:system/id id]))]
    (case (:system/type m)
      :repo (into (if (owns? m :system/owner actor) (conj (levels :write) :manage :hide) #{})
                  (mapcat #(grant-rights db % actor))
                  (memory-grants db id))
      ;; No file rights, including for the owner. The service also checks the
      ;; configured offer and exact generation at the point of each read.
      :conversations (if (and (owns? m :system/owner actor) (:simmis.mail/connected? m)
                              (= (:simmis.mail/epoch m) (:simmis.party/epoch (person db actor) 0)))
                       #{:read-conversations} #{})
      #{})))

(defn- home? [db id]
  (boolean (d/q '[:find ?p . :in $ ?id :where [?r :room/id ?id] [?p :simmis.party/home ?r]] db id)))

(defn- home-memory? [db id]
  (boolean (d/q '[:find ?p . :in $ ?id
                  :where [?m :system/id ?id] [?r :simmis.room/memory ?m] [?p :simmis.party/home ?r]] db id)))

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
                         (:read :contribute) (member? db r actor)
                         :manage (and (member? db r actor) (owns? r :room/owner actor))
                         false))
               :memory (contains? (memory-rights db actor id) action)
               false))))))

;; Commands. Each builder receives the value being changed.

(defn- membership [room-id person-id] (hasch/uuid [::membership room-id person-id]))

(defn membership-epoch [db room-id person-id]
  (or (:simmis.membership/epoch (d/entity db [:simmis.membership/id (membership room-id person-id)])) 0))

(defn- membership+ [db room-id person-id]
  {:simmis.membership/id (membership room-id person-id) :simmis.membership/person [:party/id person-id]
   :simmis.membership/epoch (inc (membership-epoch db room-id person-id))})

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

(def reserved-handles
  "Names of the room's own voices. `var` is everyone's first assistant."
  #{"guide" "team" "everyone" "var"})

(defn handle?
  "Whether a person goes by this handle, written without the @."
  [db s]
  (some? (d/entity db [:simmis.party/handle s])))

(defn- handle
  "A free handle derived from a name. People share one namespace, so a mention
   means the same person in every room."
  [db name]
  (let [base (-> (java.text.Normalizer/normalize name java.text.Normalizer$Form/NFD)
                 (str/replace #"\p{M}" "") str/lower-case
                 (str/replace #"[^a-z0-9]+" "-") (str/replace #"^[^a-z]+|-+$" ""))
        base (if (seq base) (str/replace (subs base 0 (min 24 (count base))) #"-+$" "") "person")]
    (some #(when-not (or (reserved-handles %) (handle? db %)) %)
          (cons base (map #(str base "-" %) (iterate inc 2))))))

(defn room-model
  "The model route new rooms start with, or nil."
  [db]
  (:simmis.organization/room-model (d/entity db self)))

(defn- new-room [db id memory title owner type]
  [{:db/id "memory" :system/id memory :system/type :repo :system/name title
    :system/scope (str "memory-" memory) :system/created (java.util.Date.)
    :system/owner [:party/id owner]}
   (cond-> {:db/id "room" :room/id id :room/slug (str id) :room/name title :room/type type
            :room/created (java.util.Date.) :room/owner [:party/id owner]
            :room/parties [[:party/id owner]] :simmis.room/memory "memory" :simmis.room/attached 1
            :room/default-repository "memory"}
     (room-model db) (assoc :simmis.room/start-model (room-model db)))
   {:grant/id (random-uuid) :grant/room "room" :grant/system "memory"
    :simmis.grant/generation 1 :grant/permission :owner :grant/created (java.util.Date.)}])

(defn- invitation [{:keys [secret-hash until]}]
  (check (and (string? secret-hash) (inst? until)) :invalid)
  {:simmis.party/invite secret-hash :simmis.party/invite-until until})

(defn- new-person [db {:keys [id home memory name role password-hash invite] :as request}]
  (let [address (email (:email request))]
    ;; Email and ids are identities. Writing an existing one would update that
    ;; person, so an account must be refused here rather than upserted.
    (check (and (every? uuid? [id home memory]) (apply distinct? [id home memory])) :invalid)
    (check (not (or (person db id) (d/entity db [:party/email address]))) :conflict)
    (check (contains? #{:admin :user} role) :invalid)
    (let [party (cond-> {:party/id id :party/type :human :party/email address
                         :party/display-name (text name 80) :party/role role
                         :party/created (java.util.Date.)
                         :simmis.party/handle (handle db name)
                         :simmis.party/status :active :simmis.party/epoch 0}
                  password-hash (assoc :party/password-hash password-hash)
                  invite (merge (invitation invite)))]
      {:result id
       :tx (into [(assoc party :db/id "person")]
                 (map (fn [row]
                        ;; The person does not exist yet, so refer to the row
                        ;; of this transaction instead of a lookup.
                        (cond-> row
                          (:system/owner row) (assoc :system/owner "person")
                          (:room/owner row) (assoc :room/owner "person" :room/parties ["person"]))))
                 (conj (new-room db home memory "My assistants" id :personal)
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
  {:result person :tx [{:party/id person :party/role role}]})

(defmethod change :set-status [db actor {:keys [person status]}]
  (check (can? db actor :manage-people :organization) :denied)
  (check (and (is.simm.desktop.organization/person db person) (#{:active :suspended} status)) :invalid)
  (when (= status :suspended) (keep-an-admin db person))
  ;; Everything they own stays. Suspension only stops them from acting.
  {:result person
   :tx [{:party/id person :simmis.party/status status
         :simmis.party/epoch (inc (:simmis.party/epoch (is.simm.desktop.organization/person db person) 0))}]})

(defmethod change :invite [db actor {:keys [person invite]}]
  (check (can? db actor :manage-people :organization) :denied)
  (let [p (is.simm.desktop.organization/person db person)]
    (check (active? db person) :invalid)
    ;; A new link for someone who already joined would let an admin sign in as
    ;; them and read their private rooms.
    (check (nil? (:party/password-hash p)) :joined)
    {:result person :tx [(assoc (invitation invite) :party/id person)]}))

(def ^:private tokens-each 50)

(defn- live-tokens [db id]
  (->> (d/q '[:find [?t ...] :in $ ?id :where [?p :party/id ?id] [?t :simmis.token/person ?p]] db id)
       (map #(d/entity db %))
       (filter #(and (= (:simmis.token/epoch %) (:simmis.party/epoch (is.simm.desktop.organization/person db id) 0))
                     (.after ^java.util.Date (:simmis.token/until %) (java.util.Date.))))
       (sort-by :simmis.token/created)))

(defmethod change :create-token [db actor {:keys [command name secret-hash until]}]
  (check (can? db actor :signed-in :organization) :denied)
  (check (and (string? secret-hash) (inst? until)) :invalid)
  (check (< (count (live-tokens db actor)) tokens-each) :limit)
  {:result command
   :tx [{:simmis.token/id command :simmis.token/person [:party/id actor] :simmis.token/secret-hash secret-hash
         :simmis.token/name (text name 80) :simmis.token/epoch (:simmis.party/epoch (person db actor) 0)
         :simmis.token/created (java.util.Date.) :simmis.token/until until}]})

(defmethod change :revoke-token [db actor {:keys [token]}]
  (let [row (when (uuid? token) (d/entity db [:simmis.token/id token]))]
    (check (and row (= actor (:party/id (:simmis.token/person row)))) :denied)
    {:result token :tx [[:db/retractEntity (:db/id row)]]}))

(defn mail-connection [db actor source]
  (when (and (uuid? source) (can? db actor :signed-in :organization))
    (let [row (d/entity db [:system/id source])]
      (when (and (= :conversations (:system/type row)) (owns? row :system/owner actor)
                 (= (:simmis.mail/epoch row) (:simmis.party/epoch (person db actor) 0)))
        (cond-> {:connected? (can? db actor :read-conversations [:memory source])
                 :revision (:simmis.mail/revision row) :generation (:simmis.mail/generation row)}
          (pos-int? (:simmis.mail/window row)) (assoc :window (:simmis.mail/window row)))))))

(defmethod change :select-mail [db actor {:keys [command source revision connect window]}]
  (check (can? db actor :signed-in :organization) :denied)
  (check (and (uuid? source) (boolean? connect) (or (nil? window) (pos-int? window))) :invalid)
  (let [prior (d/entity db [:system/id source])
        current (mail-connection db actor source)]
    (check (or (nil? prior) (and (= :conversations (:system/type prior)) (owns? prior :system/owner actor))) :denied)
    (check (and (= revision (:revision current)) (not= connect (boolean (:connected? current)))) :stale)
    {:result command
     :tx [{:system/id source :system/type :conversations :system/owner [:party/id actor]
           :simmis.mail/connected? connect :simmis.mail/revision command
           ;; Zero is the default offer without mailbox history.
           :simmis.mail/window (or window 0)
           :simmis.mail/generation (inc (or (:simmis.mail/generation prior) 0))
           :simmis.mail/epoch (:simmis.party/epoch (person db actor) 0)}]}))

(defn github-connection [db actor id]
  (when-let [row (when (uuid? id) (d/entity db [:simmis.github/id id]))]
    (when (and (can? db actor :signed-in :organization)
               (= actor (:party/id (:simmis.github/person row)))
               (= (:simmis.github/epoch row) (:simmis.party/epoch (person db actor) 0)))
      row)))

(defn github-connections [db actor]
  (->> (d/q '[:find [?id ...] :in $ ?actor
              :where [?p :party/id ?actor] [?c :simmis.github/person ?p] [?c :simmis.github/id ?id]] db actor)
       (keep #(github-connection db actor %))
       (sort-by :simmis.github/name)
       (mapv (fn [row] {:id (str (:simmis.github/id row)) :name (:simmis.github/name row)
                        :revision (str (:simmis.github/revision row))}))))

(defmethod change :save-github [db actor {:keys [command connection revision name sealed]}]
  (check (can? db actor :signed-in :organization) :denied)
  (check (string? sealed) :invalid)
  (if connection
    (check (and revision (= revision (:simmis.github/revision (github-connection db actor connection)))) :stale)
    (let [current (github-connections db actor)]
      (check (and (nil? revision) (< (count current) tokens-each)) :limit)
      (check (not-any? #{(text name 80)} (map :name current)) :conflict)))
  {:result (or connection command)
   :tx [{:simmis.github/id (or connection command) :simmis.github/person [:party/id actor]
         :simmis.github/epoch (:simmis.party/epoch (person db actor) 0)
         :simmis.github/name (text name 80) :simmis.github/sealed sealed
         :simmis.github/revision command}]})

(defmethod change :remove-github [db actor {:keys [connection revision]}]
  (let [row (github-connection db actor connection)]
    (check (and row (= revision (:simmis.github/revision row))) :stale)
    {:result connection :tx [[:db/retractEntity (:db/id row)]]}))

(defn ownership [db memory-id]
  (or (:simmis.memory/ownership (memory db memory-id)) memory-id))

(defn private-file-destination
  "A standalone file Memory owned by this person with no room grants."
  [db actor id]
  (when (and (can? db actor :manage [:memory id]) (empty? (memory-grants db id)))
    (let [m (memory db id)]
      {:title (:system/name m) :ownership (ownership db id)
       :last-attachment (:simmis.memory/last-attachment m)})))

(defmethod change :change-credit [db actor {:keys [command microdollars]}]
  (check (can? db actor :manage-people :organization) :denied)
  (check (int? microdollars) :invalid)
  {:result (:simmis.organization/id (d/entity db self)) :tx (credit/change-tx db command microdollars)})

(defmethod change :set-allowance [db actor {:keys [person microdollars]}]
  (check (can? db actor :manage-people :organization) :denied)
  (check (if person (or (nil? microdollars) (nat-int? microdollars)) (nat-int? microdollars)) :invalid)
  (let [p (when person (is.simm.desktop.organization/person db person))]
    (check (or (nil? person) p) :invalid)
    {:result (or person (:simmis.organization/id (d/entity db self)))
     :tx (cond
           (nil? person) [{:simmis.organization/key :self :simmis.organization/allowance microdollars}]
           microdollars [{:party/id person :simmis.party/allowance microdollars}]
           ;; Back to what everyone gets.
           (:simmis.party/allowance p) [[:db/retract (:db/id p) :simmis.party/allowance (:simmis.party/allowance p)]]
           :else [])}))

(defmethod change :set-default-model [db actor {:keys [route]}]
  (check (can? db actor :manage-people :organization) :denied)
  {:result (:simmis.organization/id (d/entity db self))
   :tx (cond
         (not= "off" route) [{:simmis.organization/key :self :simmis.organization/room-model (text route 120)}]
         (room-model db) [[:db/retract self :simmis.organization/room-model (room-model db)]]
         :else [])})

(defn programs?
  "Whether rooms may run programs on this server."
  [db]
  (boolean (:simmis.organization/programs? (d/entity db self))))

(defn programs
  "The names of the programs that agents may run in a room now."
  [db id]
  (if (programs? db)
    (into #{} (remove str/blank?) (str/split (:simmis.room/programs (room db id) "") #" "))
    #{}))

(defn image
  "The name of the image that a room has its programs from, empty for those of the server."
  [db id]
  (:simmis.room/image (room db id) ""))

(defn any-site?
  "Whether owners may let the programs of their rooms reach any site."
  [db]
  (boolean (:simmis.organization/any-site? (d/entity db self))))

(defmethod change :allow-programs [db actor {:keys [enabled any-site?]}]
  (check (can? db actor :manage-people :organization) :denied)
  (check (boolean? enabled) :invalid)
  {:result (:simmis.organization/id (d/entity db self))
   :tx [(cond-> {:simmis.organization/key :self :simmis.organization/programs? enabled}
          (some? any-site?) (assoc :simmis.organization/any-site? any-site?))]})

(def networks
  "What programs may reach outside, each with what the ones before it have: nothing, packages of PyPI,
   npm, Maven Central and Clojars, sites that the owner names, or any site."
  ["off" "packages" "sites" "any"])

(defn network
  "What the programs of a room may reach now: `:reach`, one of `networks`, and the `:sites` that its owner
   named. Packages unless the owner chose."
  [db id]
  (let [{:simmis.room/keys [network sites]} (room db id)]
    {:reach (cond (nil? network) "packages"
                  (and (= "any" network) (not (any-site? db))) "sites"
                  :else network)
     :sites (into [] (remove str/blank?) (str/split (or sites "") #" "))}))

(defmethod change :set-network [db actor {:keys [reach sites] id :room}]
  (check (can? db actor :manage [:room id]) :denied)
  (check (some #{reach} networks) :invalid)
  (check (or (not= "any" reach) (any-site? db)) :denied)
  ;; names, not addresses, which are for the server's own network
  (check (and (<= (count sites) 50) (every? #(re-matches #"(\*\.)?([a-z0-9-]{1,63}\.)+[a-z][a-z0-9-]{1,62}" %) sites)) :invalid)
  {:result id :tx [(cond-> {:room/id id :simmis.room/network reach}
                     sites (assoc :simmis.room/sites (str/join " " (distinct sites))))]})

(defmethod change :set-programs [db actor {:keys [programs image] id :room}]
  (check (can? db actor :manage [:room id]) :denied)
  (check (and (<= (count programs) 8) (every? #(re-matches #"[a-z]{1,20}" %) programs)) :invalid)
  (check (or (nil? image) (re-matches #"([a-z0-9][a-z0-9-]{0,39})?" image)) :invalid)
  (check (or (empty? programs) (programs? db)) :denied)
  {:result id :tx [(cond-> {:room/id id :simmis.room/programs (str/join " " (sort (distinct programs)))}
                     image (assoc :simmis.room/image image))]})

(defmethod change :set-room-limit [db actor {:keys [microdollars] id :room}]
  (check (can? db actor :manage [:room id]) :denied)
  (check (or (nil? microdollars) (nat-int? microdollars)) :invalid)
  (let [now (:simmis.room/monthly-limit (room db id))]
    {:result id
     :tx (cond microdollars [{:room/id id :simmis.room/monthly-limit microdollars}]
               now [[:db/retract [:room/id id] :simmis.room/monthly-limit now]]
               :else [])}))

(def ^:private memory-attributes
  ;; what holds memory -> [the limit of every room, that of one]
  {:heap [:simmis.organization/room-megabytes :simmis.room/memory-megabytes]
   :programs [:simmis.organization/program-megabytes :simmis.room/program-megabytes]})

(defn each-room-memory
  "Megabytes that each room may keep, in its code (`:heap`) or its `:programs`. nil is the
   default of the server."
  [db of]
  (get (d/entity db self) (first (memory-attributes of))))

(defn room-memory
  "The limit of `:each` room, and `:own` if this one has a limit of its own."
  [db id of]
  {:each (each-room-memory db of)
   :own (get (d/entity db [:room/id id]) (second (memory-attributes of)))})

(defmethod change :set-room-memory [db actor {:keys [megabytes of] id :room :or {of :heap}}]
  (check (can? db actor :manage-people :organization) :denied)
  (check (and (memory-attributes of) (or (nil? megabytes) (pos-int? megabytes))) :invalid)
  (check (or (nil? id) (room db id)) :missing)
  (let [[each own] (memory-attributes of)
        [lookup attr] (if id [[:room/id id] own] [self each])
        now (get (d/entity db lookup) attr)]
    {:result (or id (:simmis.organization/id (d/entity db self)))
     :tx (cond megabytes [(conj {attr megabytes} lookup)]
               now [[:db/retract lookup attr now]]
               :else [])}))

(defn- grouped [db actor kind attr parent tx]
  (check (or (nil? parent) (can? db actor :read [kind parent])) :denied)
  (cond-> tx parent (assoc-in [0 attr] [(case kind :room :room/id :memory :system/id) parent])))

(def ^:private rooms-each
  "Every room keeps stores open and takes a while to start."
  50)

(defn- owned-rooms [db id]
  (or (d/q '[:find (count ?r) . :in $ ?id :where [?p :party/id ?id] [?r :room/owner ?p]] db id) 0))

(defmethod change :create-room [db actor {:keys [id memory title parent]}]
  (check (can? db actor :create-room :organization) :denied)
  (check (and (uuid? id) (uuid? memory) (not= id memory)) :invalid)
  (check (not (or (room db id) (d/entity db [:system/id memory]))) :conflict)
  (check (< (owned-rooms db actor) rooms-each) :room-limit)
  {:result id
   ;; The room row is second: its own Memory comes first.
   :tx (let [[own room & more] (new-room db id memory (text title 120) actor :project)]
         (into [own] (concat (grouped db actor :room :simmis.room/parent parent [room]) more)))})

(defmethod change :create-memory [db actor {:keys [id title parent]}]
  (check (can? db actor :create-memory :organization) :denied)
  (check (uuid? id) :invalid)
  (check (not (d/entity db [:system/id id])) :conflict)
  {:result id
   :tx (grouped db actor :memory :simmis.memory/parent parent
                [{:system/id id :system/type :repo :system/name (text title 120)
                  :system/scope (str "memory-" id) :system/owner [:party/id actor]
                  :system/created (java.util.Date.)}])})

(defmethod change :rename [db actor {:keys [resource title]}]
  (check (can? db actor :manage resource) :denied)
  (let [[kind id] resource]
    {:result id
     :tx [(case kind
            :room {:room/id id :room/name (text title 120)}
            :memory {:system/id id :system/name (text title 120)})]}))

(defn- roster+ [db id]
  [:db/add [:room/id id] :simmis.room/roster (inc (:simmis.room/roster (room db id) 0))])

(defmethod change :add-member [db actor {:keys [person] id :room}]
  (check (can? db actor :manage [:room id]) :denied)
  ;; A private assistants room is never shared, not even by its owner.
  (check (not (home? db id)) :private)
  (check (active? db person) :invalid)
  (check (joined? db person) :not-joined)
  {:result id :tx (if (member? db (room db id) person)
                    []
                    [[:db/add [:room/id id] :room/parties [:party/id person]]
                     (roster+ db id)])})

(defmethod change :remove-member [db actor {:keys [person] id :room}]
  ;; The owner removes anyone else. Anyone may leave.
  (check (or (can? db actor :manage [:room id])
             (and (= actor person) (can? db actor :read [:room id]))) :denied)
  (check (not (owns? (room db id) :room/owner person)) :owner)
  (check (member? db (room db id) person) :invalid)
  {:result id :tx [[:db/retract [:room/id id] :room/parties [:party/id person]]
                   (roster+ db id)
                   (membership+ db id person)]})

(defn- attachment [db room-id memory-id]
  (some #(when (= memory-id (:system/id (:grant/system %))) %) (room-grants db room-id)))

(defn attached-level
  "The file permission lent to a room, or nil."
  [db room-id memory-id]
  (when (memory db memory-id)
    (permission->level (:grant/permission (attachment db room-id memory-id)))))

(defn- attach [db id system level prior]
  (let [generation (inc (:simmis.room/attached (room db id) 0))]
    (check (not= :owner (:grant/permission prior)) :invalid)
    {:result id
     :tx (into (if prior [[:db/retractEntity (:db/id prior)]] [])
               ;; Replacing or reattaching never resumes old work.
               [{:grant/id (random-uuid) :grant/room [:room/id id] :grant/system system
                 :simmis.grant/generation generation
                 :grant/permission (level->permission level) :grant/created (java.util.Date.)}
                {:room/id id :simmis.room/attached generation}])}))

(defmethod change :attach [db actor {:keys [level] id :room memory :memory}]
  ;; Sharing needs both sides: the Memory is yours and you are in the room.
  (check (and (can? db actor :manage [:memory memory]) (can? db actor :contribute [:room id])) :denied)
  (check (not (home-memory? db memory)) :private)
  (check (levels level) :invalid)
  (update (attach db id [:system/id memory] level (attachment db id memory)) :tx conj
          [:db/add [:system/id memory] :simmis.memory/last-attachment (random-uuid)]))

(defn- attach-selection [db actor {:keys [command room] :as request} kind]
  ;; Host only. The command ID names a new selection. Never record source
  ;; identifiers, reader lists or any mail in the organization command log.
  (check (= #{:op :command :room} (set (keys request))) :invalid)
  (check (can? db actor :manage [:room room]) :denied)
  (check (not (home? db room)) :private)
  (check (not (d/entity db [:system/id command])) :conflict)
  (update (attach db room "selection" :read nil) :tx conj
          {:db/id "selection" :system/id command :system/type kind
           :system/owner [:party/id actor] :system/created (java.util.Date.)}))

(defmethod change :attach-conversation [db actor request]
  (attach-selection db actor request :conversation-selection))

(defmethod change :attach-mirror [db actor request]
  (attach-selection db actor request :mirror-selection))

(defmethod change :detach [db actor {id :room memory :memory}]
  (check (or (can? db actor :manage [:memory memory]) (can? db actor :manage [:room id])) :denied)
  (let [prior (attachment db id memory)]
    (check (and prior (not= :owner (:grant/permission prior))) :invalid)
    {:result id
     :tx (cond-> [[:db/retractEntity (:db/id prior)]]
           ;; The room falls back to its own Memory.
           (= memory (:system/id (:room/default-repository (room db id))))
           (conj [:db/add [:room/id id] :room/default-repository (:db/id (:simmis.room/memory (room db id)))]))}))

(defmethod change :set-default [db actor {id :room memory-id :memory}]
  (check (can? db actor :manage [:room id]) :denied)
  (check (and (memory db memory-id) (attachment db id memory-id)) :invalid)
  {:result id :tx [[:db/add [:room/id id] :room/default-repository [:system/id memory-id]]]})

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
    (check (joined? db person) :not-joined)
    ;; A room's own Memory changes hands with the room.
    (check (not (and (= kind :memory) (some #(= :owner (:grant/permission %)) (memory-grants db id)))) :invalid)
    {:result id
     :tx (concat [[:db/add (:db/id entity) attr [:party/id person]]
                  [:db/add (:db/id (if (= kind :room) (:simmis.room/memory entity) entity))
                   :simmis.memory/ownership (random-uuid)]]
                 (when (= kind :room)
                   (cons [:db/add (:db/id (:simmis.room/memory entity)) :system/owner [:party/id person]]
                         (map #(membership+ db id %) (distinct [owner person])))))}))

(defmethod change :ask-erasure [db actor {:keys [command memory oid path size]}]
  (check (can? db actor :hide [:memory memory]) :denied)
  (check (and (string? oid) (string? path) (int? size)) :invalid)
  (let [key (str memory "/" oid) prior (d/entity db [:simmis.erasure/key key])]
    (check (contains? #{nil :refused} (:simmis.erasure/status prior)) :unchanged)
    {:result command
     :tx (cond->> [{:db/id "erasure" :simmis.erasure/id command :simmis.erasure/key key :simmis.erasure/memory [:system/id memory]
                    :simmis.erasure/oid oid :simmis.erasure/path path :simmis.erasure/size size
                    :simmis.erasure/by [:party/id actor] :simmis.erasure/at (java.util.Date.) :simmis.erasure/status :asked}]
           prior (into [[:db/retractEntity (:db/id prior)]]))}))

(defmethod change :decide-erasure [db actor {:keys [erasure decision]}]
  (let [{:simmis.erasure/keys [memory status by] :as row} (when (uuid? erasure) (d/entity db [:simmis.erasure/id erasure]))]
    (check row :missing)
    (case decision
      :withdrawn (do (check (can? db actor :hide [:memory (:system/id memory)]) :denied)
                     (check (not= :approved status) :decided)
                     {:result erasure :tx [[:db/retractEntity (:db/id row)]]})
      (:approved :refused)
      (do (check (can? db actor :manage-people :organization) :denied)
          (check (or (= :asked status) (= decision status)) :decided)
          ;; Only for somebody who may still ask for it.
          (check (or (= :refused decision) (can? db (:party/id by) :hide [:memory (:system/id memory)])) :stale)
          {:result erasure :tx [{:db/id (:db/id row) :simmis.erasure/status decision :simmis.erasure/decided-by [:party/id actor]}]})
      (refuse! :invalid))))

(defn- erasure [row]
  (let [{:simmis.erasure/keys [id memory oid path size by at status decided-by]} row]
    {:id id :memory (:system/id memory) :title (:system/name memory) :oid oid :path path :size size
     :by (:party/display-name by) :at (inst-ms at) :status status :decided-by (:party/id decided-by)}))

(defn erasures
  "The requests to erase files for good, the oldest first: all of them for an admin or
   without an `actor`, else those about Memories whose files they may hide."
  ([db] (->> (d/q '[:find [?e ...] :where [?e :simmis.erasure/id]] db)
             (map #(erasure (d/entity db %))) (sort-by (juxt :at :id)) vec))
  ([db actor]
   (cond->> (erasures db)
     (not (admin? db actor)) (filterv #(can? db actor :hide [:memory (:memory %)])))))

(defn erased! "The host did what was approved." [conn id]
  (d/transact conn [[:db/retractEntity [:simmis.erasure/id id]]]))

(defn- recorded
  "What identifies a command, without anything that could be used to sign in, and
   without the name of a file that is to be erased."
  [request]
  (pr-str (into (sorted-map) (dissoc (cond-> request (= :ask-erasure (:op request)) (dissoc :path)) :password-hash :invite :secret-hash :until :sealed))))

(defn- command [db actor {:keys [command] :as request}]
  (check (uuid? command) :invalid)
  (let [{:keys [result tx]} (change db actor request)]
    (concat tx
            [{:simmis.organization/key :self
              :simmis.organization/version (inc (:simmis.organization/version (d/entity db self) 0))}
             {:simmis.audit/id command :simmis.audit/op (:op request) :simmis.audit/actor actor
              :simmis.audit/result result :simmis.audit/at (java.util.Date.)
              :simmis.audit/request (recorded request)}])))

(defn- receipt [db actor {:keys [command] :as request}]
  (when-let [row (when (uuid? command) (d/entity db [:simmis.audit/id command]))]
    (check (and (= actor (:simmis.audit/actor row))
                (= (recorded request) (:simmis.audit/request row))) :conflict)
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

(defn people?
  "Whether this organization has been set up."
  [db]
  (some? (d/q '[:find ?p . :where [?p :party/type :human]] db)))

(defn bootstrap!
  "Create the first admin. Refused as soon as any person exists."
  [conn request]
  (d/transact conn
    [[:db.fn/call (fn [db]
                    (check (not (people? db)) :initialized)
                    (cons {:simmis.organization/key :self :simmis.organization/id (random-uuid)
                           :simmis.organization/version 1}
                          (:tx (new-person db (assoc request :role :admin)))))]])
  (:id request))

(defn invited?
  "The person this unused, unexpired invitation is for, or nil."
  [db secret-hash]
  (when-let [p (when (string? secret-hash) (d/entity db [:simmis.party/invite secret-hash]))]
    (when (and (active? db (:party/id p))
               (.after ^java.util.Date (:simmis.party/invite-until p) (java.util.Date.)))
      p)))

(defn join!
  "Set the first password of the person holding this invitation, once."
  [conn secret-hash password-hash]
  (let [invited (fn [db] (let [p (invited? db secret-hash)] (check p :denied) p))
        id (:party/id (invited @conn))]
    (d/transact conn
      [[:db.fn/call (fn [db]
                      (let [p (invited db)]
                        [[:db/retract (:db/id p) :simmis.party/invite secret-hash]
                         [:db/retract (:db/id p) :simmis.party/invite-until (:simmis.party/invite-until p)]
                         [:db/add (:db/id p) :party/password-hash password-hash]]))]])
    id))

(defn account
  "The active person signing in with this email, with the stored hash. For the
   host only."
  [db address]
  (when-let [p (when (string? address) (d/entity db [:party/email (str/lower-case (str/trim address))]))]
    (when (active? db (:party/id p))
      {:id (:party/id p) :name (:party/display-name p) :password-hash (:party/password-hash p)})))

(defn address "Where to write to a person." [db id] (:party/email (person db id)))

(defn password-hash [db id] (:party/password-hash (person db id)))

(defn- browsers [db id]
  (->> (d/q '[:find [?b ...] :in $ ?id :where [?p :party/id ?id] [?b :simmis.browser/person ?p]] db id)
       (map #(d/entity db %))))

(defn set-password!
  "Replace a password. `prior` is the hash the person just proved to know. No browser stays signed
   in with the old one."
  [conn id prior password-hash]
  (d/transact conn [[:db.fn/call (fn [db]
                                   (check (and (active? db id) (some? prior)
                                               (= prior (:party/password-hash (person db id)))) :denied)
                                   (into [{:party/id id :party/password-hash password-hash}]
                                         (map (fn [b] [:db/retractEntity (:db/id b)])) (browsers db id)))]])
  id)

(def ^:private browsers-each 20)

(defn- lasting?
  "Whether a browser may still sign in as its person."
  [db {:simmis.browser/keys [person epoch until]}]
  (and (active? db (:party/id person)) (= epoch (:simmis.party/epoch person 0))
       (.after ^java.util.Date until (java.util.Date.))))

(defn remember-browser!
  "Let the browser with this secret sign in as `id` until then. `password-hash` is what the person
   just proved to know. Whoever uses more browsers signs in again on the one that would end first.
   Answers nil if the password has changed since."
  [conn id password-hash secret-hash until]
  (d/transact conn
    [[:db.fn/call
      (fn [db]
        (if-not (and (active? db id) (some? password-hash) (= password-hash (:party/password-hash (person db id))))
          []
          (let [{live true ended false} (group-by #(lasting? db %) (browsers db id))
                surplus (drop (dec browsers-each) (sort-by :simmis.browser/until #(compare %2 %1) live))]
            (into [{:simmis.browser/secret-hash secret-hash :simmis.browser/person [:party/id id]
                    :simmis.browser/epoch (:simmis.party/epoch (person db id) 0)
                    :simmis.browser/until until}]
                  (map (fn [b] [:db/retractEntity (:db/id b)])) (concat ended surplus)))))]])
  (when (d/entity @conn [:simmis.browser/secret-hash secret-hash]) secret-hash))

(defn browser-account
  "The person who stays signed in with this browser as {:id :name :password-hash}, or nil. For the host only."
  [db secret-hash]
  (when-let [b (when (string? secret-hash) (d/entity db [:simmis.browser/secret-hash secret-hash]))]
    (when (lasting? db b)
      (let [p (:simmis.browser/person b)]
        {:id (:party/id p) :name (:party/display-name p) :password-hash (:party/password-hash p)}))))

(defn forget-browser! [conn secret-hash]
  (when (and secret-hash (d/entity @conn [:simmis.browser/secret-hash secret-hash]))
    (d/transact conn [[:db/retractEntity [:simmis.browser/secret-hash secret-hash]]])))

(defn tokens
  "The access tokens this person can still use, without anything secret."
  [db id]
  (mapv (fn [t] {:id (:simmis.token/id t) :name (:simmis.token/name t)
                 :created (inst-ms (:simmis.token/created t)) :until (inst-ms (:simmis.token/until t))})
        (live-tokens db id)))

(defn token-person
  "The active person who holds the token with this hash, or nil."
  [db secret-hash]
  (when-let [t (when (string? secret-hash) (d/entity db [:simmis.token/secret-hash secret-hash]))]
    (let [id (:party/id (:simmis.token/person t))]
      (when (and (active? db id) (some #(= (:db/id t) (:db/id %)) (live-tokens db id))) id))))

(defn epoch [db id] (:simmis.party/epoch (person db id) 0))

(defn room-version
  "Identify one continuous period of account and room access."
  [db actor room-id]
  {:epoch (epoch db actor) :revision (inc (membership-epoch db room-id actor))})

(defn access-revision
  "Moves whenever `id` lost rights somewhere. A client holding an older value
   must drop what it cached."
  [db id]
  (reduce + (epoch db id)
          (d/q '[:find [?n ...] :with ?m :in $ ?id
                 :where [?p :party/id ?id] [?m :simmis.membership/person ?p] [?m :simmis.membership/epoch ?n]] db id)))

(defn version [db] (:simmis.organization/version (d/entity db self)))
(defn id [db] (:simmis.organization/id (d/entity db self)))
(defn admin-ids [db] (admins db))

(defn rooms
  "Every room this instance runs. For the host only."
  [db]
  (->> (d/q '[:find [?id ...] :where [?r :simmis.room/memory] [?r :room/id ?id]] db)
       (map (fn [id]
              (let [r (room db id)]
                {:id id :title (:room/name r) :memory (:system/id (:simmis.room/memory r))
                 :owner (:party/id (:room/owner r)) :home? (home? db id)
                 :start-model (:simmis.room/start-model r)})))
       (sort-by :id) vec))

(defn serve-git!
  "Remember that somebody uses Git with this Memory."
  [conn id]
  (when-not (:simmis.memory/git? (memory @conn id))
    (d/transact conn [{:system/id id :simmis.memory/git? true}])))

(defn git-memories [db]
  (d/q '[:find [?id ...] :where [?m :simmis.memory/git? true] [?m :system/id ?id]] db))

(defn title [db id] (:room/name (room db id)))

(defn own-memory "The Memory that a room was created with." [db id] (:system/id (:simmis.room/memory (room db id))))

(defn home [db id] (:room/id (:simmis.party/home (person db id))))

(defn receipt?
  "The accepted command with this id, or nil."
  [db command]
  (when-let [row (when (uuid? command) (d/entity db [:simmis.audit/id command]))]
    {:op-name (:simmis.audit/op row) :result (:simmis.audit/result row) :by (:simmis.audit/actor row)}))

(defn reason
  "Why a change was refused. The writer may wrap the original."
  [e]
  (some (comp :reason ex-data) (take-while some? (iterate ex-cause e))))

(defn names
  "Display names of everyone who ever had an account, for attributing posts."
  [db]
  (into {} (d/q '[:find ?id ?name :where [?p :party/type :human] [?p :party/id ?id] [?p :party/display-name ?name]] db)))

(defn person-name
  "The current name of the person with this id, as a string, or nil."
  [conn id]
  (:party/display-name (person @conn (when (string? id) (parse-uuid id)))))

(defn room-owner
  "The active member who owns this room. Reading the owner should cost
   the same for a private room and one with thousands of members."
  [db id]
  (when-let [owner (:party/id (:room/owner (room db id)))]
    (when (can? db owner :manage [:room id]) owner)))

(defn room-people
  "The people in one room, by name."
  [db id]
  (let [r (room db id)]
    (->> (:room/parties r)
         (filter #(active? db (:party/id %)))
         (mapv (fn [p] {:id (:party/id p) :name (:party/display-name p) :handle (:simmis.party/handle p)
                        :owner? (owns? r :room/owner (:party/id p))}))
         (sort-by (juxt :name :id)) vec)))

(defn room-audience
  "Host-only review basis. Fixed reviews pin the roster. Following membership
   still pins the original owner's tenure and account epoch. Neither is a grant."
  ([db owner room-id] (room-audience db owner room-id :fixed))
  ([db owner room-id policy]
   (check (#{:fixed :members} policy) :invalid)
   (check (can? db owner :manage [:room room-id]) :denied)
   (check (not (home? db room-id)) :private)
   (let [r (room db room-id)
         basis {:organization (id db) :room room-id :owner owner :policy policy
                :ownership (ownership db (:system/id (:simmis.room/memory r)))}]
     (if (= :members policy)
       (assoc basis :owner-epoch (epoch db owner))
       (let [people (members r)]
         (assoc basis :roster (:simmis.room/roster r 0)
                ;; A suspended member could be restored and suspended again in between.
                :epochs (into {} (map (fn [person] [person (epoch db person)])) people)
                :readers (into #{} (filter #(active? db %)) people)))))))

(defn recheck-audience!
  "Check room eligibility against a host-retained review. Even with a standing
   audience the caller must recheck the individual reader's admitted path,
   including membership revision, and the current source."
  [db reader room-id {:keys [owner policy readers] :as reviewed}]
  (check (and (= room-id (:room reviewed))
              (can? db reader :read [:room room-id])
              (or (= :members policy) (contains? readers reader))) :denied)
  (check (= reviewed (room-audience db owner room-id policy)) :stale)
  true)

(defn conversation?
  "Whether this selection is still attached to the room. Says nothing about who may read it."
  [db room-id selection]
  (= :conversation-selection (:system/type (:grant/system (attachment db room-id selection)))))

(defn- selection-path [db reader selection {:keys [room owner] :as audience} kind interface]
  (recheck-audience! db reader room audience)
  (let [g (attachment db room selection)
        m (:grant/system g)
        target [(str selection) interface]
        rights (grant-rights db g reader)
        organization (str (id db))]
    (check (and (= kind (:system/type m))
                (owns? m :system/owner owner) (= #{:read} rights)) :denied)
    (memory/admit {:organization organization
                   :rooms {(str room) {:links {target {:generation (:simmis.grant/generation g)
                                                       :ceiling #{:read}}}}}}
                  {:organization organization :actor (str reader)
                   :grants {[(str room) target] (assoc (room-version db reader room) :rights rights)}}
                  (str room) target :read)))

(defn conversation-path
  "The one read path of a controlled selection. Only the source reader
   supplies the retained audience and checks the source before disclosure.
   A standing audience follows the members of the room. Only a caller whose
   people were told so may ask for it."
  [db reader selection {:keys [room owner policy] :as audience} & [{:keys [standing?]}]]
  (check (= (if standing? :members :fixed) policy) :denied)
  (selection-path db reader selection audience :conversation-selection :conversations))

(defn mirror-path
  "A reviewed mirror is a distinct read-only target. Its provider and
   approved revision must still be checked by the source reader."
  [db reader selection audience]
  (check (= :fixed (:policy audience)) :denied)
  (selection-path db reader selection audience :mirror-selection :mirror))

(defn open!
  "The organization of the current Dvergr home."
  []
  (doto (system/get-conn) install!))

;; What a person may see. Built from `can?`, so a listing cannot reveal more
;; than opening the thing would.

(defn- people-at [db admin?]
  (->> (d/q '[:find [?e ...] :where [?e :party/type :human] [?e :party/id]] db)
       (map #(d/entity db %))
       (filter #(or admin? (= :active (:simmis.party/status %))))
       (map #(cond-> {:id (:party/id %) :name (:party/display-name %) :handle (:simmis.party/handle %)}
               admin? (assoc :email (:party/email %) :role (:party/role %)
                             :status (:simmis.party/status %)
                             :credit (credit/usage db (:party/id %))
                             :joined? (joined? db (:party/id %)))))
       (sort-by (juxt :name :id)) vec))

(defn people
  "The directory everyone signed in can see. Only admins see account details."
  [db actor]
  (when (can? db actor :signed-in :organization)
    (people-at db (admin? db actor))))

(defn contacts
  "The shared part of the signed-in directory. Never include admin fields."
  [db]
  (people-at db false))

(defn directory
  "Rooms and Memories `actor` can open, with what they may do in each."
  [db actor]
  (when (can? db actor :signed-in :organization)
    (let [rooms (->> (d/q '[:find [?id ...] :in $ ?p :where [?e :party/id ?p] [?r :room/parties ?e] [?r :room/id ?id]] db actor)
                     (filter #(can? db actor :read [:room %])))
          owned (d/q '[:find [?id ...] :in $ ?p :where [?e :party/id ?p] [?s :system/owner ?e]
                       [?s :system/type :repo] [?s :system/id ?id]] db actor)
          ;; The file catalog never advertises a conversation, even to its owner.
          files (fn [r] (filter #(= :repo (:system/type (:grant/system %))) (room-grants db r)))
          reached (for [r rooms g (files r)] (:system/id (:grant/system g)))]
      {:rooms (->> rooms
                   (mapv (fn [id]
                           (let [r (room db id)]
                             {:id id :title (:room/name r) :personal? (home? db id)
                              :parent (let [p (:room/id (:simmis.room/parent r))]
                                        (when (and p (can? db actor :read [:room p])) p))
                              :default (:system/id (:room/default-repository r))
                              :manage? (can? db actor :manage [:room id])
                              :members (vec (sort (members r)))
                              :memory (:system/id (:simmis.room/memory r))
                              :memories (->> (files id)
                                             (mapv (fn [g] {:id (:system/id (:grant/system g)) :generation (:simmis.grant/generation g)
                                                            :rights (grant-rights db g actor)}))
                                             (sort-by :id) vec)})))
                   (sort-by (juxt (complement :personal?) :title :id)) vec)
       :memories (->> (distinct (concat owned reached))
                      (mapv (fn [id] {:id id :title (:system/name (memory db id))
                                      :parent (let [p (:system/id (:simmis.memory/parent (memory db id)))]
                                                (when (and p (seq (memory-rights db actor p))) p))
                                      :rights (memory-rights db actor id)}))
                      (sort-by (juxt :title :id)) vec)})))

(defn view
  "The catalog and scope `is.simm.memory` admits work against, for one person.
   Ids are strings there. The catalog holds only rooms this person can read, so
   nothing else can leak through it."
  [db actor]
  (when (can? db actor :signed-in :organization)
    (let [{:simmis.organization/keys [id version]} (d/entity db self)
          {:keys [rooms memories]} (directory db actor)
          paths (for [{room-id :id :keys [memories]} rooms
                      :let [version (room-version db actor room-id)]
                      m memories]
                  (assoc m :room (str room-id) :version version :target [(str (:id m)) :main]))]
      {:catalog
       (reduce (fn [c {:keys [room target generation] :as path}]
                 (let [g (attachment db (parse-uuid room) (:id path))]
                   (assoc-in c [:rooms room :links target]
                             {:generation generation
                              :ceiling (if (= :owner (:grant/permission g)) memory/actions
                                           (levels (permission->level (:grant/permission g))))})))
               {:organization (str id) :version version
                :rooms (into {} (map (fn [r] [(str (:id r)) {:title (:title r) :native (str (:memory r))
                                                             :personal? (:personal? r) :manage? (:manage? r)
                                                             :parent (some-> (:parent r) str)
                                                             :default [(str (:default r)) :main]}])) rooms)
                :memories (into {} (map (fn [m]
                                          (let [e (memory db (:id m))
                                                source (some #(when (= :owner (:grant/permission %)) (:room/id (:grant/room %)))
                                                             (memory-grants db (:id m)))]
                                            ;; The source room of a shared Memory
                                            ;; may be private to its owner.
                                            [(str (:id m)) (cond-> {:title (:title m) :manage? (contains? (:rights m) :manage)
                                                                    :parent (some-> (:parent m) str)}
                                                             (owns? e :system/owner actor) (assoc :owner (str actor))
                                                             (and source (can? db actor :read [:room source])) (assoc :source (str source)))])))
                                memories)}
               paths)
       :scope {:organization (str id) :actor (str actor)
               :grants (into {} (map (fn [{:keys [room target rights version]}]
                                       [[room target]
                                        (assoc version :rights rights)])) paths)}})))
