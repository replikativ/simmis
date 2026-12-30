(ns is.simm.simulation.store
  "What a simulation leaves on disk: what was done in it, and its state now and
   then. The rest is run again.

   A simulation has a small Datahike database of its own, so it can be copied,
   replicated and deleted by itself. A copy is a branch of it and shares all that
   happened before. The functions take a connection to one branch and don't care
   who made that, so the fork of a room can bring its own through Yggdrasil.

   Rules are pure, so what people did is the truth and a saved state only saves
   time. For that a run from a saved state must go exactly like the one that saved
   it. Equal maps can still list their entries in another order. Every tick can
   become the start of a copy. `after-step` gives live and replayed rules the
   same data they would see after opening that copy. Only checkpoints write it.

   A state is stored in parts named by their content, one for each large value of
   the outermost map. A part that didn't change is stored once. One writer."
  (:require [boring.core :as boring]
            [clojure.edn :as edn]
            [datahike.api :as d]
            [datahike.blob :as blob]
            [datahike.gc-guard :as guard]
            [datahike.versioning :as versioning]
            [konserve.binary :as binary]
            [konserve.core :as k])
  (:import [java.util Arrays]))

(def every "Ticks between two saved states." 600)
(def ^:private large "Bytes from which a value is a part of its own." 1024)
(def ^:private blocking {:sync? true})

(def ^:private schema
  (mapv (fn [[ident type & {:as more}]]
          (merge {:db/ident ident :db/valueType type :db/cardinality :db.cardinality/one} more))
        [[:simulation/id :db.type/uuid :db/unique :db.unique/identity]
         [:simulation/about :db.type/string]
         ;; In order: the tick that took it, times 1000, and its place there.
         [:act/n :db.type/long :db/unique :db.unique/identity]
         [:act/value :db.type/string]
         [:act/actor :db.type/string]
         [:act/at :db.type/instant]
         [:save/tick :db.type/long :db/unique :db.unique/identity]
         [:save/running? :db.type/boolean]
         [:save/state :db.type/store-ref]
         [:save/parts :db.type/store-ref :db/cardinality :db.cardinality/many]
         ;; Only in the first branch. A deleted copy leaves its id, which links to
         ;; it may still name.
         [:copy/id :db.type/long :db/unique :db.unique/identity]
         [:copy/branch :db.type/keyword]
         [:copy/about :db.type/string]
         [:copy/used :db.type/instant]
         [:copy/kept? :db.type/boolean]]))

;; States

(defn- bytes-of ^bytes [value]
  (try (boring/encode value {:profile :archival})
       (catch Exception e
         (throw (ex-info (str "The state holds something that cannot be saved. Use only plain data in it. " (ex-message e))
                         {:type ::not-data} e)))))

(defn- assembled [{:keys [whole small parts]} value-of]
  (if parts
    (reduce (fn [m [key id]] (assoc m key (value-of id))) small parts)
    whole))

(defn pack
  "A state as it would be read again in `:state`, and what to write for it: the
   `:blobs` by id, and the ids of the `:root` and its `:parts`. `known` is the
   `:known` of an earlier pack, whose values needn't be looked at again. It keeps
   the bytes of a part until `save!` wrote them."
  ([state] (pack state nil))
  ([state known]
   (let [split (when (map? state)
                 (reduce-kv (fn [acc key value]
                              (let [[seen id bytes] (get known key)]
                                (if (and id (identical? seen value))
                                  (cond-> (-> acc (update :parts conj [key id]) (assoc-in [:values id] value))
                                    bytes (assoc-in [:blobs id] bytes))
                                  (let [bytes (bytes-of value)]
                                    (if (< (alength bytes) large)
                                      (assoc-in acc [:small key] value)
                                      (let [id (blob/blob-id bytes)]
                                        (-> acc (update :parts conj [key id]) (assoc-in [:blobs id] bytes)
                                            (assoc-in [:values id] (boring/decode bytes)))))))))
                            {:small {} :parts [] :blobs {} :values {}} state))
         root (bytes-of (if split (select-keys split [:small :parts]) {:whole state}))
         id (blob/blob-id root)
         read (assembled (boring/decode root) (:values split))]
     {:state read :root id :parts (mapv second (:parts split)) :blobs (assoc (:blobs split) id root)
      :known (into {} (for [[key id] (:parts split)] [key [(get read key) id (get-in split [:blobs id])]]))})))

