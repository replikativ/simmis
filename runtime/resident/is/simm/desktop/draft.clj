(ns is.simm.desktop.draft
  "File proposals from an operator-delegated note or an assignment workspace.
   Archive the reviewed bytes with the execution. No live child is needed
   for review, retry or restart."
  (:require [is.simm.desktop.office :as office]
            [datahike.api :as d]
            [dvergr.discourse :as discourse]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.proposal :as proposal]
            [is.simm.desktop.wiki :as wiki]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.properties :as properties]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.memory-mount :as mount]
            [is.simm.desktop.participant :as participant]
            [is.simm.memory :as memory]
            [is.simm.schema.managed :as managed]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as p]))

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
      (check (<= (alength raw) 32768) :limit)
      (let [text (String. raw "UTF-8")]
        (check (java.util.Arrays/equals raw (.getBytes text "UTF-8")) :invalid)
        (check (and (or (kg/markdown? path)
                        (and (.endsWith ^String path ".clj") (not (.startsWith ^String path "Records/"))))
                    (or (managed/record-id path) (not (re-find #"^(Entities|Collections|Schema|Types)/" path)))) :invalid)
        text))))

(defn- version [snapshot revision path]
  (if (office/office? path)
    (files/review-value snapshot path revision)
    (note snapshot revision path)))

(defn comparison
  "Only paths from the authorized cut. Identical text need not cross the
   wire again. A missing or oversized note cannot prevent archived review."
  [snapshot notes]
  (let [revision (files/head snapshot)]
    {:revision revision
     :files (into {} (for [{:keys [path before after]} notes]
                       [path (try
                               (let [text (version snapshot revision path)]
                                 (cond
                                   (nil? text) {:state :absent}
                                   (= text after) {:state :submitted}
                                   (= text before) {:state :base}
                                   :else (cond-> {:state :changed} (string? text) (assoc :text text))))
                               (catch clojure.lang.ExceptionInfo _ {:state :unavailable}))]))}))

(defn- record-facts [snapshot basis notes]
  (let [definition (delay (managed/read-definition snapshot basis))
        records (into {} (for [{:keys [path after]} notes
                               :let [id (managed/record-id path)] :when id]
                           [id (managed/submitted-record @definition id after)]))]
    (when (seq records) (managed/record-changes snapshot basis records))))

(defn archive
  "Archive a complete change per Memory. Revalidate typed pages against
   the destination schema at adoption."
  [run workspace authority [{:keys [memory parent before after basis revision unadopted behind? wiki? lookup]} & more]]
  (when memory
    (check (and (not more) (<= (count unadopted) 8)) :limit)
    (let [access (some #(when (= memory (:id %)) %) (:memories authority))
          _ (check (contains? (:rights access) :propose) :denied)
          capture (fn [snapshot rev path]
                    (if (office/office? path)
                      (do (check (not wiki?) :invalid)
                          (files/office-path! path)
                          (when-not (= "empty" rev)
                            (office/retain! (files/archive-store lookup) path (repo/read-at snapshot (parse-uuid rev) path))))
                      (note snapshot rev path)))
          notes (mapv (fn [path]
                        (let [prior (capture before basis path)
                              text (capture after revision path)]
                          (check (or prior text) :invalid)
                          {:path path :before prior :after text})) unadopted)
          text-notes (remove (comp office/office? :path) notes)
          _ (check (<= (reduce + (map #(+ (count (:before %)) (count (:after %))) text-notes)) 65536) :limit)
          ;; Tools commit ordinary files. Compute the graph the reviewed
          ;; bytes would produce, without changing either repository.
          _ (record-facts before basis notes)
          stage (files/revision-db after revision)
          docs (into {} (for [{:keys [path after]} text-notes]
                          [path [after (:content (files/revision-entry stage path))]]))
          projection (d/db-with @before (kg/changes @before docs))
          cut {:graph (kg/projection-id projection unadopted)
               :parent (gy/workspace-id (gy/create parent)) :workspace workspace
               :basis basis :revision revision :run run :digest (hasch/uuid notes)
               :changes (into {} (map (fn [{:keys [path before after]}] [path (cond (nil? after) :remove before :edit :else :add)]) notes))}]
      (cond-> {:id (str (hasch/uuid [::review cut access])) :access access :notes notes :cut cut}
        wiki? (assoc :wiki-impact (mapv (partial kg/link-impact @before projection (set unadopted)) unadopted))))))

(defn index-submission
  "Rebuild the room-local Memory index from the same journal as the cuts.
   No authorization is cached here."
  [state submission]
  (proposal/index state submission))

(defn- stage-files! [parent actor access {:keys [command memory basis]} paths write!]
  (check (= basis (files/head parent)) :stale)
  (let [overlay (p/overlay (gy/create parent {:system-name "memory"}) {})]
    (try
      (let [child (gy/connection overlay)]
        (write! child)
        (assoc (archive command (gy/workspace-id overlay) {:memories [access]}
                        [{:memory memory :parent parent :before parent :after child
                          :basis basis :revision (files/head child) :unadopted paths}])
               :author actor :started (System/currentTimeMillis)))
      (finally (p/discard! overlay)))))

(defn- stage! [parent actor access {:keys [command basis path] :as request} prepared]
  (stage-files! parent actor access request [path]
    (fn [child]
      (if prepared
        ((:save-record! (managed/operations child actor (fn [_ f] (f)) request))
         command basis (managed/record-id path) (:record prepared))
        (files/save! child actor request)))))

(defn stage-recording!
  "Host-only replay of a reviewed input set. Never overwrite a divergent base."
  [parent actor access request changes]
  (let [paths (mapv :path changes)]
    (check (and (seq paths) (apply distinct? paths) (= (:id access) (:memory request))) :invalid)
    (doseq [{:keys [path before after]} changes]
      (files/write-bytes path after)
      (check (= before (note parent (:basis request) path)) :stale))
    (stage-files! parent actor access request paths
      #(files/publish-files! % actor (assoc request :path (first paths))
         (fn [_] [(into {} (map (juxt :path :after)) changes) (constantly [])])))))

(defn- submit!
  "Give a human edit the same immutable comparison and adoption path as
   an agent workspace. Only the submitted note survives the temporary fork."
  [parent actor grant {:keys [command basis path memory text] :as request} new-note?]
  (check (= basis (files/head parent)) :stale)
  (let [prepared (when (:kind request) (wiki/prepare parent request))
        _ (when-not prepared
            (ordinary! path text)
            (files/write-bytes path text)
            (let [original (note parent basis path)]
              (if new-note?
                (check (nil? original) :conflict)
                (do (check (and original (not= text original)) :invalid)
                    (ordinary! path original)))))
        access {:id memory :generation (:generation grant) :rights #{:read :propose}
                :grant (select-keys grant [:epoch :revision])}]
    (stage! parent actor access request prepared)))

(defn suggest-program!
  "Host only. Use a freshly authorized Memory grant. Archive one existing
   program edit for review without giving the child any publication rights."
  [parent actor access {:keys [command memory basis path text]}]
  (check (and (= memory (:id access)) (every? #(contains? (:rights access) %) [:read :propose])) :denied)
  (check (= basis (files/head parent)) :stale)
  (check (and (string? path) (.endsWith ^String path ".clj")) :invalid)
  (files/write-bytes path text)
  (let [original (note parent basis path)]
    (check (and original (not= original text)) :invalid))
  (stage! parent actor access {:command command :memory memory :basis basis :path path :text text} nil))

(defn suggest! [parent actor grant request]
  (submit! parent actor grant request false))

(defn propose-note! [parent actor grant command memory message text]
  (submit! parent actor grant {:command command :memory memory :basis (files/head parent)
                               :path (str "Notes/" message ".md") :text text} true))

(defn publish-workspace! [conn actor {:keys [id cut notes lookup]} onto]
  (check (= (:digest cut) (hasch/uuid notes)) :stale)
  (check (= (:parent cut) (gy/workspace-id (gy/create conn))) :stale)
  (files/publish-adoption!
   conn actor id cut
   (fn [snapshot]
     (let [basis (files/head snapshot)
           sources (into {} (for [{:keys [path before after]} notes]
                              (do
                                (check (= before (version snapshot basis path)) :stale)
                                [path (if (office/office? path)
                                        (office/load! (files/archive-store lookup) after)
                                        after)])))
           source (partial files/source snapshot)
           forms (for [{:keys [path before after]} notes
                       :when (not (office/office? path))]
                   (if after
                     (let [form (when (kg/markdown? path) (forms/admit! path after basis source))]
                       ;; Never validate a reference against a path this
                       ;; same publication is about to remove.
                       (doseq [{:keys [id type] :as field} (:fields form)
                               :when (= "ref" type)
                               ref (forms/items field (get (:values form) id))]
                         (check (some? (get sources ref true)) :invalid))
                       [path form])
                     (do
                       (ordinary! path before)
                       (check (empty? (properties/incoming @snapshot (repo/tree-at snapshot (parse-uuid basis)) path)) :conflict)
                       [path nil])))
           validated (vec forms)
           records (record-facts snapshot basis notes)]
       [sources (fn [docs]
                  (into (vec records) (mapcat (fn [[path form]] (properties/facts (second (docs path)) form))) validated))]))
   onto))
