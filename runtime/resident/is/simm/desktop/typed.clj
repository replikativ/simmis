(ns is.simm.desktop.typed
  "Records and typed pages in a merge. Each is checked against the files as they
   are after it, so that new records may refer to each other. What the queries
   over them need is derived again, never taken from the other side."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]
            [is.simm.schema.managed :as managed]))

(defn- check [ok reason detail]
  (when-not ok (throw (ex-info (name reason) {:reason reason :detail detail}))))

(defn whole?
  "Whether a file means something only as a whole. Lines of two records
   do not make a third one."
  [path]
  (managed/reserved? path))

(defn check-kind!
  "Refuse what no merge may do to one file. Texts are nil where there is none,
   and `there?` says whether the file exists afterwards."
  [path before after there?]
  (if (str/starts-with? path "Entities/")
    (do (check (or after (not there?)) :record :invalid)
        ;; Queries and references rely on a record, so it is retired in Simmis.
        (check (or after (not before)) :managed nil))
    ;; The schema can grow, which `managed/changes` checks. `changes` reads a saved table.
    (check (or (not (managed/reserved? path)) (and (or (= managed/path path) (managed/view-path? path)) after)) :managed nil)))

(defn changes
  "The facts of the records and typed pages in `docs`, `{path {:after
   :content}}`, which a merge into the Memory `db` changes. `entries` are the
   files after the merge."
  [db docs entries]
  (let [memory (atom db)
        definition (delay (if-let [{:keys [after]} (docs managed/path)]
                            (managed/submitted-definition after)
                            (managed/read-definition memory (files/head memory))))]
    ;; Whatever is wrong is about one file, and people are told which.
    (letfn [(fits [path f]
              (try (f)
                   (catch clojure.lang.ExceptionInfo e
                     (let [{:keys [reason] :as data} (ex-data e) path (or path (:path data))]
                       (throw (if (and reason path (not= :referenced reason))
                                (ex-info "Unfit record" {:reason :record :path path :detail reason} e)
                                e))))))]
      (doseq [[path {:keys [after]}] docs
              :let [id (managed/record-id path)] :when (and id after)]
        (fits path (fn []
                     (check @definition :no-schema nil)
                     (managed/submitted-record @definition id after))))
      (doseq [[path {:keys [after]}] docs :when (managed/view-path? path)]
        (fits path (fn []
                     (check @definition :no-schema nil)
                     (managed/submitted-view @definition after))))
      (fits nil #(managed/changes db (update-vals docs :after) (partial contains? entries))))))
