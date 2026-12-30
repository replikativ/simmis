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

(defn- with-store [{:keys [private-root credential-key organization-id]} binding f]
  (check (and private-root credential-key organization-id binding))
  (let [id (hasch/uuid [::mirror organization-id binding])
        dir (io/file (.getCanonicalFile (io/file private-root)) (str "mirror-" id))
        config {:schema-flexibility :write :keep-history? true
                :store {:backend :file :path (.getPath dir) :id id}}
        scope #(str "mirror/v1/" id "/" %)]
    (check (= dir (.getCanonicalFile dir)))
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
              :rows (when head (edn/read-string (String. ^bytes (open "manifest" (repo/read-at conn head "manifest")) "UTF-8")))
              :cursor (when cursor
                        (edn/read-string (String. ^bytes (sealed/unseal-bytes credential-key (scope "cursor") cursor)
                                                  "UTF-8")))}))
        (finally (d/release conn))))))

(defn- encode [data]
  (.getBytes ^String (binding [*print-length* nil *print-level* nil] (pr-str data)) "UTF-8"))

(defn- publish [db plan cursor]
  (conj (repo/prepared-commit-tx db plan) {:mirror/key "current" :mirror/cursor cursor}))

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
            checkpoint (seal "cursor" (encode next-cursor))
            revision (or (get-in plan [:commit :geschichte.commit/id]) head)]
        (locking (:fence host)
          (live!)
          (when (or (:commit plan) (not= cursor next-cursor))
            (d/transact conn [[:db.fn/call publish plan checkpoint]]))
          {:head (str revision) :updated? (boolean (:commit plan))
           :files (listing rows)})))))

(defn inspect
  "Read the current listing or one preview after checking the source.
   The caller chooses a row by private ID or by position in a shared view."
  [host binding scan! live! revision choose]
  (with-store host binding
    (fn [{:keys [head cursor rows read!]}]
      (live!)
      (check (and head (= revision (str head))))
      (let [row (when choose (choose rows))
            _ (when choose (check (and row (not (:skipped row)))))
            {current :rows finish! :finish! verify! :verify!} (scan! cursor)]
        (check (= rows (inventory current)))
        (let [data (when row (read! row))
              text (when data (files/decode data))]
          (check (finish!))
          ;; A listing discloses the paths of siblings as well. A quiet
          ;; provider change feed can lag direct item access checks.
          (verify-rows! verify! live! (remove :skipped rows))
          (locking (:fence host)
            (live!)
            (cond-> {:head revision :files (listing rows)}
              row (assoc :name (:name row) :size (alength ^bytes data))
              (and text (<= (count text) 8192) (nil? (:export row))
                   (not (re-find #"\r(?!\n)" text))
                   (not (and (re-find #"\r\n" text) (re-find #"(?<!\r)\n" text)))
                   (re-find #"(?i)\.(txt|md)$" (:name row)))
              (assoc :editable {:id (:id row) :version (:version row)
                                :path (conj (:folders row) (:name row))})
              text (assoc :text (subs text 0 (min 8192 (count text)))))))))))

(defn preview [host binding scan! live! revision id]
  (inspect host binding scan! live! revision #(some (fn [row] (when (= id (:id row)) row)) %)))
