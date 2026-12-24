(ns is.simm.desktop.archive
  "Proposals from before they were branches. A room's journal then held copies of
   the changed files. `migrate!` commits each of them to a branch, once, with its
   versions and its decision. The journal stays as it is."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [hasch.core :as hasch]
            [is.simm.desktop.branches :as branches]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.office :as office]
            [replikativ.logging :as log]))

(defn- root [{:keys [proposal id]}] (or proposal id))

(defn thread-id
  "The thread in which people discussed an old proposal of its own."
  [old]
  (hasch/uuid [:is.simm.desktop.proposal/thread (root old)]))

(defn- submission [old]
  {:proposal (root old) :memory (get-in old [:access :id]) :legacy old})

(defn upgrade
  "What a Run submitted, also if it was recorded in the old form."
  [{:keys [submitted workspace-proposals workspace-proposal]}]
  {:submitted (or submitted (mapv submission (or workspace-proposals (some-> workspace-proposal vector))))})

(defn index
  "Keep a submission of the old form until `migrate!`."
  [state {:keys [legacy] :as made}]
  (let [legacy (or legacy (when (:cut made) made))]
    (cond-> state legacy (update :legacy (fnil conj []) legacy))))

(defn proposal-of [{:keys [cut proposal] :as made}] (if cut (root made) proposal))

(defn- decision [conn id cut]
  (when-let [{:file-save/keys [actor revision]} (d/entity @conn [:file-save/id (parse-uuid id)])]
    (case (files/review-decision conn actor id cut)
      :approved {:status :accepted :by actor :revision (str revision)}
      :rejected {:status :rejected :by actor}
      nil)))

(defn- contents [lookup {:keys [path]} value]
  (cond (nil? value) nil
        (map? value) (office/load! (files/archive-store lookup) value)
        :else (files/write-bytes path value)))

(defn- commit!
  "One old version as a commit, on top of the commit `from` if it revises or
   builds on another one. Returns its OID, nil if it changes nothing."
  [{:keys [propose! lookup describe]} from by-id {:keys [id notes cut access previous parent-review started] :as old}]
  (let [memory (:id access) conn (lookup memory)
        {:keys [title actor agent] :as described} (describe old)
        ;; A path that only the version before has changed is again as it was.
        undone (for [{:keys [path before]} (:notes (by-id previous)) :when (not-any? #(= path (:path %)) notes)]
                 [path (contents lookup {:path path} before)])]
    (:tip (propose!
           actor memory
           (merge (select-keys described [:title :agent :run :room :thread])
                  {:id (when-not previous (parse-uuid (root old))) :proposal (when previous (root old)) :source (parse-uuid id)
                   :parent (some-> (by-id parent-review) root parse-uuid)
                   :from (if from {:oid from} {:revision (:basis cut)})
                   :files (into {} (concat undone (map (fn [note] [(:path note) (contents lookup note (:after note))]) notes)))
                   :message title :at (some-> started long java.util.Date.)
                   :branch (str (or agent "edits") "/" (or (not-empty (files/slug title)) (subs id 0 8)))
                   :author (if agent (str agent " <" agent "@agents.simmis.invalid>") (files/author conn actor))})))))

(defn migrate!
  "Commit the old proposals in `old`, in the order of their submission, unless an
   earlier start did. `context` has the `:service` of the branches, `:lookup` for
   the stores, `:propose!` as in `git-server`, and `:describe`, which says who made
   one. One that fails stays in
   the journal for the next start and keeps nobody from using the room."
  [{:keys [service lookup] :as context} old]
  (let [by-id (into {} (map (juxt :id identity)) old)
        oid-of (fn [{:keys [id access]}] (branches/version-oid service (:id access) id))]
    (doseq [{:keys [id access cut previous parent-review] :as proposal} old
            :let [memory (:id access)]]
      (try
        (when-not (oid-of proposal)
          (commit! context (some-> (by-id (or previous parent-review)) oid-of) by-id proposal))
        (when (= :open (:status (branches/row service memory (root proposal))))
          (some->> (decision (lookup memory) id cut) (branches/decided! service memory (root proposal))))
        (catch Exception e
          (log/warn ::not-migrated "An old proposal could not become a branch"
                    {:proposal (root proposal) :error (ex-message e)}))))))
