(ns is.simm.desktop.bootstrap
  "Host-owned, offline source repositories. The desktop profile lock and
   directory owner serialize creation. Import never evaluates workspace code."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [datahike.api :as d]
            [dvergr.substrate.datahike :as substrate]
            [dvergr.substrate.geschichte :as workspace]
            [geschichte.query :as query]
            [geschichte.repo :as repo]
            [is.simm.documents.starter-bundle :as starter]))

(def ^:private packaged (delay (starter/read-packaged!)))

(defn prepare!
  "Verify the host's pinned artifact before recording new room intent."
  []
  (:digest @packaged))

(defn- check [ok reason]
  (when-not ok (throw (ex-info "Room source unavailable" {:reason reason}))))

(defn- scope [root id]
  (check (and (string? id) (or (#{"team" "studio"} id)
                               (= id (some-> (parse-uuid id) str)))) :invalid)
  (io/file root "room-source" id))

(defn- initialize! [conn id]
  (let [repository (repo/init! conn {:name "Room source"})
        {:keys [files provenance]} (starter/adapt @packaged repository)]
    (d/transact conn [{:db/ident :simmis.source/installation
                       :db/valueType :db.type/string :db/cardinality :db.cardinality/one}])
    (doseq [[path text] files]
      (repo/write! conn path (starter/utf8-bytes text)))
    (repo/write! conn "code/starter-provenance.edn" (starter/utf8-bytes (str (pr-str provenance) "\n")))
    (repo/stage-all! conn)
    ;; Keep the seed receipt outside the editable tree. Publish it and the
    ;; first ref together, even if the file containing provenance is later deleted.
    (let [plan (repo/prepare-commit conn {:message "Initialize room source" :author "Simmis"})
          receipt {:room id :repository (str repository)
                   :initial (str (get-in plan [:commit :geschichte.commit/id]))
                   :upstream (:upstream provenance) :commit (:commit provenance)
                   :manifest (:manifest-digest provenance)}]
      (d/transact conn [[:db.fn/call repo/prepared-commit-tx plan]
                        {:db/id [:geschichte.repo/id repository]
                         :simmis.source/installation (pr-str receipt)}]))))

(defn- installation [conn id]
  (let [row (query/repository @conn)
        repository (:geschichte.repo/id row)
        receipt (some-> (:simmis.source/installation row) edn/read-string)]
    (check (and repository (= id (:room receipt)) (= (str repository) (:repository receipt))
                (repo/commit-by-id conn (parse-uuid (:initial receipt)))) :unavailable)
    receipt))

(defn- with-head [config id f]
  (let [conn (substrate/connect config)]
    (try
      (let [receipt (installation conn id)
            head (repo/head-commit conn)]
        (check (:geschichte.commit/id head) :unavailable)
        (f conn (assoc receipt :revision (str (:geschichte.commit/id head))) head))
      (finally (d/release conn)))))

(defn ensure!
  "Initialize once under the host's exclusive profile lease. Reopen only
   attested stores, preserving the index, unstaged files and committed edits."
  [root id]
  (let [path (scope root id)
        hooks {:initialize! (fn [conn _] (initialize! conn id))
               :abort-create! (fn [_ _] nil)
               :prepare-open! (fn [conn _] (installation conn id))}
        config (workspace/ensure-repository!
                path {:repository-profile ::offline :repository-profiles {::offline hooks}})]
    (with-head config id
      (fn [conn receipt head]
        (assoc receipt :files (vec (keys (repo/tree-at conn head))))))))

(defn source
  "Read committed UTF-8 data only. The caller authorizes room access.
   A read never creates a missing repository or switches to a newer revision."
  [root id revision path]
  (let [dir (scope root id)]
    (check (.isDirectory (io/file dir "datahike")) :unavailable)
    (with-head (workspace/repository-config dir) id
      (fn [conn receipt head]
        (check (= revision (:revision receipt)) :stale)
        (let [entry (get (repo/tree-at conn head) path)]
          (check (and entry (<= (:size entry) starter/max-file-bytes)) :invalid)
          (let [bytes (repo/read-at conn head path)]
            {:revision revision :path path :text (starter/decode-utf8 bytes)
             :sha256 (starter/sha256 bytes)}))))))