(defn after-step
  "The state that the next tick and every viewer will see. An unchanged
   world is already in storage order. Reuse unchanged parts of other worlds."
  [before known after]
  (if (identical? before after)
    {:state before :known known}
    (select-keys (pack after known) [:state :known :root])))

(defn- write-blobs! [store blobs]
  (doseq [[id bytes] blobs]
    (k/bassoc store id bytes blocking)))

(defn- read-blob [store id]
  (let [bytes (k/bget store id (binary/to-bytes blocking) blocking)]
    (when-not (and bytes (= id (blob/blob-id bytes)))
      (throw (ex-info "A saved state is damaged" {:type ::damaged :id id})))
    (boring/decode bytes)))

(defn save!
  "Keep the state at a tick. Gives what `pack` gives. Go on with its `:state`."
  [conn {:keys [tick state running? known] :or {running? true}}]
  (let [{:keys [root parts blobs] :as packed} (pack state known)]
    ;; No collection may run between the parts and the transaction that names them.
    (guard/with-unreferenced-writes (get-in (:config @conn) [:store :id])
      (write-blobs! (:store @conn) blobs)
      (d/transact conn [(cond-> {:save/tick tick :save/running? running? :save/state root}
                          (seq parts) (assoc :save/parts parts))]))
    (update packed :known update-vals #(subvec % 0 2))))

(defn- saved
  "The last saved state up to `tick`. If it is damaged, an earlier one takes its
   place, from which the rest is run again `:until` the tick of the last."
  [conn tick]
  (let [db @conn store (:store db)
        ticks (sort > (d/q '[:find [?t ...] :in $ ?until :where [_ :save/tick ?t] [(<= ?t ?until)]] db tick))
        row #(d/pull db '[*] [:save/tick %])]
    (when (empty? ticks) (throw (ex-info "The simulation has no saved state" {:type ::damaged})))
    (loop [[at & earlier] ticks]
      (let [found (try (let [{:keys [parts] :as root} (read-blob store (:save/state (row at)))
                             state (assembled root #(read-blob store %))]
                         {:tick at :state state :until (first ticks) :running? (not (false? (:save/running? (row (first ticks)))))
                          :known (into {} (for [[key id] parts] [key [(get state key) id]]))})
                       (catch clojure.lang.ExceptionInfo e
                         (when-not (and earlier (= ::damaged (:type (ex-data e)))) (throw e))))]
        (or found (recur earlier))))))

;; What people did

(def most "Acts that one tick can take." 1000)

(defn record!
  "Keep what people did, before anybody sees what comes of it. `acts` are
   `{:value :actor}` in the order in which the tick took them."
  [conn tick acts]
  (when (> (count acts) most) (throw (ex-info "Too many acts for one tick" {:type ::invalid})))
  (d/transact conn (vec (map-indexed (fn [i {:keys [value actor]}]
                                       (cond-> {:act/n (+ (* tick most) i) :act/value (pr-str value) :act/at (java.util.Date.)}
                                         actor (assoc :act/actor (str actor))))
                                     acts))))

(defn recent-inputs
  "Counts for the last n ticks that took inputs, oldest first. Read only
   the ordered numbers, never the input values or the people who sent them."
  [conn tick n]
  (->> (d/rseek-datoms @conn :avet :act/n (dec (* most (inc tick))))
       (take-while #(= :act/n (:a %)))
       (map #(quot (:v %) most))
       (partition-by identity)
       (take n)
       (map (fn [ticks] {:tick (first ticks) :recorded (count ticks)}))
       reverse vec))

(defn acts
  "What was done after one tick up to another: `{:tick :value :actor :at}` in order."
  ([conn] (acts conn -1 Long/MAX_VALUE))
  ([conn after until]
   (->> (d/q '[:find ?n ?value ?at ?e :in $ ?after :where [?e :act/n ?n] [(>= ?n ?after)] [?e :act/value ?value] [?e :act/at ?at]]
             @conn (* most (inc after)))
        (sort-by first)
        (keep (fn [[n value at e]]
                (let [tick (quot n most)]
                  (when (<= tick until)
                    {:tick tick :value (edn/read-string value) :at at :actor (:act/actor (d/entity @conn e))}))))
        vec)))

;; Simulations and their copies

(defn- config [{:keys [id path]}]
  {:store (if path {:backend :file :path path :id id} {:backend :memory :id id})
   :schema-flexibility :write
   ;; Acts and states are never changed, so nothing would be in the history.
   :keep-history? false
   :value-caps {:max-string-length 0}
   :index-config {:diff-buf-size 128}
   :writer {:backend :self :writer-ownership :exclusive}})

(defn about [conn] (some-> (d/q '[:find ?a . :where [_ :simulation/about ?a]] @conn) edn/read-string))

(defn copies
  "The copies of a simulation: `{:id :branch :used :kept?}` and what `copy!` was told."
  [conn]
  (->> (d/q '[:find [(pull ?e [*]) ...] :where [?e :copy/branch]] @conn)
       (map (fn [{:copy/keys [id branch about used kept?]}]
              (assoc (edn/read-string about) :id id :branch branch :used used :kept? (boolean kept?))))
       (sort-by :id)
       vec))

(defn- tidy!
  "Remove branches that no copy names, which a crash can leave."
  [conn]
  (locking conn
    (doseq [branch (remove (into #{:db} (map :branch) (copies conn)) (versioning/branches conn))]
      (versioning/delete-branch! conn branch))))

(defn open!
  "Connect to the simulation `id` in the folder `path`, or in memory without one.
   A new one begins with the state that `begin` gives. `facts` say what it is of."
  [{:keys [id path] :as place} facts begin]
  (let [config (config place)]
    (when-not (d/database-exists? config) (d/create-database config))
    (let [conn (d/connect config)]
      (try
        (when-let [new (seq (remove #(d/entity @conn [:db/ident (:db/ident %)]) schema))] (d/transact conn (vec new)))
        ;; It exists once it says what it is, after its first state.
        (when-not (about conn)
          (save! conn {:tick 0 :state (begin)})
          (d/transact conn [{:simulation/id id :simulation/about (pr-str facts)}]))
        (tidy! conn)
        conn
        (catch Throwable e (d/release conn) (throw e))))))

(defn close! [conn] (d/release conn))

(defn open-copy! [conn branch]
  (d/connect (assoc (:config @conn) :branch branch)))

(defn copy!
  "Let another history begin at `tick` of the one of `conn`, where the state was
   `state`. `main` is the first branch, which lists all copies. `facts` say how
   it came about. Gives the copy as in `copies`, its `:conn` and its `pack`."
  [main conn {:keys [tick state facts]}]
  ;; Allocate the id, publish the branch and record its name under the same
  ;; lock that protects the collector’s view of the live branches.
  (locking main
    (let [branch (keyword (str "copy-" (random-uuid)))
          id (inc (reduce max 0 (d/q '[:find [?id ...] :where [_ :copy/id ?id]] @main)))]
      (versioning/branch! conn (get-in @conn [:config :branch] :db) branch)
      (let [new (open-copy! main branch)]
        (try
          (let [later (d/q '[:find [?e ...] :in $ ?tick ?n
                             :where (or-join [?e ?tick ?n]
                                             (and [?e :save/tick ?t] [(> ?t ?tick)])
                                             (and [?e :act/n ?a] [(>= ?a ?n)]))]
                           @new tick (* most (inc tick)))]
            (when (seq later) (d/transact new (mapv #(vector :db/retractEntity %) later))))
          (let [packed (save! new {:tick tick :state state})]
            ;; Without this row nobody finds the branch, so it comes last.
            (d/transact main [{:copy/id id :copy/branch branch :copy/about (pr-str facts) :copy/used (java.util.Date.)}])
            (merge packed facts {:id id :branch branch :conn new}))
          (catch Throwable e (d/release new) (throw e)))))))

(defn change-copy!
  "Note that a copy was `:used` at a moment, whether it is `:kept?`, or other
   `:facts` instead of those that `copy!` was told."
  [main id {:keys [used kept? facts]}]
  (d/transact main [(cond-> {:db/id [:copy/id id]}
                      used (assoc :copy/used used)
                      (some? kept?) (assoc :copy/kept? kept?)
                      facts (assoc :copy/about (pr-str facts)))]))

(defn delete-copy!
  "Forget a copy for good. Close it first. Its id is not given out again."
  [main {:keys [id branch]}]
  (locking main
    (d/transact main (mapv #(vector :db/retract [:copy/id id] %) [:copy/branch :copy/about :copy/used :copy/kept?]))
    (versioning/delete-branch! main branch)))

(defn collect!
  "Give back the space of deleted copies and of earlier versions of the index,
   which every transaction leaves. Ticks and saves continue on existing branches."
  [main]
  (locking main
    ;; Submission is asynchronous. Keep the branch set stable until the sweep
    ;; finishes, even when someone interrupts the thread awaiting its result.
    (let [done (d/gc-storage main (java.util.Date.))]
      (try (count @done)
           (catch InterruptedException e
             (while (not (realized? done))
               (try @done (catch InterruptedException _)))
             (throw e))))))

(defn resume
  "The last tick that is known to have happened, or `until`. `advance` gives the
   state after a tick from the tick, the state before and the values of its acts.
   Gives `:tick`, `:state`, `:running?`, `:known` and all states since the saved
   one in `:past`. If the rules fail on the way it stops there, with a `:failure`."
  ([conn advance] (resume conn advance nil))
  ([conn advance until]
   (let [{:keys [tick state running? known] last :until} (saved conn (or until Long/MAX_VALUE))
         todo (group-by :tick (acts conn tick (or until Long/MAX_VALUE)))
         end (or until (reduce max last (keys todo)))]
     (loop [tick tick state state known known past [state]]
       (let [next (inc tick)
             {:keys [failure] :as after}
             (when (< tick end)
               (try (after-step state known (advance next state (mapv :value (get todo next))))
                    (catch Throwable e {:failure e})))]
         (if (and after (not failure))
           (recur next (:state after) (:known after) (conj past (:state after)))
           {:tick tick :state state :known known :past past :failure failure
            :running? (and (not failure) (or running? (boolean (some #(> % last) (keys todo)))))}))))))

(defn same? "Whether two states would be stored as the same bytes." [a b]
  (Arrays/equals (bytes-of a) (bytes-of b)))

;; A batch has a separate clock from a live simulation. Commit the next
;; seed and its accumulated figures in one transaction, never one without
;; the other. One host owns the writer, as for a live simulation.
(defn open-batches! [place]
  (let [config (assoc (config place) :value-caps {:max-bytes-length 0})]
    (when-not (d/database-exists? config) (d/create-database config))
    (let [conn (d/connect config)]
      (try
        (when-not (d/entity @conn [:db/ident :batch/id])
          (d/transact conn [{:db/ident :batch/id :db/valueType :db.type/uuid
                             :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
                            {:db/ident :batch/progress :db/valueType :db.type/bytes
                             :db/cardinality :db.cardinality/one}]))
        conn
        (catch Throwable e (d/release conn) (throw e))))))

(defn batch [conn id]
  (some-> (d/entity @conn [:batch/id id]) :batch/progress boring/decode))

(defn checkpoint! [conn {:keys [id] :as progress}]
  (d/transact conn [{:batch/id id :batch/progress (bytes-of progress)}])
  progress)
