(ns is.simm.schema.writer
  "What a host may do with the vocabulary and records of one Memory. The host
   supplies the connection, actor and policy fence. Room code sees only the
   scoped operations. What a commit does to the rows follows from its files,
   see `managed/changes`."
  (:require [is.simm.desktop.files :as files]
            [is.simm.desktop.forms :as forms]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.managed :as managed]
            [lesart.markdown.syntax :as md]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn save-page!
  "Give the page at `path` this record. Without `:body` it keeps its text."
  [conn actor {:keys [command basis path] :as cmd} record]
  (let [snapshot (atom @conn)
        definition (managed/read-definition snapshot basis)
        prior (files/source snapshot path basis)
        page (when (and prior (not (managed/record-id path))) (md/frontmatter prior))
        record (cond-> record
                 (not (contains? record :body)) (assoc :body (subs (or prior "") (or (:to page) 0))))]
    (check definition :no-schema)
    (check (not (forms/page? prior)) :conflict)
    (files/commit-source!
     conn actor (assoc cmd :text (managed/page-text definition path prior
                                                    (managed/page-id path prior command) record)))))

(defn operations
  "Bind one Memory. with-access runs the thunk under the host's current
   access fence, including on receipt retries. Never give SCI the connection."
  ([conn actor with-access] (operations conn actor with-access {}))
  ([conn actor with-access route]
   (let [route (select-keys route [:room :memory :generation])]
    {:save-record!
   (fn [command basis id record]
     (with-access :edit #(save-page! conn actor (merge route {:command command :basis basis :path (managed/record-path id)})
                                     record)))
   :record
   (fn [revision id]
     (with-access :read
       (fn []
         (let [snapshot (atom @conn)
               basis (or revision (files/head snapshot))
               definition (managed/read-definition snapshot basis)
               row (when definition (managed/read-record snapshot basis id definition))]
           (check row :missing)
           (let [plan (managed/compile-definition definition)
                 asserted (get-in (managed/decoded definition plan {id row}) [id :roles])]
             {:basis basis :record row :types (:types (crm/describe plan asserted))})))))
   :discover
   (fn [revision]
     (with-access :read
       (fn []
         (let [snapshot (atom @conn)
               basis (or revision (files/head snapshot))
               definition (managed/read-definition snapshot basis)]
           (cond-> {:basis basis :definition definition}
             definition (assoc :memberships (:memberships (managed/compile-definition definition))))))))
   :preview
   (fn [schema renames]
     (with-access :read
       (fn []
         (let [snapshot (atom @conn)
               basis (files/head snapshot)
               previous (:ids (managed/read-definition snapshot basis))
               _ (managed/validate! schema)
               names (managed/names-of schema)
               _ (check (and (map? renames) (every? names (keys renames))
                             (every? #(contains? previous %) (vals renames))) :invalid-rename)
               ids (into {} (for [k names]
                              [k (or (get previous (get renames k k)) (random-uuid))]))
               definition {:schema schema :ids ids}]
           {:basis basis :definition definition
            :columns (mapv :db/ident (:columns (managed/prepare snapshot basis definition)))}))))
   :install!
   (fn [command {:keys [basis definition]}]
     (with-access :install
       (fn []
         (check (= #{:schema :ids} (set (keys definition))) :invalid)
         (files/commit-source!
          conn actor (merge route {:command command :path managed/path :basis basis
                                   :text (managed/source-text definition)})))))})))
