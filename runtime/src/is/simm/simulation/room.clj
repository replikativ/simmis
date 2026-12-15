(ns is.simm.simulation.room
  "Versioned room declarations for trusted hosts. All operations require
   host quiescence. Only the declaration and exports go into history."
  (:require [dvergr.agent.room-context :as rc]
            [dvergr.discourse :as d]
            [dvergr.substrate.systems :as systems]
            [is.simm.simulation.adoption :as adoption]
            [is.simm.simulation.history :as history]
            [is.simm.simulation.network :as network]
            [org.replikativ.spindel.yggdrasil :as ygg]))

;; A kind denotes one supported combination. Hosts cannot independently
;; mix strategies (for example, restoring an interpreter from an ID).
(def policies
  {:workspace {:fork :native :merge :native :persist :sources :recover :verify}
   :store     {:fork :native :merge :native :persist :snapshot :recover :verify}
   :sci       {:fork :copy :merge :choose :persist :recipe :recover :reset}
   :evidence  {:fork :signal :merge :join :persist :ids :recover :join}
   :network   {:fork :branch-clock :merge :keep-parent :persist :checkpoint :recover :rewire}
   :pending   {:fork :inspect :merge :require-empty :persist :ids :recover :require-empty}})

(defn- check [ok error id]
  (when-not ok (throw (ex-info (name error) {:type error :component id}))))

