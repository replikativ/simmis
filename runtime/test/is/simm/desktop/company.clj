(ns is.simm.desktop.company
  "Instances for tests, made the way people do, through ordinary commands. Each
   kind is made once per process, and every test opens a copy of its own."
  (:require [clojure.java.io :as io]
            [datahike.api :as d]
            [dvergr.system.db :as system]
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

(defn- directory! [name]
  (.toFile (java.nio.file.Files/createTempDirectory name (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- delete! [root] (doseq [file (reverse (file-seq root))] (io/delete-file file true)))

(defn with-directory [f]
  (let [root (directory! "simmis-company-")]
    (try (f root) (finally (delete! root)))))

(defn- copy! [^java.io.File from ^java.io.File to]
  (let [from (.toPath from) to (.toPath to)]
    (doseq [^java.io.File file (file-seq (.toFile from))
            :let [path (.toPath file) target (.resolve to (.relativize from path))]
            :when (not= path from)]
      (java.nio.file.Files/copy path target (make-array java.nio.file.CopyOption 0)))))

(def ^:private prepared
  "Folders by what they hold: a delay of the folder and of what was returned."
  (atom {}))

(defn- prepare! [build]
  (let [built (directory! "simmis-building-") moved (io/file (str built "-prepared"))
        value (build built)]
    ;; The copies must not depend on the folder in which it was made.
    (when-not (.renameTo built moved) (throw (ex-info "Not moved" {:from built :to moved})))
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(delete! moved)))
    [moved value]))

(def ^:dynamic *folder*
  "A folder in which tests work one after another instead of in copies, and leave what they did."
  nil)

(defn- with-copy
  "Call `(f root value)` with a copy of the folder that `(build root)` filled,
   and with what it returned. It is built once for each `kind`."
  [kind build f]
  (let [[from value] @(get (swap! prepared update kind #(or % (delay (prepare! build)))) kind)]
    (if-let [folder *folder*]
      (do (when (empty? (.list ^java.io.File folder)) (copy! from folder))
          (f folder value))
      (with-directory (fn [root] (copy! from root) (f root value))))))

(def credit "What the company has at the start, in microdollars." 1000000000)
(def allowance "What everyone here may spend a month, in microdollars." 10000000)

(defn allow!
  "Change what everyone may spend a month."
  [{:keys [organization]} microdollars]
  (d/transact organization [{:simmis.organization/key :self :simmis.organization/allowance microdollars}]))

(defn with-people
  "Open the database of the organization in `store` as the server does."
  [store f]
  (let [config {:store store :schema-flexibility :write} new? (not (d/database-exists? config))]
    (when new? (d/create-database config))
    (let [conn (d/connect config)]
      (try
        (when new? (d/transact conn system/schema))
        (organization/install! conn)
        (f conn)
        (finally (governance/ungovern! conn) (d/release conn))))))

(defn people-in
  "The store of the organization of the company in the folder `root`."
  [root]
  {:backend :file :path (str (io/file root "people")) :id #uuid "10000000-0000-4000-8000-0000000000ff"})

(defn- bootstrap! [conn admin name]
  (organization/bootstrap! conn {:id (parse-uuid admin) :home (random-uuid) :memory (random-uuid)
                                 :name name :email "ada@example.invalid" :password-hash "set"})
  (credit/start! conn {:credit credit :allowance allowance}))

(defn with-organization
  "An organization in memory, without rooms, with its first admin, whose id is
   `admin`, and credit."
  [admin name f]
  (let [store {:backend :memory :id (random-uuid)}]
    (try (with-people store (fn [conn] (bootstrap! conn admin name) (f conn)))
         (finally (d/delete-database {:store store})))))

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

(defn team
  "Sam owns the room Launch. Kim is in it, and the assistant Mira, who answers
   with the scripted model. The admin is not."
  [host admin]
  (let [sam (add-person! host admin "Sam") kim (add-person! host admin "Kim")
        room (room! host sam "Launch") agent (id)]
    (do! host sam :add-member {:room room :person kim})
    (do! host sam :set-room-model {:room room :basis 0 :route "rehearsal"})
    (do! host sam :add-agent {:command agent :room room :name "Mira" :handle "mira" :persona "researcher" :policy "contextual"
                              :basis (:agent-version (ops/invoke! host sam :workspace {:room room}))})
    {:sam sam :kim kim :room room :agent agent}))

(defn with-company
  "Call `(f {:admin :open :move!})`. `(open g)` starts the instance and calls
   `(g host)`, and does so again on the same data. `(move!)` puts the data into
   another folder in between. Options are those of the instance, and
   :prepare  a function like `team` of the host and the admin. What it returns is
             given to `f` as well. It runs once for all tests that name it."
  ([f] (with-company {} f))
  ([{:keys [prepare] :or {prepare (constantly nil)} :as options} f]
   (let [open-in (fn [root options g]
                   (with-people (people-in root) (fn [conn] (instance/with-instance root (assoc options :organization conn) g))))]
     (with-copy [:company (:prepare options)]
       (fn [root]
         (let [admin (id)]
           (with-people (people-in root) #(bootstrap! % admin "Ada Admin"))
           (assoc (open-in root {} #(prepare % admin)) :admin admin)))
       (fn [root value]
         (let [place (atom root)
               move-to! (fn [^java.io.File to]
                          (when-not (.renameTo ^java.io.File @place to) (throw (ex-info "Not moved" {:to to})))
                          (reset! place to))]
           (try (f (assoc value :move! #(move-to! (io/file (str root "-moved"))) :open (fn [g] (open-in @place options g))))
                (finally (cond (nil? *folder*) (delete! @place)
                               (not= root @place) (move-to! root))))))))))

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
  (ledger/with-room root id title host
    (fn [control]
      (ops/with-workspace control (assoc host :room room :notify! (constantly nil)) serve))))

(defn- serve-rooms [root conn stored g]
  (files/with-stores root {:name-of (partial organization/person-name conn)}
    (fn [lookup]
      (branches/with-service lookup (map str (organization/git-memories @conn))
        (fn [branches]
          (let [base {:fence (Object.) :organization conn :branches branches :file-conn lookup}]
            ((fn step [[r & more] desks]
               (if r
                 (open-desk root base r #(step more (assoc desks (:id r) %)))
                 (let [host (merge base (desks (:id (first stored)))
                                   {:lookup desks :desks (constantly desks)})]
                   (ops/with-memory-tools host #(g host)))))
             stored {})))))))

(defn- build-rooms [root owner-name peer-names rooms]
  (with-people (people-in root)
    (fn [conn]
      (let [owner (id)
            _ (bootstrap! conn owner owner-name)
            change! (fn [request] (str (organization/change! conn (parse-uuid owner) (assoc request :command (random-uuid)))))
            peers (vec (for [name peer-names]
                         (change! {:op :add-person :id (random-uuid) :home (random-uuid) :memory (random-uuid)
                                   :name name :email (str (id) "@example.invalid") :role :user :password-hash "set"})))
            stored (vec (for [r rooms] {:id r :title "Project" :memory (str (directory/native (parse-uuid r)))}))]
        (doseq [r stored]
          (change! {:op :create-room :id (parse-uuid (:id r)) :memory (parse-uuid (:memory r)) :title (:title r)}))
        (doseq [p peers] (change! {:op :add-member :room (parse-uuid (first rooms)) :person (parse-uuid p)}))
        (serve-rooms root conn stored (constantly nil))
        {:owner owner :peers peers :stored stored}))))

(defn save-in!
  "Save a text file in a proposal, on what it has now."
  [host actor memory proposal path text]
  (let [scope {:room room :memory memory :generation 1 :proposal proposal}]
    (:receipt (call! host actor :save-file
                     (assoc scope :command (id) :basis (:revision (call! host actor :files scope)) :path path :text text)))))

(defn with-rooms
  "Call `(f {:owner :peers :organization :root :open})`. `(open g)` opens the
   rooms again on the same data and calls `g` with a host that is also the desk
   of the first room."
  [{:keys [owner-name peers rooms] :or {owner-name "Owner" rooms [room]}} f]
  (with-copy [:rooms owner-name peers rooms] #(build-rooms % owner-name peers rooms)
    (fn [root {:keys [stored] :as value}]
      (with-people (people-in root)
        (fn [conn]
          (f (assoc (dissoc value :stored) :organization conn :root root
                    :open (fn [g] (serve-rooms root conn stored g)))))))))
