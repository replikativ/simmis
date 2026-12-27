(ns is.simm.schema.writer
  "Save the vocabulary and the records of one Memory. The caller has checked
   the actor's access. What a commit does to the rows follows from its files,
   see `managed/changes`."
  (:require [is.simm.desktop.files :as files]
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
    (files/commit-source!
     conn actor (assoc cmd :text (managed/page-text definition path prior
                                                    (managed/page-id path prior command) record)))))

(defn install!
  "Make this the vocabulary of the Memory. `managed/prepare` refuses a
   definition that would change what saved records mean."
  [conn actor cmd definition]
  (check (= #{:schema :ids} (set (keys definition))) :invalid)
  (files/commit-source! conn actor (assoc cmd :path managed/path :text (managed/source-text definition))))