(defn- of-kind [schema kind]
  (filter #(= kind (:kind %)) (:components schema)))

(defn plan
  "Validate a closed version-1 declaration and return its ordered operations."
  [{:keys [version components] :as schema}]
  (check (and (map? schema) (= #{:version :components} (set (keys schema))) (= 1 version)
              (vector? components) (seq components) (every? map? components)) ::invalid-schema nil)
  (check (<= (count (of-kind schema :network)) 1) ::multiple-networks nil)
  (doseq [key [:id :agent :scope :system]
          :let [xs (keep key components)]]
    (check (= (count xs) (count (distinct xs))) ::duplicate key))
  (let [workspaces (set (map :id (of-kind schema :workspace)))]
    (mapv
     (fn [{:keys [id kind libraries workspace agent scope system] :as c}]
       (check (and (keyword? id) (not= :room/schema id)
                   (= (set (keys c))
                      (into #{:id :kind} (case kind
                                           :workspace [:libraries]
                                           :sci [:workspace :agent]
                                           :store [:system]
                                           :evidence [:scope]
                                           :network [:dynamics :speakers]
                                           :pending []
                                           (check false ::unsupported id))))
                   (case kind
                     :workspace (and (vector? libraries) (seq libraries)
                                     (every? simple-symbol? libraries)
                                     (= libraries (vec (distinct libraries))))
                     :sci (and (keyword? agent) (contains? workspaces workspace))
                     :store (and (string? system) (seq system))
                     :evidence (uuid? scope)
                     :network (do (network/validate! c) true)
                     :pending true))
              ::invalid-component id)
       (assoc c :policy (policies kind)))
     components)))

(defn bind!
  "Allocate local signals for a new root. Supply context options per agent
   and a host pending-ID reader per declared pending component."
  [room schema {:keys [options readers] :as host}]
  (plan schema)
  (doseq [{:keys [agent id]} (of-kind schema :sci)]
    (check (map? (get options agent)) ::missing-options id))
  (doseq [{:keys [id]} (of-kind schema :pending)]
    (check (fn? (get readers id)) ::missing-reader id))
  {:room room :schema schema :host host
   :network (when-let [spec (first (of-kind schema :network))] (network/create room spec host))
   :signals (into {} (for [{:keys [id scope]} (of-kind schema :evidence)]
                       [id (adoption/evidence room scope)]))})

(defn- branch! [{:keys [room schema] :as parent} target]
  (let [agents (map :agent (of-kind schema :sci))]
    (doseq [agent agents]
      (check (rc/lookup (:id room) agent) ::missing-context agent))
    (let [child (d/fork-room room {:isolation :ctx})]
      (try
        (doseq [agent agents]
          (check (rc/fork-ctx! room child agent) ::missing-context agent))
        (cond-> (assoc parent :room child :schema target)
          (:network parent) (assoc :network (network/fork! child (:network parent) (:host parent)
                                                         (first (of-kind target :network)))))
        (catch Throwable t (d/discard child) (throw t))))))

(defn fork!
  "Return an owned isolated child. Caller must settle it."
  [parent]
  (branch! parent (:schema parent)))

(defn- revised [schema spec]
  (let [prior (first (of-kind schema :network))
        target (update schema :components
                       #(mapv (fn [c] (if (= :network (:kind c)) spec c)) %))]
    (check (and prior (= :network (:kind spec)) (= (:id prior) (:id spec))
                (= (get-in prior [:dynamics :initial]) (get-in spec [:dynamics :initial])))
           ::incompatible-network (:id spec))
    (plan target)
    target))

(defn variant!
  "Try different dependencies, schedules or speakers with the same cells.
   Incompatible schemas cannot pass the ordinary merge review."
  [parent spec]
  (branch! parent (revised (:schema parent) spec)))

(defn revise-network
  "Prepare a pure migration of the parent's own export after review.
   The host authorizes the revision and reopens with the new schema."
  [body spec]
  (let [schema (revised (:room/schema body) spec)]
    (check (= {} (get-in body [(:id spec) :pending])) ::unresolved (:id spec))
    (assoc body :room/schema schema)))

(defn observe! [{:keys [room signals]} id observation-id]
  (check (contains? signals id) ::unknown-signal id)
  (adoption/observe! room (signals id) observation-id))

(defn- snapshot [room system]
  (check (systems/has? (:ctx room) system) ::missing-store system)
  (let [ref (get (ygg/snapshot-ids (:ctx room)) system)]
    (check (some? ref) ::missing-snapshot system)
    ref))

(defn- pending [binding id]
  (let [ids ((get-in binding [:host :readers id]) (:room binding))]
    (check (and (set? ids) (every? uuid? ids)) ::invalid-pending id)
    ids))

(defn- describe [{:keys [schema room signals] :as binding}]
  (into {:room/schema schema}
        (for [{:keys [id kind libraries agent workspace system]} (:components schema)]
          [id (case kind
                :workspace (adoption/sources room libraries)
                :store (snapshot room system)
                :sci {:agent agent :workspace workspace}
                :evidence (adoption/export-evidence room (signals id))
                :network (network/snapshot (:network binding))
                :pending (pending binding id))])))

(defn export
  "A portable history body. SCI coverage is the reconstruction recipe only."
  [{:keys [schema room] :as binding}]
  (doseq [{:keys [id agent]} (of-kind schema :sci)]
    (check (rc/lookup (:id room) agent) ::missing-context id))
  (describe binding))

(defn- validate-body!
  [{:keys [room schema signals] :as binding} body modes recovering?]
  (check (and (= schema (:room/schema body))
              (= (set (keys body)) (conj (set (map :id (:components schema))) :room/schema)))
         ::incompatible-schema nil)
  (check (and (map? modes) (= (set (keys modes)) (set (map :id (of-kind schema :sci)))))
         ::incomplete-choices nil)
  (doseq [{:keys [id kind libraries workspace agent system]} (:components schema)
          :let [value (get body id)]]
    (case kind
      :workspace (check (= value (adoption/sources room libraries)) ::source-drift id)
      :store (let [actual (snapshot room system)]
               (when recovering? (check (= actual value) ::store-drift id)))
      :sci (do (check (= value {:agent agent :workspace workspace}) ::invalid-recipe id)
               (check (#{:reload :reset} (modes id)) ::invalid-choice id)
               (when (= :reload (modes id))
                 (check (rc/lookup (:id room) agent) ::missing-context id)))
      :evidence (adoption/validate-peer (signals id) value)
      :network (network/check-snapshot! (:network binding) value recovering?)
      :pending (check (= #{} value (pending binding id)) ::unresolved id))))

(defn- apply-body!
  [{:keys [room schema host signals] :as binding} body modes recovering?]
  ;; Validate every component before retiring even the first interpreter.
  (validate-body! binding body modes recovering?)
  (let [loaded (mapv (fn [{:keys [id agent workspace]}]
                       (adoption/activate! room agent (get-in host [:options agent])
                                           (modes id) (get body workspace)))
                     (of-kind schema :sci))]
    (doseq [{:keys [id]} (of-kind schema :evidence)]
      (adoption/join-evidence! room (signals id) (get body id)))
    (when (and recovering? (:network binding))
      (network/install! (:network binding) (get body (get-in binding [:network :spec :id]))))
    {:activations loaded :joined (mapv :id (of-kind schema :evidence))}))

(defn- reset-modes [schema]
  (zipmap (map :id (of-kind schema :sci)) (repeat :reset)))

(defn check-recovery!
  "Validate an approved export against a fresh binding without activating it."
  [binding body]
  (validate-body! binding body (reset-modes (:schema binding)) true))

(defn recover!
  "Reconstruct approved state in a fresh binding over reopened stores."
  [{:keys [schema] :as binding} body]
  (apply-body! binding body (reset-modes schema) true))

(defn start!
  "Load the host-approved workspace for a new room with no working contexts."
  [{:keys [schema room] :as binding}]
  (doseq [{:keys [id agent]} (of-kind schema :sci)]
    (check (nil? (rc/lookup (:id room) agent)) ::already-started id))
  (recover! binding (describe binding)))

(defn review!
  "Check an open child against the exact cut and chosen modes before native
   settlement. Hold the same fence through the host's guarded merge."
  [archive parent child decision-id]
  (let [[cut {:keys [modes]}] (adoption/approved-cut archive (:room parent) (:room child) decision-id)
        body (export child)]
    (check (= :open (d/fork-status (:room child))) ::closed nil)
    (check (= (:schema parent) (:schema child)) ::incompatible-schema nil)
    (doseq [{:keys [id]} (of-kind (:schema parent) :pending)]
      (check (empty? (pending parent id)) ::unresolved id))
    (history/assert-current! archive cut (:room child) body)
    (validate-body! child body modes false)))

(defn finish!
  "Apply a confirmed approval to the immediate parent. Record this receipt
   separately from the next export. Never replay a partial activation blindly."
  [archive parent child decision-id]
  (let [{:keys [cut modes]} (adoption/approved-merge archive (:room parent) (:room child) decision-id)]
    (assoc (apply-body! parent (history/read-cut archive cut) modes false)
           :decision decision-id)))
