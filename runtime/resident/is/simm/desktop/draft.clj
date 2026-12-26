(ns is.simm.desktop.draft
  "What a person's edit or a delegated evaluation would change in a Memory.
   Nothing here writes to it: an edit becomes a proposal, and the change of an
   evaluation is archived with it until somebody adopts it."
  (:require [clojure.string :as str]
            [dvergr.discourse :as discourse]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.wiki :as wiki]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.memory-mount :as mount]
            [is.simm.desktop.participant :as participant]
            [is.simm.memory :as memory]
            [is.simm.schema.managed :as managed]
            [is.simm.view.page :as page]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- ordinary! [path text]
  (check (and (kg/markdown? path)
              (not (re-find #"^(Entities|Collections|Schema|Types|Records)/" path))
              (not (re-find #"^```simmis(?:\r?\n|$)" text))) :invalid))

(defn grants [{:keys [current room target]} agent]
  (let [{:keys [catalog scope]} (current agent)]
    (into {} (for [action [:read :propose]]
               [action (memory/admit catalog scope room target action)]))))

(defn evaluate!
  [control {:keys [lookup fence] :as config}
   {:keys [endpoint code input grants command]} opts]
  (mount/with-draft
   control lookup config
   (fn [mounted child]
     (let [world (:ctx child)
           ops (mount/operations mounted world grants)
           {:keys [path revision digest]} input
           original (sp/with-world world ((:read ops) path))
           _ (check (and (= revision (:revision original))
                         (= digest (str (hasch/uuid (:text original))))) :stale)
           _ (ordinary! path (:text original))
           buffer (atom (:text original))
           result (participant/evaluate! child endpoint code
                                         (assoc opts :draft buffer
                                                :input! #(assoc input :text (:text original))))]
       (if (and (:success result) (not= @buffer (:text original)))
         (locking fence
           (ordinary! path @buffer)
           (sp/with-world world
             ((:save! ops) {:path path :command command :basis revision :text @buffer}))
           (let [cut (get (ygg/diff (discourse/fork-handle child)) (:sid mounted))]
             (check (= {path :edit} (:changes cut)) :invalid)
             (assoc result :draft {:cut cut :original (:text original) :text @buffer :fork (str (:id child))})))
         result)))))

(defn projection
  "Only private execution history carries review bytes. Derive adoption
   from the Memory receipt, including after a lost response."
  [lookup actor {:keys [draft command input] :as row}]
  (cond-> (dissoc row :grants)
    draft (assoc :adopted (files/adopted? (lookup (:memory input)) actor command (:cut draft)))))

(defn- publish-notes! [conn actor command cut sources]
  (check (= (:parent cut) (gy/workspace-id (gy/create conn))) :stale)
  (files/publish-adoption!
   conn actor command cut
   (fn [snapshot]
     (doseq [[path text] sources]
       (ordinary! path text)
       (check (nil? (forms/admit! path text (:basis cut) (partial files/source snapshot))) :invalid))
     [sources (constantly [])])))

(defn adopt!
  "Only a host-loaded, completed execution may supply this immutable cut.
   Publish through the same graph-checked transaction as a live overlay."
  [conn actor {:keys [command input draft]}]
  (let [{:keys [cut text]} draft
        {:keys [path revision]} input]
    (check (and (= revision (:basis cut)) (= {path :edit} (:changes cut))) :stale)
    (publish-notes! conn actor command cut {path text})))

(defn- note [snapshot revision path]
  (when-not (= "empty" revision)
    (when-let [^bytes raw (repo/read-at snapshot (parse-uuid revision) path)]
      (check (<= (alength raw) (long files/max-text-bytes)) :limit)
      (let [text (files/decode raw)]
        (check (and text (not (files/binary? path))) :invalid)
        (check (if (kg/markdown? path)
                 (or (managed/record-id path) (not (re-find #"^(Entities|Collections|Schema|Types)/" path)))
                 (not (re-find #"^(Entities|Collections|Schema|Types|Records)/" path))) :invalid)
        text))))

(defn- heading [text]
  (some-> (re-find #"(?m)^#{1,6}\s+(\S.*)$" (or text "")) second str/trim))

(defn- edit
  "One edited file as `branches/propose!` takes it. The command names the
   proposal, so that repeating it makes no second one."
  [conn actor {:keys [command basis path]} text title]
  {:id (parse-uuid command) :from {:revision basis} :files {path (files/write-bytes path text)}
   :title title :message title :branch (str "edits/" (files/slug title)) :author (files/author conn actor)})

(defn suggestion
  "A person's edit of a note, of a file of a page, or of a record as `wiki/prepare`
   reads it."
  [conn actor {:keys [basis path text] :as request}]
  (check (= basis (files/head conn)) :stale)
  (if (:kind request)
    (edit conn actor request (:text (wiki/prepare conn request)) (str (str/capitalize (:kind request)) " a record"))
    (let [page? (page/kind path)
          original (do (when-not page? (ordinary! path text)) (note conn basis path))]
      (check (and original (not= text original)) :invalid)
      (when-not page? (ordinary! path original))
      (edit conn actor request text (str "Edit " path)))))

(defn new-note
  "A page for something that somebody said."
  [conn actor command message text]
  (let [path (str "Notes/" message ".md") basis (files/head conn)]
    (ordinary! path text)
    (check (nil? (note conn basis path)) :conflict)
    (edit conn actor {:command command :basis basis :path path} text (or (heading text) "New note"))))

(defn program-edit
  "Host only. Use a freshly authorized Memory grant. One change to an existing
   program, for review."
  [conn actor access {:keys [memory basis path text] :as request}]
  (check (and (= memory (:id access)) (every? #(contains? (:rights access) %) [:read :propose])) :denied)
  (check (= basis (files/head conn)) :stale)
  (check (and (string? path) (.endsWith ^String path ".clj")) :invalid)
  (let [original (note conn basis path)]
    (check (and original (not= original text)) :invalid)
    (edit conn actor request text (str "Change " path))))
