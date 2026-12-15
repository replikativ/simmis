(ns is.simm.simulation.history
  "Host-side review of quiescent room cuts. Use a separate Datahike archive
   outside the candidate worlds. Decisions here never settle a live fork."
  (:require [clojure.edn :as edn]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [dvergr.rooms.forks :as forks]
            [hasch.core :as hasch]
            [org.replikativ.spindel.yggdrasil :as ygg]))

(defn install! [conn]
  (let [schema (for [[attr type] [[:cut/id :db.type/uuid]
                                  [:cut/header :db.type/string]
                                  [:cut/body :db.type/string]
                                  [:cut/event :db.type/string]]
                     :when (nil? (dh/entity @conn [:db/ident attr]))]
                 (cond-> {:db/ident attr :db/valueType type :db/cardinality :db.cardinality/one}
                   (= attr :cut/id) (assoc :db/unique :db.unique/value)))]
    (when (seq schema) (dh/transact conn (vec schema))))
  conn)

(defn- check [ok error]
  (when-not ok (throw (ex-info (name error) {:type error}))))

(defn- encode [data]
  (let [s (binding [*print-length* nil *print-level* nil] (pr-str data))]
    (check (= data (edn/read-string s)) ::nonportable)
    s))

(defn- header [db id]
  (some-> (dh/entity db [:cut/id id]) :cut/header edn/read-string))

(defn- append-cut [db h body]
  (let [{:keys [links room parent id fork]} (edn/read-string h)]
    (doseq [[rel target] links]
      (let [prior (header db target)]
        (check prior ::missing-ancestor)
        (check (case rel
                 :fork (= parent (:room prior))
                 :revision (and (= room (:room prior)) (= (:fork prior) fork))
                 :merged-from (= room (:parent prior))
                 (:within :resampled-from :evaluates) true
                 false) ::invalid-edge)))
    [{:cut/id id :cut/header h :cut/body body}]))

(defn- basis [room]
  (let [fork (d/fork-descriptor room)]
    {:room (:id room) :parent (:fork/parent-id fork) :fork (:fork/id fork)
     :stores (ygg/snapshot-ids (:ctx room))
     :storage-token (forks/state-token room)}))

(defn prepare-cut
  "Call under the host's quiescence fence. Components are an explicit,
   self-contained export. Links point back to immutable cut IDs."
  [room links components id]
  (let [{:keys [fork] :as state} (basis room)]
    (check (and (map? components) (seq components) (every? keyword? (keys components))
                (map? links) (every? uuid? (vals links))) ::invalid-cut)
    (check (if fork
             (and (= :open (d/fork-status room))
                  (not= (contains? links :fork) (contains? links :revision)))
             (and (not (forks/fork? room)) (not (contains? links :fork)))) ::invalid-origin)
    (let [body (encode components)
          h (assoc state :id id :links links :components (set (keys components)))
          cut (assoc h :token (hasch/uuid [h body]))]
      (check (uuid? id) ::invalid-cut)
      {:cut cut :tx [[:db.fn/call append-cut (encode cut) body]]})))

(defn capture! [conn room links components]
  (let [{:keys [cut tx]} (prepare-cut room links components (random-uuid))]
    (dh/transact conn tx)
    cut))

(defn read-cut [conn id]
  (let [db @conn h (header db id)]
    (check h ::unknown-cut)
    (when-let [body (:cut/body (dh/entity db [:cut/id id]))]
      (check (= (:token h) (hasch/uuid [(dissoc h :token) body])) ::corrupt-cut)
      (edn/read-string body))))

(defn assert-current!
  "Check a fresh export under the same fence as the intended action.
   Does not grant authority or fence concurrent writers."
  [conn {:keys [id token]} room components]
  (let [h (header @conn id)]
    (check (and token (= token (:token h))
                (= (basis room) (select-keys h [:room :parent :fork :stores :storage-token]))
                (= components (read-cut conn id)) (some? components)) ::stale)))

(defn changes [conn before after]
  (let [a (read-cut conn before) b (read-cut conn after)]
    (check (and a b) ::released)
    (into {} (for [k (into (set (keys a)) (keys b))
                   :when (not= (find a k) (find b k))]
               [k {:before (select-keys a [k]) :after (select-keys b [k])}]))))

(defn- append-event [db encoded]
  (let [{:keys [cut token op]} (edn/read-string encoded)
        row (dh/entity db [:cut/id cut])]
    (check (and token (= token (:token (header db cut)))) ::stale)
    (check (:cut/body row) ::released)
    (cond-> [{:cut/event encoded}]
      (= :release op) (conj [:db/retract (:db/id row) :cut/body (:cut/body row)]))))

