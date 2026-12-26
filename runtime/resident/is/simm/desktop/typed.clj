(ns is.simm.desktop.typed
  "Records and typed pages in a merge. Each is checked against the files as they
   are after it, so that new records may refer to each other. What the queries
   over them need is derived again, never taken from the other side."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.properties :as properties]
            [is.simm.schema.managed :as managed]
            [is.simm.schema.page :as page]))

(defn- check
  ([ok reason] (check ok reason nil))
  ([ok reason data] (when-not ok (throw (ex-info (name reason) (assoc data :reason reason))))))

(defn definition?
  "Whether the file decides what records can hold. Changing it takes a migration."
  [path]
  (boolean (re-find #"^(Collections|Schema|Types)/" path)))

(def ^:private records? "Whether only a record can have this path." (partial re-find #"^(Entities|Records)/"))

(defn typed? [path text]
  (boolean (and text (or (records? path) (and (kg/markdown? path) (forms/page? text))))))

(defn- fits
  "Call `f`. Whatever it finds wrong is about the record at `path`."
  [path f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (let [{:keys [reason]} (ex-data e)]
           (throw (if reason (ex-info "Unfit record" {:reason :record :path path :detail reason} e) e))))))

(def ^:private earlier? "Whether it is a record from before the schema." (partial re-find #"^Records/"))

(defn check-kind!
  "Refuse what no merge may do to one file. `there?` says whether it exists
   afterwards. Texts are nil where there is none."
  [path before after there?]
  ;; The schema can grow, which `managed/changes` checks. An earlier type can
  ;; go once nothing uses it, see `changes`.
  (check (or (not (definition? path)) (and (= managed/path path) after)
             (and (forms/schema-path? path) before (not there?))) :managed)
  (check (or after (not there?) (not (records? path))) :record {:detail :invalid})
  (when (and (typed? path before) (not (and (earlier? path) (not there?))))
    ;; Queries and references rely on it, so it is retired in Simmis.
    (check (and after (or (typed? path after) (page/declared after))) :managed)))

(defn- check-converted!
  "An earlier type goes with everything that has it, and an earlier record only
   if it has become one of the schema."
  [db docs entries]
  (doseq [[path {:keys [before after]}] docs :when (and before (nil? after))]
    (when (forms/schema-path? path)
      (let [by (sort (properties/members db entries path))]
        (check (empty? by) :referenced {:path path :by (vec by)})))
    (when (earlier? path)
      (check (contains? entries (str/replace-first path "Records/" "Entities/")) :managed {:path path}))))

(defn changes
  "The facts of the records and typed pages in `docs`, `{path {:before :after
   :content}}`, which a merge into the Memory `db` changes. `source` reads the
   text of any path after the merge, and `entries` are its files."
  [db docs entries source]
  (let [memory (atom db)
        head (files/head memory)
        read-at (fn [path revision]
                  (if (= ::merged revision)
                    (source path)
                    ;; A type is pinned to a revision that the Memory has. One
                    ;; from a pushed commit proves nothing.
                    (files/source memory path revision)))
        pages (into {} (for [[path {:keys [before after content]}] docs
                             :when (and after (typed? path after) (not (managed/record-id path)))]
                         [path (fits path
                                 (fn []
                                   (let [form (forms/admit! path after ::merged read-at)
                                         prior (when (typed? path before) (forms/project path before head read-at))]
                                     (check form :invalid)
                                     (check (or (nil? prior) (= (:schema prior) (:schema form))) :conflict)
                                     {:form form :content content})))]))
        definition (delay (if-let [{:keys [after]} (docs managed/path)]
                            (managed/submitted-definition after)
                            (managed/read-definition memory head)))]
    (check-converted! db docs entries)
    (doseq [[path {:keys [after]}] docs
            :let [id (managed/record-id path)] :when (and id after)]
      (fits path (fn []
                   (check @definition :no-schema)
                   (managed/submitted-record @definition id after))))
    (doseq [[path {:keys [after]}] docs :when (nil? after)
            :let [by (map :path (properties/incoming db entries path))]]
      (check (empty? by) :referenced {:path path :by (vec by)}))
    (into (try (managed/changes db (update-vals docs :after) #(contains? entries %))
               (catch clojure.lang.ExceptionInfo e
                 (let [{:keys [reason path]} (ex-data e)]
                   (throw (if (and path (not= :referenced reason))
                            (ex-info "Unfit record" {:reason :record :path path :detail reason} e)
                            e)))))
          (mapcat (fn [[_ {:keys [form content]}]] (properties/facts content form)))
          pages)))
