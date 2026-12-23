(ns is.simm.desktop.organization-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [datahike.api :as d]
            [dvergr.system.db :as system]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.organization :as org]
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
            (org/bootstrap! conn (account :admin))
            (doseq [k (rest names)] (run! :admin :add-person :id (ids k) (dissoc (account k) :id)))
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

(deftest access-ends-with-membership
  (let [epoch #(:simmis.party/epoch (d/entity @*conn* [:party/id (ids :member)]))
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
    (is (every? #(= #{:id :name} (set (keys %))) (org/people @*conn* (ids :member))))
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

(deftest desktop-directory-preserves-room-and-standalone-authority
  (let [desktop (fn [k]
                  (let [{:keys [catalog scope]} (view k)]
                    (directory/describe catalog scope (keys (:rooms catalog)) true)))
        project #(some (fn [r] (when (= (str room) (:id r)) r)) (:directory (desktop %)))
        own #(into {} (map (juxt :id :generation)) (:owned (desktop %)))
        native-row #(some (fn [m] (when (:native? m) m)) (:memories (project %)))
        generation (get (own :owner) (str shared))]
    (is (= #{(str shared) (str private)} (set (keys (own :owner)))))
    (is (pos-int? generation))
    (is (:rename? (native-row :owner)))
    (is (false? (:rename? (native-row :member))))
    (is (empty? (own :admin)))
    (is (nil? (project :admin)))
    (run! :owner :transfer :resource [:memory shared] :person (ids :member))
    (is (nil? (get (own :owner) (str shared))))
    (run! :member :transfer :resource [:memory shared] :person (ids :owner))
    (is (< generation (get (own :owner) (str shared))))))
