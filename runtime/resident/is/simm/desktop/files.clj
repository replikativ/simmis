(ns is.simm.desktop.files
  "One dedicated Geschichte main branch per Memory. The host admits a path
   and holds its policy fence until publication. This store owns its entire
   working tree and index. Readers see only published commits."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.forms :as forms])
  (:import [java.nio.charset StandardCharsets]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- uuid-text? [s]
  (and (string? s) (some-> (parse-uuid s) str (= s))))

(def ^:private schema
  [{:db/ident :file-save/id :db/valueType :db.type/uuid
    :db/cardinality :db.cardinality/one :db/unique :db.unique/value}
   {:db/ident :file-save/actor :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :file-save/digest :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
   {:db/ident :file-save/revision :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}])

(defn install! [conn]
  (repo/init! conn {:name "Memory"})
  (check (= repo/default-branch (repo/current-ref conn)) :unavailable)
  (when-not (d/entity @conn [:db/ident :file-save/id])
    (d/transact conn schema)))

(defn- open! [root id]
  (check (or (#{"team" "studio"} id) (uuid-text? id)) :invalid)
  (let [folder (io/file (.getCanonicalFile (io/file root)) (str "memory-" id))
        _ (check (= folder (.getCanonicalFile folder)) :invalid)
        path (.getPath folder)
        config {:schema-flexibility :write :keep-history? true
                :store {:backend :file :path path :id (hasch/uuid [::store path])}}]
    (when-not (d/database-exists? config) (d/create-database config))
    (let [conn (d/connect config)]
      (try (install! conn) conn
           (catch Throwable e (d/release conn) (throw e))))))

(defn with-stores
  "Inside the host's exclusive profile lease, serve receives a lazy lookup
   function. Finish all uses of the returned connections before leaving serve."
  [root serve]
  (let [stores (atom {})
        lookup (fn [id]
                 (locking stores
                   (check @stores :unavailable)
                   (or (get @stores id)
                       (let [conn (open! root id)]
                         (swap! stores assoc id conn)
                         conn))))]
    (try (serve lookup)
         (finally
           (let [all (locking stores (vals (first (reset-vals! stores nil))))
                 failures (doall (keep #(try (d/release %) nil (catch Throwable e e)) all))]
             (when (seq failures) (throw (first failures))))))))

(defn with-store [root id f]
  (with-stores root #(f (% id))))

(defn head [conn]
  (or (some-> (repo/head-commit conn) :geschichte.commit/id str) "empty"))

(defn- revision! [conn revision]
  (let [r (or revision (head conn))]
    (check (or (= r "empty")
               (and (uuid-text? r) (repo/commit-by-id conn (parse-uuid r))))
           :missing)
    r))

(defn tree
  ([conn] (tree conn nil))
  ([conn revision]
   (let [snapshot (atom @conn)
         r (revision! snapshot revision)
         entries (when-not (= r "empty") (repo/tree-at snapshot (parse-uuid r)))]
     {:revision r :files (mapv (fn [[path entry]] {:path path :size (:size entry)}) entries)})))

(defn history [conn]
  (let [snapshot (atom @conn)]
    {:revision (head snapshot)
     :history (mapv (fn [commit]
                      {:revision (str (:geschichte.commit/id commit))
                       :message (:geschichte.commit/message commit)
                       :author (:geschichte.commit/author commit)
                       :time (.getTime ^java.util.Date (:geschichte.commit/time commit))})
                    (repo/log snapshot {:limit 100}))}))

(defn- utf8? [^String s]
  (and (string? s) (.canEncode (.newEncoder StandardCharsets/UTF_8) s)))

(defn- path! [path]
  ;; Require exact paths. Geschichte normalizes several aliases on input.
  (check (and (utf8? path) (<= (count path) 512)
              (re-find #"(?i)\.(md|markdown)$" path)
              (not (re-find #"[\\:\p{Cntrl}]" path))
              (every? #(and (not (str/blank? %)) (not (#{"." ".." ".git"} (str/lower-case %))))
                      (str/split path #"/" -1)))
         :invalid))

(defn- source [snapshot path revision]
  (when (and (not= revision "empty") (repo/commit-by-id snapshot (parse-uuid revision)))
    (when-let [raw (repo/read-at snapshot (parse-uuid revision) path)]
      (String. ^bytes raw StandardCharsets/UTF_8))))

(defn document [conn {:keys [path revision]}]
  (path! path)
  (let [snapshot (atom @conn)
        r (revision! snapshot revision)
        text (source snapshot path r)]
    (check text :missing)
    (if-let [form (forms/project path text r (partial source snapshot))]
      {:path path :revision r :text text :form form :links []}
      {:path path :revision r :text text
       ;; Plain link hints, never selectors for an implicit read.
       :links (->> (re-seq #"\[\[([^\[\]|\r\n]+)(?:\|[^\[\]\r\n]*)?\]\]" text)
                   (map (comp str/trim second)) (remove str/blank?) distinct vec)})))

(defn receipt [conn actor command]
  (boolean (and actor (uuid-text? command)
                (= actor (:file-save/actor (d/entity @conn [:file-save/id (parse-uuid command)]))))))

(defn- publish [db plan row]
  (conj (repo/prepared-commit-tx db plan) row))

(defn- prepare! [conn actor path bytes]
  ;; An interrupted preparation can leave private stages or untracked content.
  ;; Restore exactly the unpublished paths, including on an unborn branch.
  (let [{:keys [staged unstaged untracked]} (repo/status conn)
        dirty (distinct (concat staged unstaged untracked))]
    (when (seq dirty)
      (repo/restore-paths! conn dirty {:source :head :staged? true :worktree? true})))
  (doseq [p (keys (repo/index-tree conn))]
    (check (not (or (str/starts-with? path (str p "/")) (str/starts-with? p (str path "/"))))
           :conflict))
  (repo/write! conn path bytes)
  (repo/stage! conn [path])
  (repo/prepare-commit conn {:author actor :message (str "Save " path)}))

(defn save!
  "Serialize preparation per Memory. Publish its receipt and Geschichte ref
   in one transaction. Replays refer to the original revision, even after
   further commits. Including the admitted attachment binds a retry to it."
  [conn actor {:keys [command basis path text room memory generation]}]
  (path! path)
  (check (and (string? actor) (not (str/blank? actor)) (uuid-text? command)
              (or (= "empty" basis) (uuid-text? basis)) (utf8? text)) :invalid)
  (let [id (parse-uuid command)
        bytes (.getBytes ^String text StandardCharsets/UTF_8)
        _ (check (<= (alength bytes) 32768) :limit)
        digest (hasch/uuid [actor room memory generation basis path text])]
    (locking conn
      (let [revision
            (if-let [prior (d/entity @conn [:file-save/id id])]
              (do (check (= digest (:file-save/digest prior)) :conflict)
                  (:file-save/revision prior))
              (do (check (= basis (head conn)) :stale)
                  (forms/admit! path text basis (partial source (atom @conn)))
                  (let [plan (prepare! conn actor path bytes)
                        target (or (get-in plan [:commit :geschichte.commit/id]) (:head plan))
                        row {:file-save/id id :file-save/actor actor
                             :file-save/digest digest :file-save/revision target}]
                    (check (= basis (or (some-> (:head plan) str) "empty")) :stale)
                    (d/transact conn [[:db.fn/call publish plan row]])
                    target)))]
        {:receipt {:command command :path path :revision (str revision)}}))))
