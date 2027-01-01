(ns is.simm.desktop.organization-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as d]
            [dvergr.system.db :as system]
            [is.simm.desktop.organization :as org]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.conversation-selection :as selection]
            [is.simm.memory :as memory]))

(def ^:dynamic *conn* nil)
(def names [:admin :admin2 :owner :member :outsider :suspended])
(def ids (into {} (map (juxt identity (fn [_] (random-uuid)))) (into names [:nobody])))
(def room (random-uuid))
(def native (random-uuid))
(def shared (random-uuid))   ; owned by :owner, attached to `room` for reading
(def private (random-uuid))  ; owned by :owner, attached nowhere

(defn- account [k]
  {:id (ids k) :home (random-uuid) :memory (random-uuid) :name (name k)
   :email (str (name k) "@example.invalid") :role (if (#{:admin :admin2} k) :admin :user)})

(defn- joined [k] (cond-> (account k) (not (#{:outsider :nobody} k)) (assoc :password-hash "set")))

(defn- run! [k op & {:as args}]
  (org/change! *conn* (ids k) (merge {:op op :command (random-uuid)} args)))

(defn- reason [f]
  (try (f) :accepted
       (catch Exception e (or (some (comp :reason ex-data) (take-while some? (iterate ex-cause e))) e))))

(defmacro refused [why & body] `(is (= ~why (reason (fn [] ~@body)))))

(defn- home [k] (:id (first (filter :personal? (:rooms (org/directory @*conn* (ids k)))))))
(defn- can? [k action resource] (org/can? @*conn* (ids k) action resource))

(use-fixtures :each
  (fn [test]
    (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
      (d/create-database config)
      (let [conn (d/connect config)]
        (try
          (d/transact conn system/schema)
          (org/install! conn)
          (org/install! conn)
          (binding [*conn* conn]
            (org/bootstrap! conn (joined :admin))
            (doseq [k (rest names)] (run! :admin :add-person :id (ids k) (dissoc (joined k) :id)))
            (run! :owner :create-room :id room :memory native :title "Project")
            (run! :owner :create-memory :id shared :title "Shared")
            (run! :owner :create-memory :id private :title "Private")
            (run! :owner :add-member :room room :person (ids :member))
            (run! :owner :add-member :room room :person (ids :suspended))
            (run! :owner :attach :room room :memory shared :level :read)
            (run! :admin :set-status :person (ids :suspended) :status :suspended)
            (test))
          (finally (d/release conn) (d/delete-database config)))))))

;; Every principal against every action of every resource. Anything not listed
;; must be refused, so a widened rule fails here.
(def allowed
  {:organization {:signed-in #{:admin :admin2 :owner :member :outsider}
                  :create-room #{:admin :admin2 :owner :member :outsider}
                  :create-memory #{:admin :admin2 :owner :member :outsider}
                  :manage-people #{:admin :admin2}}
   [:room room] {:read #{:owner :member} :contribute #{:owner :member} :manage #{:owner}}
   [:memory native] {:read #{:owner :member} :propose #{:owner :member} :decide #{:owner} :manage #{:owner}}
   [:memory shared] {:read #{:owner :member} :propose #{:owner} :decide #{:owner} :manage #{:owner}}
   [:memory private] {:read #{:owner} :propose #{:owner} :decide #{:owner} :manage #{:owner}}
   [:room (random-uuid)] {} [:memory (random-uuid)] {} [:memory room] {} [:room native] {}
   [:drive room] {} :admin {} nil {}})

(deftest every-principal-action-and-resource
  (doseq [[resource actions] allowed
          action [:signed-in :create-room :create-memory :manage-people :read :contribute
                  :propose :decide :manage :unknown nil]
          who (keys ids)]
    (is (= (contains? (get actions action #{}) who) (can? who action resource))
        (pr-str who action resource)))
  (is (not (org/can? @*conn* nil :signed-in :organization)))
  (is (not (org/can? @*conn* (str (ids :owner)) :read [:room room]))))

(deftest admins-cannot-reach-private-content
  (doseq [k (remove #{:suspended} names)]
    (testing (str "private room of " k)
      (is (= #{k} (set (filter #(can? % :read [:room (home k)]) names))))))
  (testing "no command gives an admin a way in"
    (let [owner-home (home :owner)]
      (doseq [target [room owner-home]]
        (refused :denied (run! :admin :add-member :room target :person (ids :admin))))
      (doseq [m [native shared private]]
        (refused :denied (run! :admin :attach :room (home :admin) :memory m :level :read)))
      (refused :denied (run! :admin :transfer :resource [:room room] :person (ids :admin)))
      ;; Suspending the owner first must not help.
      (run! :admin :set-status :person (ids :owner) :status :suspended)
      (doseq [r [[:room room] [:memory shared] [:memory private]]]
        (refused :no-access (run! :admin :transfer :resource r :person (ids :admin))))
      (refused :private (run! :admin :transfer :resource [:room owner-home] :person (ids :admin)))
      (is (= [(home :admin)] (mapv :id (:rooms (org/directory @*conn* (ids :admin))))))
      (testing "but the room can go to a member"
        (run! :admin :transfer :resource [:room room] :person (ids :member))
        (is (can? :member :manage [:room room]))
        (is (can? :member :decide [:memory native]))
        (is (not (can? :admin :read [:room room])))))))

(deftest owner-at-each-value
  (let [before @*conn*
        _ (run! :admin :set-status :person (ids :owner) :status :suspended)
        suspended @*conn*
        _ (run! :admin :transfer :resource [:room room] :person (ids :member))]
    (doseq [[db expected] [[before (ids :owner)] [suspended nil] [@*conn* (ids :member)]]]
      (is (= expected (org/room-owner db room)
             (some #(when (:owner? %) (:id %)) (org/room-people db room)))))
    (is (nil? (org/room-owner before (random-uuid))))))

(deftest private-rooms-are-never-shared
  (refused :private (run! :owner :add-member :room (home :owner) :person (ids :member)))
  (refused :private (run! :owner :transfer :resource [:room (home :owner)] :person (ids :owner)))
  (testing "but you can use your own Memories there"
    (run! :owner :attach :room (home :owner) :memory private :level :write)
    (is (not (can? :member :read [:memory private])))))

(deftest sharing-a-memory-through-a-room
  (testing "you must own the Memory and be in the room"
    (refused :denied (run! :member :attach :room room :memory shared :level :write))
    (refused :denied (run! :member :attach :room (home :member) :memory shared :level :read))
    (let [mine (run! :outsider :create-memory :id (random-uuid) :title "Mine")]
      (refused :denied (run! :outsider :attach :room room :memory mine :level :read)))
    (refused :invalid (run! :owner :attach :room room :memory native :level :read))
    (refused :invalid (run! :owner :attach :room room :memory private :level :owner)))
  (testing "a member can bring their own Memory, and only its owner manages it"
    (let [mine (run! :member :create-memory :id (random-uuid) :title "Notes")]
      (run! :member :attach :room room :memory mine :level :propose)
      (is (can? :owner :propose [:memory mine]))
      (is (not (can? :owner :decide [:memory mine])))
      (testing "it can still be withdrawn after leaving"
        (run! :member :remove-member :room room :person (ids :member))
        (run! :member :detach :room room :memory mine)
        (is (not (can? :owner :read [:memory mine]))))))
  (testing "changing a level replaces the attachment"
    (run! :owner :add-member :room room :person (ids :member))
    (let [generation #(->> (org/directory @*conn* (ids :member)) :rooms (filter (fn [r] (= room (:id r))))
                           first :memories (filter (fn [m] (= shared (:id m)))) first :generation)
          before (generation)]
      (run! :owner :attach :room room :memory shared :level :write)
      (is (can? :member :decide [:memory shared]))
      (is (not= before (generation)))
      (run! :owner :attach :room room :memory shared :level :read)
      (is (not (can? :member :propose [:memory shared]))))))

(deftest membership-agrees-with-the-room-at-each-value
  (let [before @*conn*
        _ (run! :owner :remove-member :room room :person (ids :member))
        removed @*conn*
        _ (run! :owner :add-member :room room :person (ids :member))]
    (doseq [db [before removed @*conn*]
            :let [parties (set (map :party/id (:room/parties (d/entity db [:room/id room]))))]
            id (conj (vals ids) nil)]
      (let [expected (boolean (and (org/active? db id) (parties id)))]
        (is (= expected (org/can? db id :read [:room room])))
        (is (= expected (org/can? db id :read [:memory native])))))))

(deftest access-ends-with-membership
  (let [epoch #(org/access-revision @*conn* (ids :member))
        before (epoch)]
    (refused :denied (run! :member :remove-member :room room :person (ids :owner)))
    (refused :owner (run! :owner :remove-member :room room :person (ids :owner)))
    (run! :owner :remove-member :room room :person (ids :member))
    (is (< before (epoch)))
    (doseq [r [[:room room] [:memory native] [:memory shared]]] (is (not (can? :member :read r))))))

(deftest people-administration
  (doseq [k [:owner :member :outsider :suspended :nobody]]
    (refused :denied (run! k :add-person (account :nobody)))
    (refused :denied (run! k :set-role :person (ids k) :role :admin))
    (refused :denied (run! k :set-status :person (ids :admin) :status :suspended)))
  (testing "an address or id cannot be claimed twice"
    (refused :conflict (run! :admin :add-person (assoc (account :nobody) :email " OWNER@example.invalid ")))
    (refused :conflict (run! :admin :add-person (assoc (account :nobody) :id (ids :owner))))
    (is (= "owner" (:party/display-name (d/entity @*conn* [:party/id (ids :owner)])))))
  (testing "there is always an admin"
    (run! :admin :set-role :person (ids :admin2) :role :user)
    (refused :last-admin (run! :admin :set-role :person (ids :admin) :role :user))
    (refused :last-admin (run! :admin :set-status :person (ids :admin) :status :suspended)))
  (testing "suspension keeps everything and is reversible"
    (run! :admin :set-status :person (ids :owner) :status :suspended)
    (is (nil? (org/directory @*conn* (ids :owner))))
    (run! :admin :set-status :person (ids :owner) :status :active)
    (is (can? :owner :manage [:room room]))
    (is (can? :owner :read [:memory private])))
  (refused :initialized (org/bootstrap! *conn* (account :nobody)))
  (testing "email and role are for admins"
    (is (every? #(= #{:id :name :handle} (set (keys %))) (org/people @*conn* (ids :member))))
    (is (every? :email (org/people @*conn* (ids :admin))))))

(deftest commands-are-retried-safely-and-audited
  (let [id (random-uuid)
        request {:op :create-room :command (random-uuid) :id id :memory (random-uuid) :title "Once"}
        audits #(count (d/q '[:find [?e ...] :where [?e :simmis.audit/id]] @*conn*))]
    (is (= id (org/change! *conn* (ids :outsider) request)))
    (let [n (audits)]
      (is (= id (org/change! *conn* (ids :outsider) request)))
      (is (= n (audits))))
    (refused :conflict (org/change! *conn* (ids :outsider) (assoc request :title "Other")))
    (refused :conflict (org/change! *conn* (ids :owner) request)))
  (testing "a refused command changes nothing"
    (let [before (:max-tx @*conn*)]
      (refused :denied (run! :outsider :add-member :room room :person (ids :outsider)))
      (is (= before (:max-tx @*conn*)))))
  (testing "the audit never keeps a password hash"
    (run! :admin :add-person (assoc (account :nobody) :password-hash "secret-hash"))
    (is (not-any? #(re-find #"secret-hash" %)
                  (d/q '[:find [?r ...] :where [_ :simmis.audit/request ?r]] @*conn*)))))

(defn- view [k] (org/view @*conn* (ids k)))
(defn- admit [k r m action]
  (let [{:keys [catalog scope]} (view k)] (memory/admit catalog scope (str r) [(str m) :main] action)))
(defn- recheck [k basis]
  (let [{:keys [catalog scope]} (view k)] (memory/recheck! catalog scope basis)))
(defn- epoch [k] (:simmis.party/epoch (d/entity @*conn* [:party/id (ids k)])))

(deftest the-memory-view-agrees-with-the-predicate
  (let [private-source (random-uuid) borrowed (random-uuid)]
    (run! :member :create-room :id private-source :memory borrowed :title "Hidden source")
    (run! :member :attach :room room :memory borrowed :level :propose)
    (doseq [k names :let [{:keys [catalog scope]} (view k)]
            r (cons room (map home (remove #{:suspended} names))) m [native shared private borrowed]
            action [:read :propose :decide]
            :let [admitted? (= :accepted (reason #(memory/admit catalog scope (str r) [(str m) :main] action)))]]
      ;; Through a room you may do no more than overall, and never enter a room
      ;; you cannot read.
      (when admitted? (is (can? k :read [:room r])) (is (can? k action [:memory m]))))
    (is (map? (admit :member room native :propose)))
    (is (map? (admit :owner room native :decide)))
    (refused :denied (admit :member room native :decide))
    (refused :denied (admit :admin room native :read))
    (refused :denied (admit :suspended room native :read))
    (testing "a shared Memory does not reveal the room it came from"
      (let [text (pr-str (view :owner))]
        (is (re-find (re-pattern (str borrowed)) text))
        (is (not (re-find (re-pattern (str private-source)) text)))
        ;; The Memory's own title is shared with it. It starts as the room's.
        (is (= "Hidden source" (get-in (view :owner) [:catalog :memories (str borrowed) :title])))))
    (is (nil? (view :suspended)))
    (is (nil? (view :nobody)))))

(deftest admitted-work-stops-when-access-changes
  (let [basis (admit :member room shared :read) before (epoch :member)]
    (testing "unrelated new things do not interrupt it"
      (run! :member :create-room :id (random-uuid) :memory (random-uuid) :title "New")
      (run! :member :create-memory :id (random-uuid) :title "New")
      (is (= before (epoch :member)))
      (is (= basis (recheck :member basis))))
    (testing "detaching and attaching again does not revive it"
      (run! :owner :detach :room room :memory shared)
      (refused :denied (recheck :member basis))
      (run! :owner :attach :room room :memory shared :level :read)
      (is (< (:generation basis) (:generation (admit :member room shared :read))))
      (refused :stale (recheck :member basis))))
  (testing "losing one room leaves work in every other room alone"
    (let [other (random-uuid) own (random-uuid)]
      (run! :member :create-room :id other :memory own :title "Other")
      (let [basis (admit :member other own :decide)]
        (run! :owner :remove-member :room room :person (ids :member))
        (is (= basis (recheck :member basis)))
        (run! :owner :add-member :room room :person (ids :member)))))
  (testing "nor does leaving and rejoining, or suspending and restoring"
    (let [basis (admit :member room native :propose)]
      (run! :owner :remove-member :room room :person (ids :member))
      (run! :owner :add-member :room room :person (ids :member))
      (refused :stale (recheck :member basis)))
    (let [basis (admit :member room native :propose)]
      (run! :admin :set-status :person (ids :member) :status :suspended)
      (run! :admin :set-status :person (ids :member) :status :active)
      (refused :stale (recheck :member basis))))
  (testing "every accepted command moves the directory version once"
    (let [version #(get-in (view :owner) [:catalog :version]) before (version)]
      (run! :owner :create-memory :id (random-uuid) :title "One more")
      (is (= (inc before) (version))))))

(defn- invite [text] {:secret-hash text :until (java.util.Date. (+ (System/currentTimeMillis) 60000))})

(deftest invitations
  (run! :admin :add-person (assoc (account :nobody) :invite (invite "first")))
  (testing "it is not kept in the audit and does not show who has joined to others"
    (is (not-any? #(re-find #"first" %) (d/q '[:find [?r ...] :where [_ :simmis.audit/request ?r]] @*conn*))))
  (testing "a new link replaces the old one until the person has joined"
    (refused :denied (run! :owner :invite :person (ids :nobody) :invite (invite "mine")))
    (run! :admin :invite :person (ids :nobody) :invite (invite "second"))
    (refused :denied (org/join! *conn* "first" "hash"))
    (is (= (ids :nobody) (org/join! *conn* "second" "hash")))
    (is (= "hash" (:password-hash (org/account @*conn* " NOBODY@example.invalid")))))
  (testing "it works once, and an admin cannot take over a joined account"
    (refused :denied (org/join! *conn* "second" "other"))
    (refused :joined (run! :admin :invite :person (ids :nobody) :invite (invite "again"))))
  (testing "an expired or suspended invitation is refused"
    (run! :admin :invite :person (ids :outsider) :invite (assoc (invite "late") :until (java.util.Date. 0)))
    (refused :denied (org/join! *conn* "late" "hash"))
    (run! :admin :invite :person (ids :outsider) :invite (invite "good"))
    (run! :admin :set-status :person (ids :outsider) :status :suspended)
    (refused :denied (org/join! *conn* "good" "hash"))
    (is (nil? (org/account @*conn* "outsider@example.invalid"))))
  (refused :denied (org/join! *conn* nil "hash")))

(deftest handles-are-unique-names-to-mention
  (let [handle (fn [name]
                 (let [id (random-uuid)]
                   (run! :admin :add-person :id id :home (random-uuid) :memory (random-uuid) :name name
                         :email (str id "@example.invalid") :role :user)
                   (:simmis.party/handle (d/entity @*conn* [:party/id id]))))]
    (is (= ["zoe-muller" "zoe-muller-2" "guide-2" "person" "person-2"]
           (mapv handle ["Zoë Müller" "Zoe Muller" "Guide" "李" "42"])))))

(deftest names-grouping-and-defaults
  (let [room-of (fn [k id] (first (filter #(= id (:id %)) (:rooms (org/directory @*conn* (ids k))))))]
    (testing "only the owner renames"
      (refused :denied (run! :member :rename :resource [:room room] :title "Mine"))
      (refused :denied (run! :member :rename :resource [:memory shared] :title "Mine"))
      (run! :owner :rename :resource [:room room] :title "Renamed")
      (is (= "Renamed" (:title (room-of :member room)))))
    (testing "a parent groups rooms without granting or revealing anything"
      (let [parent (random-uuid) child (random-uuid)]
        (run! :owner :create-room :id parent :memory (random-uuid) :title "Hidden parent")
        (refused :denied (run! :member :create-room :id (random-uuid) :memory (random-uuid) :title "x" :parent parent))
        (run! :owner :create-room :id child :memory (random-uuid) :title "Child" :parent parent)
        (run! :owner :add-member :room child :person (ids :member))
        (is (= parent (:parent (room-of :owner child))))
        (is (nil? (:parent (room-of :member child))))
        (is (not (can? :member :read [:room parent])))
        (is (not (re-find #"Hidden parent" (pr-str (view :member)))))))
    (testing "detaching the default Memory falls back to the room's own"
      (refused :invalid (run! :owner :set-default :room room :memory private))
      (refused :denied (run! :member :set-default :room room :memory shared))
      (run! :owner :set-default :room room :memory shared)
      (is (= shared (:default (room-of :member room))))
      (run! :owner :detach :room room :memory shared)
      (is (= native (:default (room-of :member room)))))))

(deftest agent-authority-follows-both-people
  (let [r (str room) target [(str native) :main]
        owner (str (ids :owner)) requester (str (ids :member))
        assignment {:id "assistant" :owner owner :active true}
        scope #(discovery/scope r assignment 1
                                {owner (:scope (view :owner)) requester (:scope (view :member))})
        catalog #(:catalog (view :owner))
        admitted #(memory/admit (catalog) (scope) r target :propose)
        before (admitted)]
    (refused :denied (memory/admit (catalog) (scope) r target :decide))
    (run! :owner :remove-member :room room :person (ids :member))
    (refused :denied (admitted))
    (run! :owner :add-member :room room :person (ids :member))
    (is (= (:generation before) (:generation (admitted))))
    (refused :stale (memory/recheck! (catalog) (scope) before))
    (let [again (admitted)]
      (run! :admin :set-status :person (ids :member) :status :suspended)
      (refused :denied (admitted))
      (run! :admin :set-status :person (ids :member) :status :active)
      (refused :stale (memory/recheck! (catalog) (scope) again)))))

(deftest rooms-are-limited-per-person
  (let [create #(run! :member :create-room :id (random-uuid) :memory (random-uuid) :title "One more")]
    (dotimes [_ 49] (create)) ; and their private room
    (refused :room-limit (create))
    (is (uuid? (run! :outsider :create-room :id (random-uuid) :memory (random-uuid) :title "First")))))

(deftest an-older-organization-gains-what-it-lacks
  (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        later #{:simmis.organization/room-model :simmis.room/start-model}
        route #(:simmis.room/start-model (d/entity %1 [:room/id %2]))]
    (d/create-database config)
    (let [conn (d/connect config) admin (account :admin)
          new-room! (fn [] (org/change! conn (:id admin) {:op :create-room :command (random-uuid) :id (random-uuid)
                                                          :memory (random-uuid) :title "Room"}))]
      (try
        (d/transact conn system/schema)
        (with-redefs [org/schema (filterv (comp not later :db/ident) org/schema)] (org/install! conn))
        (org/bootstrap! conn admin)
        (org/install! conn)
        (let [before (new-room!)]
          (org/change! conn (:id admin) {:op :set-default-model :command (random-uuid) :route "some-model"})
          (let [after (new-room!)]
            (is (= [nil "some-model"] [(route @conn before) (route @conn after)]))))
        (finally (d/release conn) (d/delete-database config))))))

(deftest mail-consent-ends-with-the-account-epoch
  (let [source (random-uuid)
        work (random-uuid)
        revision (run! :member :select-mail :source source :connect true)
        work-revision (run! :member :select-mail :source work :connect true)
        read-selection #(org/mail-connection @*conn* (ids %1) %2)]
    (is (= {:connected? true :revision revision :generation 1} (read-selection :member source)))
    (is (nil? (read-selection :admin source)))
    (is (= #{:read-conversations} (org/memory-rights @*conn* (ids :member) source)))
    (is (empty? (org/memory-rights @*conn* (ids :admin) source)))
    (refused :denied (run! :admin :select-mail :source source :connect true))
    (refused :denied (run! :member :select-mail :source native :connect true))
    (refused :denied (run! :member :attach :room room :memory source :level :read))
    (refused :invalid (run! :owner :set-default :room room :memory source))
    (refused :denied (run! :member :transfer :resource [:memory source] :person (ids :owner)))
    (refused :stale (run! :member :select-mail :source source :connect true))
    (refused :stale (run! :member :select-mail :source work :connect false :revision revision))
    (let [closed (run! :member :select-mail :source source :connect false :revision revision)]
      (is (= {:connected? false :revision closed :generation 2} (read-selection :member source)))
      (is (= {:connected? true :revision work-revision :generation 1} (read-selection :member work)))
      (refused :stale (run! :member :select-mail :source source :connect true))
      (run! :member :select-mail :source source :connect true :revision closed))
    (run! :admin :set-status :person (ids :member) :status :suspended)
    (is (nil? (read-selection :member source)))
    (refused :denied (run! :member :select-mail :source source :connect true))
    (run! :admin :set-status :person (ids :member) :status :active)
    (is (nil? (read-selection :member source)))
    (is (nil? (read-selection :member work)))
    (refused :stale (run! :member :select-mail :source work :connect false :revision work-revision))))

(deftest an-audience-review-ends-even-when-the-same-people-return
  (let [audience #(org/room-audience @*conn* (ids :owner) room)
        original (audience)
        recheck #(org/recheck-audience! @*conn* (ids :member) room %)
        current #(org/room-version @*conn* (ids :member) room)]
    (is (= #{(ids :owner) (ids :member)} (:readers original)))
    (doseq [actor [:admin :member :outsider]]
      (refused :denied (org/room-audience @*conn* (ids actor) room)))
    (refused :private (org/room-audience @*conn* (ids :owner) (home :owner)))
    (run! :owner :add-member :room room :person (ids :member))
    (run! :admin :set-status :person (ids :admin2) :status :suspended)
    (run! :admin :set-status :person (ids :admin2) :status :active)
    (is (= original (audience)))
    (is (recheck original))
    (refused :denied (org/recheck-audience! @*conn* (ids :admin) room original))
    (refused :denied (org/recheck-audience! @*conn* (ids :owner) (home :owner) original))
    (let [before (current)]
      (run! :owner :add-member :room room :person (ids :admin2))
      (is (contains? (:readers (audience)) (ids :admin2)))
      (refused :denied (org/recheck-audience! @*conn* (ids :admin2) room original))
      (refused :stale (recheck original))
      (run! :admin2 :remove-member :room room :person (ids :admin2))
      (is (= before (current)))
      (is (= (:readers original) (:readers (audience))))
      (is (< (:roster original) (:roster (audience))))
      (refused :stale (recheck original)))
    (doseq [[person status restored] [[:member :suspended :active]
                                      [:suspended :active :suspended]]]
      (let [before (audience)]
        (run! :admin :set-status :person (ids person) :status status)
        (is (not= (:readers before) (:readers (audience))))
        (run! :admin :set-status :person (ids person) :status restored)
        (is (= (:readers before) (:readers (audience))))
        (refused :stale (recheck before))))
    (let [before (audience)]
      (run! :owner :transfer :resource [:room room] :person (ids :member))
      (refused :denied (audience))
      (run! :member :transfer :resource [:room room] :person (ids :owner))
      (is (= (:readers before) (:readers (audience))))
      (is (not= (:ownership before) (:ownership (audience))))
      (refused :stale (recheck before))
      (is (recheck (audience))))))

(deftest following-membership-still-requires-a-current-reader-and-owner
  (let [review #(org/room-audience @*conn* (ids :owner) room :members)
        original (review)
        read! #(org/recheck-audience! @*conn* (ids %) room original)
        version #(org/room-version @*conn* (ids :member) room)]
    (refused :invalid (org/room-audience @*conn* (ids :owner) room :unknown))
    (refused :private (org/room-audience @*conn* (ids :owner) (home :owner) :members))
    (refused :denied (org/room-audience @*conn* (ids :member) room :members))
    (refused :denied (org/recheck-audience! @*conn* (ids :owner) (home :owner) original))
    (refused :denied (read! :admin2))
    (refused :denied (read! :suspended))
    (run! :owner :add-member :room room :person (ids :admin2))
    (is (read! :admin2))
    (is (read! :member))
    (let [before (version)]
      (run! :owner :remove-member :room room :person (ids :member))
      (refused :denied (read! :member))
      (is (read! :admin2))
      (run! :owner :add-member :room room :person (ids :member))
      (is (read! :member))
      (is (not= before (version)) "Earlier individual admissions still expire"))
    (run! :admin :set-status :person (ids :member) :status :suspended)
    (refused :denied (read! :member))
    (run! :admin :set-status :person (ids :member) :status :active)
    (is (read! :member))
    (run! :admin :set-status :person (ids :owner) :status :suspended)
    (refused :denied (read! :member))
    (run! :admin :set-status :person (ids :owner) :status :active)
    (refused :stale (read! :member))
    (let [fresh (review)]
      (run! :owner :transfer :resource [:room room] :person (ids :member))
      (refused :denied (org/recheck-audience! @*conn* (ids :member) room fresh))
      (run! :member :transfer :resource [:room room] :person (ids :owner))
      (refused :stale (org/recheck-audience! @*conn* (ids :member) room fresh)))))

(deftest selected-mirror-reference
  (let [owner (ids :owner) reader (ids :member) id (random-uuid)
        audience (org/room-audience @*conn* owner room)]
    (refused :denied (run! :member :attach-mirror :room room))
    (refused :private (run! :owner :attach-mirror :room (home :owner)))
    (refused :invalid (run! :owner :attach-mirror :room room :label "Private"))
    (run! :owner :attach-mirror :room room :command id)
    (doseq [actor [owner reader]]
      (let [{:keys [catalog scope]} (org/view @*conn* actor)
            basis (org/mirror-path @*conn* actor id audience)]
        (is (= [(str id) :mirror] (:target basis)))
        (is (= :read (:action basis)))
        (is (not (memory/file-target? (:target basis))))
        (is (empty? (org/memory-rights @*conn* actor id)))
        (is (empty? (memory/paths catalog scope {:memory (str id)})))
        (refused :denied (org/conversation-path @*conn* actor id audience))))
    (refused :denied (org/mirror-path @*conn* reader id (assoc audience :policy :members)))
    (run! :owner :detach :room room :memory id)
    (refused :denied (org/mirror-path @*conn* reader id audience))))

(deftest selected-conversation-reference
  ;; Simulate consent. Use the real organization attachment and read path.
  (let [owner (ids :owner) reader (ids :member)
        folder (random-uuid)
        _ (run! :owner :select-mail :source folder :connect true)
        source (fn [db]
                 (let [{:keys [generation connected?]} (org/mail-connection db owner folder)]
                   (when connected?
                     {:owner owner :memory (str folder) :generation generation :thread "group"})))
        messages [{:id "a" :thread "group" :text "One" :attachments [{:name "private"}]}
                  {:id "b" :thread "group" :text "Two" :reply-to "hidden"}]
        review #(selection/review (source @*conn*) messages %)
        one (review {:message "a"})
        both (review {:whole-thread? true})
        single (selection/manifest one)
        thread (selection/manifest both)
        audience (org/room-audience @*conn* owner room)
        id (random-uuid)
        _ (run! :owner :attach-conversation :room room :command id)
        basis (org/conversation-path @*conn* reader id audience)
        read-as-member (fn [manifest current]
                         (let [db @*conn*]
                           (org/conversation-path db reader id audience)
                           (selection/reviewed-messages manifest (source db) current)))]
    (is (= [(str id) :conversations] (:target basis)))
    (is (= :read (:action basis)))
    (doseq [actor [owner reader]]
      (let [{:keys [catalog scope]} (org/view @*conn* actor)]
        (is (nil? (get-in catalog [:memories (str id)])))
        (is (empty? (memory/paths catalog scope {:memory (str id)})))
        (is (empty? (org/memory-rights @*conn* actor id)))))
    (refused :denied (run! :member :attach-conversation :room room))
    (refused :invalid (run! :owner :attach-conversation :room room :text "Private"))
    (refused :private (run! :owner :attach-conversation :room (home :owner)))
    (refused :denied (org/conversation-path @*conn* reader id (assoc audience :policy :members)))
    (refused :denied (org/conversation-path @*conn* reader shared audience))
    (refused :changed (selection/review (source @*conn*) (assoc-in messages [1 :thread] "other")
                                        {:whole-thread? true}))
    (is (= [{:text "One"}] (:messages one)))
    (is (= [{:text "One"} {:text "Two"}] (:messages both)))
    (is (empty? (org/memory-rights @*conn* reader folder)))
    (is (= (:messages one) (read-as-member single (assoc-in messages [1 :text] "Unreviewed change"))))
    (is (= (:messages both) (read-as-member thread (conj messages {:id "new" :text "Later"}))))
    (doseq [changed [(pop messages) (conj messages (first messages)) (assoc-in messages [1 :text] "Edit")]]
      (refused :changed (read-as-member thread changed)))
    (refused :changed (selection/reviewed-messages single (assoc (source @*conn*) :thread "other") messages))
    (doseq [scope [:folder :account]]
      (let [copy (assoc (source @*conn*) :scope scope :thread nil)
            rows (mapv #(assoc % :thread (:id %)) messages)
            review (selection/review copy rows {:scope scope})
            pinned (selection/manifest review)]
        (is (= (:messages review) (selection/reviewed-messages pinned copy (conj rows {:id "later"}))))
        (refused :changed (selection/reviewed-messages pinned copy (assoc-in rows [1 :thread] "a")))
        (refused :changed (selection/review copy rows {:whole-thread? true}))))
    (run! :owner :add-member :room room :person (ids :admin2))
    (refused :stale (read-as-member thread messages))
    (let [disconnect (run! :owner :select-mail :source folder :connect false
                           :revision (:revision (org/mail-connection @*conn* owner folder)))]
      (refused :changed (selection/reviewed-messages single (source @*conn*) messages))
      (run! :owner :select-mail :source folder :connect true :revision disconnect)
      (refused :changed (selection/reviewed-messages single (source @*conn*) messages)))))

(deftest private-import-destinations
  (let [destination #(org/private-file-destination @*conn* (ids %1) %2)]
    (is (= {:title "Private" :ownership private :last-attachment nil} (destination :owner private)))
    (is (nil? (destination :admin private)))
    (is (nil? (destination :owner native)))
    (is (nil? (destination :owner shared)))
    (run! :owner :attach :room room :memory private :level :read)
    (is (nil? (destination :owner private)))
    (run! :owner :detach :room room :memory private)
    (is (uuid? (:last-attachment (destination :owner private))))))
