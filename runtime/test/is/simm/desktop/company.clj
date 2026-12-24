(ns is.simm.desktop.company
  "Build an instance the way people do, through ordinary commands. Used by the
   scenarios and by any test that needs open rooms."
  (:require [clojure.java.io :as io]
            [datahike.api :as d]
            [dvergr.system.db :as system]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.instance :as instance]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]
            [kontor.governance :as governance]))

(defn id [] (str (random-uuid)))

(defn with-directory [f]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-company-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f root)
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(def allowance "What everyone here may spend a month, in microdollars." 10000000)

(defn allow!
  "Change what everyone may spend a month."
  [{:keys [organization]} microdollars]
  (d/transact organization [{:simmis.organization/key :self :simmis.organization/allowance microdollars}]))

(defn with-organization
  "An organization in memory with its first admin, whose id is `admin`, and
   credit."
  [admin name f]
  (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (d/create-database config)
    (let [conn (d/connect config)]
      (try
        (d/transact conn system/schema)
        (organization/install! conn)
        (organization/bootstrap! conn {:id (parse-uuid admin) :home (random-uuid) :memory (random-uuid)
                                       :name name :email "ada@example.invalid" :password-hash "set"})
        (credit/start! conn {:credit 1000000000 :allowance allowance})
        (f conn)
        (finally (governance/ungovern! conn) (d/release conn) (d/delete-database config))))))

(defn call!
  "Run a command that must succeed."
  [host actor op args]
  (let [reply (ops/invoke! host actor op args)]
    (when (or (nil? reply) (:error reply)) (throw (ex-info "Command refused" {:op op :args args :reply reply})))
    reply))

(defn do! [host actor op args] (call! host actor op (merge {:command (id)} args)))
(defn refused [host actor op args] (:error (ops/invoke! host actor op (merge {:command (id)} args))))

(defn add-person!
  "Invite someone and let them join."
  [host admin name]
  (let [{:keys [receipt invitation]} (do! host admin :add-person {:name name :email (str (id) "@example.invalid")})]
    (organization/join! (:organization host) (organization/digest invitation) "set")
    (:id receipt)))

(defn room! [host actor title] (get-in (do! host actor :create-room {:title title}) [:receipt :id]))

(defn directory [host actor] (:directory (ops/invoke! host actor :rooms {})))
(defn entry
  "How a room appears in one person's listing."
  [host actor room-id] (some #(when (= room-id (:id %)) %) (directory host actor)))
(defn home [host actor] (:id (some #(when (:personal? %) %) (directory host actor))))
(defn native
  "Arguments naming the room's own Memory."
  [host actor room-id]
  (let [m (some #(when (:native? %) %) (:memories (entry host actor room-id)))]
    {:room room-id :memory (:id m) :generation (:generation m)}))

;; Proposals

(defn proposals
  "The proposals that a person finds in the directory."
  [host actor] (:proposals (ops/invoke! host actor :rooms {})))

(defn proposal
  "One of them in full, or why not."
  [host actor proposal-id]
  (if-let [row (some #(when (= proposal-id (:id %)) %) (proposals host actor))]
    (let [reply (ops/invoke! host actor :read-proposal {:memory (:memory row) :proposal proposal-id})]
      (or (:proposal reply) reply))
    {:error :denied}))

(defn decide!
  "Decide about a proposal as it was read."
  [host actor {:keys [memory tip] :as row} decision]
  (ops/invoke! host actor :decide-proposal
               {:command (id) :memory memory :proposal (:id row) :tip tip :decision decision}))

(defn with-company
  "Call `(f {:host :admin :open})`. `(open g)` restarts the instance and calls
   `(g host)` on the same data."
  ([f] (with-company {} f))
  ([options f]
   (with-directory
     (fn [root]
       (let [admin (id)]
         (with-organization admin "Ada Admin"
           (fn [conn]
             (let [open (fn [g] (instance/with-instance root (merge {:organization conn} options) g))]
               (f {:admin admin :organization conn :root root :open open})))))))))

;; Tests of one part of a room need no private rooms, assistants or starter
;; files. Open just the named rooms, with fixed ids, over the same operations.

(def room "10000000-0000-4000-8000-000000000001")
(def memory (str (directory/native (parse-uuid room))))
(def other-room "10000000-0000-4000-8000-000000000002")
(def other-memory (str (directory/native (parse-uuid other-room))))

(defn as
  "Commands of one person, in `room` unless they name another."
  [host actor]
  (fn [op args]
    (ops/invoke! host actor op
                 (cond-> args
                   (and (not (:room args)) (or (contract/room-required op) (#{:receipt :recover} op)))
                   (assoc :room (:room-id host))))))

(defn- open-desk [root host {:keys [id title] :as room} serve]
  (ledger/with-room root id title
    (fn [control]
      (ops/with-workspace control (assoc host :room room :notify! (constantly nil)) serve))))

(defn with-rooms
  "Call `(f {:owner :peers :organization :root :open})`. `(open g)` opens the
   rooms again on the same data and calls `g` with a host that is also the desk
   of the first room."
  [{:keys [owner-name peers rooms] :or {owner-name "Owner" rooms [room]}} f]
  (with-directory
    (fn [root]
      (let [owner (id)]
        (with-organization owner owner-name
          (fn [conn]
            (let [change! (fn [request] (str (organization/change! conn (parse-uuid owner) (assoc request :command (random-uuid)))))
                  peers (vec (for [name peers]
                               (change! {:op :add-person :id (random-uuid) :home (random-uuid) :memory (random-uuid)
                                         :name name :email (str (id) "@example.invalid") :role :user :password-hash "set"})))
                  stored (for [r rooms] {:id r :title "Project" :memory (str (directory/native (parse-uuid r)))})]
              (doseq [r stored]
                (change! {:op :create-room :id (parse-uuid (:id r)) :memory (parse-uuid (:memory r)) :title (:title r)}))
              (doseq [p peers] (change! {:op :add-member :room (parse-uuid (first rooms)) :person (parse-uuid p)}))
              (f {:owner owner :peers peers :organization conn :root root
                  :open (fn [g]
                          (books/with-books root (fn [books] (files/with-stores root {:name-of (partial organization/person-name conn)}
                            (fn [lookup] (branches/with-service lookup (map str (organization/git-memories @conn)) (fn [branches]
                              ((fn step [[r & more] desks]
                                 (if r
                                   (open-desk root {:organization conn :books books :branches branches :file-conn lookup} r #(step more (assoc desks (:id r) %)))
                                   (let [host (merge (desks (first rooms))
                                                     {:fence (Object.) :file-conn lookup :branches branches :lookup desks :desks (constantly desks)})]
                                     (ops/with-memory-tools host #(g host)))))
                               stored {}))))))))}))))))))