(defn record!
  "Record a host-attributed assessment or release. Approval is advisory.
   Release removes this payload from the current view, keeping all edges."
  [conn {:keys [id token]} op {:keys [kind actor reason] :as attribution}]
  (check (and (#{:approve :reject :release} op) (#{:human :agent :smc} kind)
              actor (string? reason) (seq reason)) ::invalid-event)
  (let [event (assoc attribution :op op :cut id :token token :id (random-uuid))]
    (dh/transact conn [[:db.fn/call append-event (encode event)]])
    event))

(defn graph
  "One consistent DB view. Return headers and events without loading bodies.
   Edges point forward. Transaction order is archive order."
  [conn]
  (let [db @conn
        rows (fn [attr]
               (sort-by first (dh/q '[:find ?tx ?s :in $ ?a :where [?e ?a ?s ?tx]] db attr)))
        events (mapv (fn [[tx s]] (assoc (edn/read-string s) :tx tx)) (rows :cut/event))
        released (into #{} (comp (filter #(= :release (:op %))) (map :cut)) events)
        nodes (mapv (fn [[tx s]]
                      (let [h (edn/read-string s)]
                        (assoc h :tx tx :retained? (not (contains? released (:id h))))))
                    (rows :cut/header))]
    {:nodes nodes :events events
     :edges (vec (for [{:keys [links id]} nodes [rel source] links]
                   {:from source :to id :relation rel}))}))

(defn ancestry
  "Restrict a graph to the chosen cut, its transitive predecessors and
   their assessments. Pass a set of relations for a narrower traversal."
  ([g id] (ancestry g id #{:revision :fork :merged-from :within :resampled-from :evaluates}))
  ([{:keys [nodes edges events]} id relations]
   (check (some #(= id (:id %)) nodes) ::unknown-cut)
   ;; The writer only accepts references to older cuts. Visit descendants first.
   (let [seen (reduce (fn [ids node]
                        (if (contains? ids (:id node))
                          (into ids (vals (select-keys (:links node) relations)))
                          ids))
                      #{id} (rseq nodes))]
     {:nodes (filterv #(contains? seen (:id %)) nodes)
      :edges (filterv #(and (contains? seen (:to %)) (contains? relations (:relation %))) edges)
      :events (filterv #(contains? seen (:cut %)) events)})))

(defn- save-trials [db rows]
  (vec
   (mapcat
    (fn [[h body event]]
      (let [{:keys [id token]} (edn/read-string h)]
        (if-let [existing (header db id)]
          (do (check (= token (:token existing)) ::conflicting-replay) [])
          (cond-> (append-cut db h body)
            event (conj {:cut/event event})))))
    rows)))

(defn- trial-id [admission i] (hasch/uuid [::trial admission i]))

(defn retained-trials
  "Return a completed batch in proposal order. A released body cannot be replayed."
  [conn admission n]
  (when (header @conn (trial-id admission 0))
    (mapv (fn [i]
            (let [id (trial-id admission i)
                  body (read-cut conn id)]
              (check body ::released)
              (assoc body :id id)))
          (range n))))

(defn prepare-trials
  "Archive one evaluation batch and its rejection decisions together.
   Trial IDs are deterministic for a given admission and position. A retry
   cannot overwrite a result or resurrect a released body."
  [conn base admission trials]
  (let [origin (header @conn base)
        _ (check (and origin (uuid? admission) (seq trials)) ::invalid-population)
        rows (mapv
              (fn [i {:keys [parent result rejection evaluates]}]
                (let [id (trial-id admission i)
                      body (encode result)
                      h {:id id :room (:room origin) :experiment admission
                         :components (set (keys result))
                         :links (cond-> {:within base}
                                  parent (assoc :resampled-from parent)
                                  evaluates (assoc :evaluates evaluates))}
                      token (hasch/uuid [h body])]
                  [(encode (assoc h :token token)) body
                   (when rejection
                     (encode (assoc rejection :op :reject :kind (:kind rejection :smc)
                                    :id (hasch/uuid [::reject id])
                                    :cut id :token token)))]))
              (range) trials)]
    {:tx [[:db.fn/call save-trials rows]]
     :ids (mapv (comp :id edn/read-string first) rows)}))

(defn retain-trials! [conn base admission trials]
  (let [{:keys [tx ids]} (prepare-trials conn base admission trials)]
    (dh/transact conn tx)
    ids))
