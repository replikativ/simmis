(ns is.simm.desktop.mirror-store
  "A private Geschichte repository per selection and grant. The index is
   scratch space. The head and adapter checkpoint advance together. This
   repository never enters the registry of attachable file Memories."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [datahike.api :as d]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.sealed :as sealed])
  (:import [java.util.concurrent Callable Executors Future]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Mirror unavailable" {}))))

(defn- path [id] (str "objects/" (hasch/uuid id)))

;; Object paths stay stable across edits. An interrupted write is reusable
;; only under the exact representation and provider revision that produced it.
(defn- content-key [row]
  (select-keys row [:id :version :max-bytes :mime :export :payload]))

(defn- purpose [row] (str (path (:id row)) "/" (hasch/uuid (content-key row))))

(defn- location [{:keys [private-root credential-key organization-id]} binding]
  (check (and private-root credential-key organization-id binding))
  (let [id (hasch/uuid [::mirror organization-id binding])
        dir (io/file (.getCanonicalFile (io/file private-root)) (str "mirror-" id))
        config {:schema-flexibility :write :keep-history? true
                :store {:backend :file :path (.getPath dir) :id id}}
        scope #(str "mirror/v1/" id "/" %)]
    (check (= dir (.getCanonicalFile dir)))
    [config scope]))

(defn- read-receipts [db open]
  (if-let [data (:mirror/cursor (d/entity db [:mirror/key "receipts"]))]
    (edn/read-string (String. ^bytes (open "receipts" data) "UTF-8"))
    {}))

(defn attention
  "Read only the encrypted receipts. Never create a store, open a file or
   contact the provider to draw the workspace."
  [{:keys [credential-key] :as host} binding]
  (let [[config scope] (location host binding)]
    (when (d/database-exists? config)
      (let [conn (d/connect config)]
        (try
          (let [db @conn]
            (when (d/entity db [:db/ident :mirror/key])
              (let [receipts (read-receipts db #(sealed/unseal-bytes credential-key (scope %1) %2))]
                (not-empty (select-keys (frequencies (map :state (vals receipts)))
                                        [:conflict :unverified :awaiting-upload])))))
          (finally (d/release conn)))))))

(defn- with-store [{:keys [credential-key] :as host} binding f]
  (let [[config scope] (location host binding)]
    (when-not (d/database-exists? config) (d/create-database config))
    (let [conn (d/connect config)]
      (try
        (repo/init! conn {:name "Private mirror"})
        (when-not (d/entity @conn [:db/ident :mirror/key])
          (d/transact conn [{:db/ident :mirror/key :db/valueType :db.type/string
                             :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
                            {:db/ident :mirror/cursor :db/valueType :db.type/bytes
                             :db/cardinality :db.cardinality/one}]))
        (let [head (:geschichte.commit/id (repo/head-commit conn))
              open #(sealed/unseal-bytes credential-key (scope %1) %2)
              read! #(open (purpose %) (repo/read-at conn head (path (:id %))))
              seal #(sealed/seal-bytes credential-key (scope %1) %2)
              cursor (:mirror/cursor (d/entity @conn [:mirror/key "current"]))]
          (check (= (some? head) (some? cursor)))
          (f {:conn conn :head head :seal seal :open open :read! read!
              :receipts (read-receipts @conn open)
              :rows (when head (edn/read-string (String. ^bytes (open "manifest" (repo/read-at conn head "manifest")) "UTF-8")))
              :cursor (when cursor
                        (edn/read-string (String. ^bytes (sealed/unseal-bytes credential-key (scope "cursor") cursor)
                                                  "UTF-8")))}))
        (finally (d/release conn))))))

(defn- encode [data]
  (.getBytes ^String (binding [*print-length* nil *print-level* nil] (pr-str data)) "UTF-8"))

(defn- receipts-tx [seal receipts]
  {:mirror/key "receipts" :mirror/cursor (seal "receipts" (encode receipts))})

(defn- publish [db plan updates]
  (into (repo/prepared-commit-tx db plan) updates))

(defn fingerprint [^bytes data]
  {:bytes (alength data)
   :sha256 (.formatHex (java.util.HexFormat/of)
                       (.digest (java.security.MessageDigest/getInstance "SHA-256") data))})

(defn accept!
  "Commit the reviewed bytes and the single attempt together. Leave the
   provider cursor at its last observation. A local payload never qualifies
   for reuse as a downloaded revision, even after an interrupted upload."
  [host binding display live! invalidate!]
  (with-store host binding
    (fn [{:keys [conn head seal rows receipts read!]}]
      (let [{:keys [file version before after content]} display
            row (some #(when (= file (:id %)) %) rows)
            _ (check (and (= (:head display) (str head)) (= version (:version row))
                          (= 2 (:payload row)) (not (:export row))
                          (= before (if content (fingerprint (read! row)) (files/decode (read! row))))))
            data (or content (.getBytes ^String after "UTF-8"))
            _ (check (and (<= (alength ^bytes data) files/max-bytes)
                          (or (nil? content) (= after (fingerprint data)))
                          (<= (+ (alength ^bytes data) (reduce + 0 (keep :max-bytes (remove #{row} rows))))
                              (* 1024 1024 1024))))
            local (assoc row :payload (random-uuid) :max-bytes (alength data))
            manifest (mapv #(if (= row %) local %) rows)
            plan (repo/prepare-files conn {(path file) (seal (purpose local) data)
                                           "manifest" (seal "manifest" (encode manifest))}
                                     {:basis head :discard-changes? true
                                      :message "Accept private file proposal" :author "Simmis"})
            commit (get-in plan [:commit :geschichte.commit/id])
            receipt {:commit commit :row local
                     :state (if (= "file-manual-v1" (:action display)) :awaiting-upload :unverified)}]
        (locking (:fence host)
          (live!)
          (check commit)
          (invalidate!)
          (d/transact conn [[:db.fn/call publish plan [(receipts-tx seal (assoc receipts file receipt))]]])
          commit)))))

(defn keep-provider! [host binding revision file attempt live!]
  (with-store host binding
    (fn [{:keys [conn head seal receipts]}]
      (locking (:fence host)
        (live!)
        (check (and (= revision (str head)) (string? attempt)
                    (= attempt (str (get-in receipts [file :commit])))
                    (#{:conflict :unverified :awaiting-upload} (get-in receipts [file :state]))))
        (d/transact conn [(receipts-tx seal (dissoc receipts file))])
        {:head revision :resolved true}))))

(defn conflict! [host binding file commit]
  (with-store host binding
    (fn [{:keys [conn seal receipts]}]
      (check (= commit (get-in receipts [file :commit])))
      (d/transact conn [(receipts-tx seal (assoc-in receipts [file :state] :conflict))]))))

(defn- accepted [{:keys [conn open]} {:keys [commit row]}]
  (open (purpose row) (repo/read-at conn commit (path (:id row)))))

(defn- reconcile
  "Only the verified provider tree can establish sync. Keep unresolved
   commits across refresh and restart. Never replay an upload here."
  [{:keys [conn open receipts rows read!] :as store} current]
  (let [index (into {} (map (juxt :id identity)) current)
        unchanged? (= rows current)
        work (delay (repo/worktree conn))]
    (reduce-kv
      (fn [out id {:keys [row state synced-version] :as receipt}]
        (let [{:keys [version skipped max-bytes] :as remote} (index id)]
          (cond
            (= :synced state) (if (= version synced-version) out (dissoc out id))
            (or (nil? remote) skipped) (assoc-in out [id :state] :conflict)
            (= version (:version row)) out
            (and (= max-bytes (:max-bytes row))
                 (java.util.Arrays/equals
                   ^bytes (accepted store receipt)
                   ^bytes (if unchanged? (read! remote)
                              (open (purpose remote) (repo/read-entry conn (get @work (path id)))))))
            (assoc out id {:state :synced :synced-version version :commit (:commit receipt)})
            :else (assoc-in out [id :state] :conflict))))
      receipts receipts)))

(defn- inventory [rows]
  (check (and (vector? rows) (<= (count rows) 2500)
              (every? (fn [{:keys [id name folders version skipped max-bytes]}]
                        (and (string? id) (seq id) (string? name) (seq name)
                             (vector? folders) (every? string? folders)
                             (or skipped (and (string? version) (seq version) (nat-int? max-bytes)
                                              (<= max-bytes files/max-bytes))))) rows)
              (= (count rows) (count (set (map :id rows))))
              (<= (reduce + 0 (keep :max-bytes (remove :skipped rows))) (* 1024 1024 1024))))
  (let [manifest (mapv #(if (:skipped %) % (assoc % :payload 2)) (sort-by :id rows))]
    (check (<= (alength ^bytes (encode manifest)) 2097152))
    manifest))

(defn- reusable? [{:keys [conn open]} entry row]
  (when entry
    (try
      (let [data (open (purpose row) (repo/read-entry conn entry))]
        (<= (alength ^bytes data) (:max-bytes row)))
      ;; Only unpublished working entries reach this check. A missing
      ;; blob or content error can be raised before authentication.
      (catch InterruptedException e (throw e))
      (catch Exception _ false))))

(defn- verify-rows! [verify! live! rows]
  ;; Check metadata concurrently, but never hold multiple file payloads.
  ;; Join every request before releasing the selection or publishing.
  (when (and verify! (seq rows))
    (with-open [pool (Executors/newVirtualThreadPerTaskExecutor)]
      (doseq [batch (partition-all 8 rows)]
        (live!)
        (let [requests (mapv (fn [row]
                               (.submit pool ^Callable (bound-fn [] (live!) (verify! row))))
                             batch)]
          (doseq [^Future request requests] (.get request)))))))

(defn- stage! [{:keys [conn head seal rows] :as store} next-rows download! verify! live!]
  (let [options {:message "Refresh private files" :author "Simmis" :basis head :discard-changes? true}]
    (if (= rows next-rows)
      (repo/prepare-files conn {} options)
      (let [before (into {} (map (juxt :id content-key)) (remove :skipped rows))
            after (remove :skipped next-rows)
            wanted (set (map (comp path :id) after))
            published (if head (repo/tree conn :head) {})
            work (repo/worktree conn)
            unchanged? #(= (content-key %) (before (:id %)))
            changed (remove unchanged? after)
            reusable (into #{}
                           (for [row changed
                                 :let [p (path (:id row))]
                                 :when (and (not= (work p) (published p))
                                            (do (live!) (reusable? store (work p) row)))]
                             (:id row)))
            restore (for [row after :when (unchanged? row)
                          :let [p (path (:id row))] :when (not= (work p) (published p))] p)]
        ;; Never stage a removed, restricted or reverted object from a
        ;; partial attempt. The manifest and the index are rebuilt below.
        (verify-rows! verify! live! (filter #(reusable (:id %)) changed))
        (when (seq restore)
          (repo/restore-paths! conn restore {:source :head}))
        ;; Never let the delta writer use damaged scratch as a base.
        (doseq [p (keys work)
                :when (if (= p "manifest")
                        (not= (work p) (published p))
                        (not (wanted p)))]
          (live!)
          (repo/remove! conn p))
        (doseq [row changed :when (not (reusable (:id row)))]
          (live!)
          (let [data (download! row)]
            (check (and (bytes? data) (<= (alength ^bytes data) (:max-bytes row))))
            (live!)
            (let [p (path (:id row))]
              (when (and (work p) (not= (work p) (published p))) (repo/remove! conn p))
              (repo/write! conn p (seal (purpose row) data)))))
        (live!)
        (repo/write! conn "manifest" (seal "manifest" (encode next-rows)))
        (repo/stage-all! conn)
        (repo/prepare-commit conn options)))))

(defn- listing [rows]
  (mapv #(select-keys % [:id :name :folders :skipped]) rows))

(defn- owner-listing [rows receipts]
  {:files (mapv (fn [file]
                  (if-let [state (get-in receipts [(:id file) :state])]
                    (assoc file :publication state) file))
                (listing rows))
   :unresolved (count (remove #(= :synced (:state %)) (vals receipts)))})

(defn refresh!
  "Caller serializes operations and supplies the final authority fence.
   A scan returns the whole current inventory, a version-checked download
   and a final check that rejects changes during preparation."
  [host binding scan! live!]
  (with-store host binding
    (fn [{:keys [conn head seal cursor] :as store}]
      (live!)
      (let [{:keys [rows download! verify! finish!]} (scan! cursor)
            rows (inventory rows)
            plan (stage! store rows download! verify! live!)
            next-cursor (finish!)
            _ (check (and next-cursor (<= (alength ^bytes (encode next-cursor)) 4194304)))
            receipts (reconcile store rows)
            updates (cond-> [{:mirror/key "current" :mirror/cursor (seal "cursor" (encode next-cursor))}]
                      (not= receipts (:receipts store)) (conj (receipts-tx seal receipts)))
            revision (or (get-in plan [:commit :geschichte.commit/id]) head)]
        (locking (:fence host)
          (live!)
          (when (or (:commit plan) (not= cursor next-cursor) (< 1 (count updates)))
            (d/transact conn [[:db.fn/call publish plan updates]]))
          (assoc (owner-listing rows receipts) :head (str revision) :updated? (boolean (:commit plan))))))))

(defn inspect
  "Read the current listing or one preview after checking the source.
   The caller chooses a row by private ID or by position in a shared view."
  [host binding scan! live! revision choose & [owner?]]
  (with-store host binding
    (fn [{:keys [head cursor rows read! receipts] :as store}]
      (live!)
      (check (and head (= revision (str head))))
      (let [row (when choose (choose rows))
            _ (when choose (check (and row (not (:skipped row)))))
            {current :rows finish! :finish! verify! :verify!} (scan! cursor)]
        (check (= rows (inventory current)))
        (let [data (when row (read! row))
              text (when data (files/decode data))
              receipt (when (and owner? row) (get receipts (:id row)))
              local (when (and receipt (not= :synced (:state receipt)))
                      (accepted store receipt))]
          (check (finish!))
          ;; A listing discloses the paths of siblings as well. A quiet
          ;; provider change feed can lag direct item access checks.
          (verify-rows! verify! live! (remove :skipped rows))
          (locking (:fence host)
            (live!)
            (with-meta
              (cond-> (assoc (if owner? (owner-listing rows receipts) {:files (listing rows)}) :head revision)
              row (assoc :name (:name row) :size (alength ^bytes data))
              (and text (<= (count text) 8192) (nil? (:export row))
                   (not (re-find #"\r(?!\n)" text))
                   (not (and (re-find #"\r\n" text) (re-find #"(?<!\r)\n" text)))
                   (re-find #"(?i)\.(txt|md)$" (:name row)))
              (assoc :editable {:id (:id row) :version (:version row)
                                :path (conj (:folders row) (:name row))})
              (and owner? row (nil? (:export row)))
              (assoc :original {:id (:id row) :version (:version row) :path (conj (:folders row) (:name row))})
              local (assoc :local-state (:state receipt) :attempt (str (:commit receipt)) :local-size (alength ^bytes local))
              (and local (<= (alength ^bytes local) 24576)) (assoc :accepted-text (files/decode local))
              (and owner? text (> (count text) 8192)) (assoc :truncated? true)
              text (assoc :text (subs text 0 (min 8192 (count text)))))
              (when owner? {:provider data :local local}))))))))

(defn preview [host binding scan! live! revision id]
  (inspect host binding scan! live! revision #(some (fn [row] (when (= id (:id row)) row)) %) true))
