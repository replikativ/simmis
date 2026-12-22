(ns is.simm.desktop.bootstrap
  "Install reviewed source once in the native Memory. A template is data.
   The host never runs Git or evaluates project code when opening a room."
  (:require [clojure.edn :as edn]
            [datahike.api :as d]
            [geschichte.query :as query]
            [is.simm.desktop.files :as files]
            [is.simm.documents.starter-bundle :as starter]))

(defn- tree [bundle repository]
  (let [{:keys [files provenance]} (starter/adapt bundle repository)]
    (assoc files "code/starter-provenance.edn" (str (pr-str provenance) "\n"))))

(def ^:private packaged
  ;; Check the adapted tree before recording a creation intent. Repository
  ;; IDs and installed hashes have fixed width, so sizes are deterministic.
  (delay
    (let [bundle (starter/read-configured!)]
      (doseq [[path text] (tree bundle (random-uuid))]
        (files/write-bytes path text))
      bundle)))

(defn prepare! []
  (select-keys @packaged [:upstream :commit :digest]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info "Room source unavailable" {:reason reason}))))

(defn- install! [conn id repository expected]
  (let [bundle @packaged
        _ (check (or (nil? expected) (= expected (prepare!))) :stale)
        contents (tree bundle repository)
        command (str (random-uuid))
        receipt {:room id :repository (str repository) :command command
                 :upstream (:upstream bundle) :commit (:commit bundle)
                 :manifest (:digest bundle)}]
    (when-not (d/entity @conn [:db/ident :simmis.source/installation])
      (d/transact conn [{:db/ident :simmis.source/installation
                         :db/valueType :db.type/string :db/cardinality :db.cardinality/one}]))
    ;; The first commit, knowledge graph, installation and file receipt become
    ;; visible together. An interrupted stage is cleaned by normal publication.
    (files/publish-files! conn "Simmis" {:command command :basis "empty" :path "code/starter-provenance.edn"}
      (fn [_]
        [contents
         (fn [_] [{:db/id [:geschichte.repo/id repository]
                   :simmis.source/installation (pr-str receipt)}])]))))

(defn ensure!
  "Called under the host lease before exposing a room. Existing populated
   Memories without an installation are user projects. Never overlay them."
  [conn id expected]
  (locking conn
    (let [row (query/repository @conn)
          repository (:geschichte.repo/id row)]
      (check (and repository (string? id)) :invalid)
      (when (and (nil? (:simmis.source/installation row)) (= "empty" (files/head conn)))
        (install! conn id repository expected))
      (let [receipt (some-> (query/repository @conn) :simmis.source/installation edn/read-string)]
        (when expected
          (check (= [(:upstream expected) (:commit expected) (:digest expected)]
                    [(:upstream receipt) (:commit receipt) (:manifest receipt)]) :stale))
        (when receipt
          (let [saved (d/entity @conn [:file-save/id (parse-uuid (:command receipt))])
                revision (some-> saved :file-save/revision str)]
            (check (and revision (= "Simmis" (:file-save/actor saved))
                        (= id (:room receipt)) (= (str repository) (:repository receipt))) :unavailable)
            (assoc (dissoc receipt :command) :revision revision
                   :files (mapv :path (:files (files/tree conn revision))))))))))

(defn source [conn installation revision path]
  (check (and installation (= revision (:revision installation))) :stale)
  (check (some #{path} (:files installation)) :invalid)
  (let [text (files/source (atom @conn) path revision)]
    (check text :unavailable)
    {:revision revision :path path :text text :sha256 (starter/sha256 (starter/utf8-bytes text))}))
