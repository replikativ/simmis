(ns is.simm.desktop.branches
  "A Memory as a Git repository, and its branches as proposals.

   What people push stays beside the Memory, on a Datahike branch of the same
   store. Nothing that reads the Memory sees it before it is accepted. There,
   `main` follows the Memory, and every other branch is a proposal: each push
   adds a version and deleting the branch withdraws it. Accepting one merges its
   commits into the Memory as they are.

   The host authorizes. `accept!` and `close!` enter its fence while they hold a
   repository. So nobody may wait for a repository inside the fence: there, only
   `listing` is allowed."
  (:require [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.git.checkout :as checkout]
            [geschichte.git.project :as project]
            [geschichte.git.reachable :as reachable]
            [geschichte.git.store :as store]
            [geschichte.merge :as merge]
            [geschichte.repo :as repo]
            [geschichte.workspace :as ws]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-exchange :as exchange]))

(defn- check
  ([ok reason] (check ok reason nil))
  ([ok reason data] (when-not ok (throw (ex-info (name reason) (assoc data :reason reason))))))

(def max-pack "Bytes that one push may bring." (* 64 1024 1024))
(def ^:private exchange-limits {:max-pack max-pack :max-objects 200000})

(def ^:private schema
  (mapv (fn [[ident type & {:as more}]]
          (merge {:db/ident ident :db/valueType type :db/cardinality :db.cardinality/one} more))
        [[:simmis.proposal/id :db.type/uuid :db/unique :db.unique/identity]
         [:simmis.proposal/branch :db.type/string :db/index true]
         [:simmis.proposal/title :db.type/string]
         [:simmis.proposal/text :db.type/string]
         [:simmis.proposal/author :db.type/string]
         [:simmis.proposal/opened :db.type/instant]
         [:simmis.proposal/status :db.type/keyword :db/index true] ; :open :accepted :rejected :withdrawn
         [:simmis.proposal/decided :db.type/instant]
         [:simmis.proposal/decided-by :db.type/string]
         [:simmis.proposal/revision :db.type/string] ; the commit that accepted it
         [:simmis.proposal/versions :db.type/ref :db/cardinality :db.cardinality/many :db/isComponent true]
         [:simmis.version/number :db.type/long]
         [:simmis.version/oid :db.type/string]
         [:simmis.version/by :db.type/string]
         [:simmis.version/at :db.type/instant]]))

;; Repositories. Open one per Memory, when it is first needed.

(def ^:private pushed "git")

(declare repository!)

(defn- entry [{:keys [entries]} memory]
  (let [all (swap! entries (fn [m] (cond (nil? m) m (m memory) m
                                         :else (assoc m memory {:lock (Object.) :repository (atom nil)}))))]
    (check all :unavailable)
    (all memory)))

(defn call
  "Call `f` with the repository of a Memory while nobody else changes it. Nil if
   nobody has used Git with it, unless `:create?`."
  [service memory {:keys [create?]} f]
  (let [{:keys [lock] :as entry} (entry service memory)]
    (locking lock
      (when-let [repository (repository! service entry memory create?)] (f repository)))))

(defn with-service
  "Call `f` with a service for the repositories of the Memories that `lookup`
   opens, starting with those in `memories`, which somebody has used Git with.
   Finish all uses before leaving it, and leave it before the stores."
  [lookup memories f]
  (let [service {:lookup lookup :entries (atom {})}]
    (try (doseq [memory memories] (call service memory nil identity))
         (f service)
         (finally
           (doseq [{:keys [lock repository]} (vals (first (reset-vals! (:entries service) nil)))]
             (locking lock
               (when-let [{:keys [conn objects]} @repository]
                 (store/close! objects)
                 (d/release conn))
               (reset! repository nil)))))))

(defn- connect! [live]
  (let [conn (d/connect (assoc (:config @live) :branch (ws/branch-key pushed)))]
    (when-let [missing (seq (remove #(d/entity @conn [:db/ident (:db/ident %)]) schema))]
      (d/transact conn (vec missing)))
    {:conn conn :objects (store/open conn) :live live :merges (atom {})}))

(defn- main [conn] (repo/head-commit conn))
(defn- oid-of [conn id] (:geschichte.commit/git-oid (repo/commit-by-id conn id)))
(defn- commit-of [conn oid]
  (d/entity @conn [:geschichte.commit/id
                   (d/q '[:find ?id . :in $ ?oid :where [?e :geschichte.commit/git-oid ?oid] [?e :geschichte.commit/id ?id]]
                        @conn oid)]))

(defn- main-oid [{:keys [conn]}] (some->> (main conn) :geschichte.commit/id (oid-of conn)))

(defn- follow!
  "Bring `main` up to what the Memory has now, with the Git form of new commits."
  [{:keys [live conn objects]}]
  (let [head (files/head live)]
    (when-not (= "empty" head)
      (when-not (= head (files/head conn)) (ws/advance! live conn))
      (when-not (oid-of conn (parse-uuid head))
        (project/persist-missing! conn objects (parse-uuid head))))))

(defn- heads
  "The OID of every pushed branch by name, without `main`."
  [conn]
  (into {} (keep (fn [[ref id]]
                   (when (and id (str/starts-with? ref "refs/heads/") (not= ref repo/default-branch))
                     [(subs ref 11) (oid-of conn id)])))
        (repo/refs conn)))

;; Proposals

(defn- proposals-of [db branch]
  (->> (d/q '[:find [?p ...] :in $ ?b :where [?p :simmis.proposal/branch ?b]] db branch)
       (map #(d/entity db %))
       (sort-by (juxt :simmis.proposal/opened :db/id))))

(defn- versions [proposal] (vec (sort-by :simmis.version/number (:simmis.proposal/versions proposal))))
(defn- tip [proposal] (:simmis.version/oid (peek (versions proposal))))
(defn- open? [proposal] (= :open (:simmis.proposal/status proposal)))

(defn- new-commits
  "The commits that `oid` adds to `main`, oldest first."
  [{:keys [conn objects] :as repository} oid]
  (->> (:commits (reachable/new-commits objects [oid] (some-> (main-oid repository) vector) #{}))
       (map (comp #(commit-of conn %) :oid))
       reverse))

(defn- option [options key]
  (some #(when (str/starts-with? % (str key "=")) (not-empty (str/trim (subs % (inc (count key)))))) options))

(defn- shorten [s n] (if (<= (count s) n) s (str (subs s 0 (dec n)) "…")))

(defn- describe
  "Title and text of a new proposal: as the push says, or those of its only
   commit, or after the branch."
  [commits branch options]
  (let [[subject body] (when (= 1 (count commits))
                         (str/split (str/trim (or (:geschichte.commit/message (first commits)) "")) #"\n\s*" 2))
        named (str/trim (str/replace branch #"[-_/]+" " "))]
    {:title (shorten (or (option options "title") (not-empty subject) (not-empty named) branch) 200)
     :text (shorten (or (option options "description") body "") 4000)}))

(defn- version-tx [oid actor number]
  (cond-> {:simmis.version/number number :simmis.version/oid oid :simmis.version/at (java.util.Date.)}
    actor (assoc :simmis.version/by actor)))

(defn- merged? [{:keys [objects] :as repository} oid]
  (let [main (main-oid repository)]
    (boolean (and main (reachable/ancestor? objects oid main)))))

(defn- settle!
  "Make the proposal of one branch say what its ref does. `oid` is nil once the
   branch is gone. Returns what happened, and the proposal's id."
  [{:keys [conn live] :as repository} branch oid actor options]
  (let [prior (last (proposals-of @conn branch))
        id (:simmis.proposal/id prior)
        put! (fn [status data] (d/transact conn [(merge {:simmis.proposal/id id :simmis.proposal/status status
                                                         :simmis.proposal/decided (java.util.Date.)} data)]))
        accepted (when (and prior (open? prior)) (d/entity @live [:file-save/id id]))]
    (cond
      ;; The Memory has it, but this was interrupted before it could say so.
      accepted
      (do (put! :accepted {:simmis.proposal/decided-by (:file-save/actor accepted)
                           :simmis.proposal/revision (str (:file-save/revision accepted))})
          (recur repository branch oid actor options))
      (nil? oid)
      (when (and prior (open? prior))
        (put! :withdrawn (when actor {:simmis.proposal/decided-by actor}))
        {:event :withdrawn :id id})
      (= oid (some-> prior tip)) (when (open? prior) {:event :current :id id})
      (merged? repository oid)
      (when (and prior (open? prior))
        (put! :withdrawn (when actor {:simmis.proposal/decided-by actor}))
        {:event :withdrawn :id id})
      (and prior (open? prior))
      (let [{:keys [title text]} (when (or (option options "title") (option options "description"))
                                   (describe nil branch options))]
        (d/transact conn [(cond-> {:simmis.proposal/id id
                                   :simmis.proposal/versions [(version-tx oid actor (inc (count (versions prior))))]}
                            (option options "title") (assoc :simmis.proposal/title title)
                            (option options "description") (assoc :simmis.proposal/text text))])
        {:event :updated :id id})
      :else
      (let [id (random-uuid)
            {:keys [title text]} (describe (new-commits repository oid) branch options)]
        (d/transact conn [(cond-> {:simmis.proposal/id id :simmis.proposal/branch branch :simmis.proposal/title title
                                   :simmis.proposal/text text :simmis.proposal/opened (java.util.Date.)
                                   :simmis.proposal/status :open :simmis.proposal/versions [(version-tx oid actor 1)]}
                            actor (assoc :simmis.proposal/author actor))])
        {:event :opened :id id}))))

(defn- settle-all!
  "Refs decide. This catches up with a push whose host stopped before it could
   record a proposal."
  [{:keys [conn] :as repository}]
  (let [refs (heads conn)
        open (d/q '[:find [?b ...] :where [?p :simmis.proposal/status :open] [?p :simmis.proposal/branch ?b]] @conn)]
    (doseq [branch (into (set open) (keys refs))] (settle! repository branch (refs branch) nil nil))))

(defn- repository!
  "The open repository of a Memory at its current head. Nil if nobody has used
   Git with it, unless `create?`. Call while holding its lock."
  [{:keys [lookup]} {:keys [repository]} memory create?]
  (when-not @repository
    (let [live (lookup memory)
          there? (contains? (ws/list live) (ws/branch-key pushed))]
      (when (or there? create?)
        (when-not there? (ws/fork! live pushed))
        (let [opened (connect! live)]
          (reset! repository opened)
          (follow! opened)
          (settle-all! opened)))))
  (when-let [open @repository] (follow! open) open))

(defn serve
  "The Git objects of a Memory, to clone and fetch from."
  [service memory]
  (call service memory {:create? true} :objects))

;; Reading proposals

(defn- summary [proposal]
  (let [{:simmis.proposal/keys [id branch title author opened status decided decided-by revision]} proposal
        all (versions proposal)]
    (cond-> {:id (str id) :branch branch :title title :author author :opened (inst-ms opened) :status status
             :tip (tip proposal) :version (count all) :updated (inst-ms (:simmis.version/at (peek all)))}
      decided (assoc :decided (inst-ms decided) :decided-by decided-by)
      revision (assoc :revision revision))))

(defn listing
  "The open proposals of a Memory and the last decided ones, newest first.
   Never waits, so what a push or decision in progress changes may be missing."
  [{:keys [entries]} memory]
  (when-let [{:keys [conn live]} (some-> (get @entries memory) :repository deref)]
    (let [db @conn
          rows (->> (d/q '[:find [?p ...] :where [?p :simmis.proposal/id]] db)
                    (map (comp summary #(d/entity db %)))
                    (sort-by (comp - :updated)))]
      ;; Whether these can be merged depends on what the Memory has now.
      (into (into [] (comp (filter #(= :open (:status %))) (map #(assoc % :main (files/head live)))) rows)
            (take 24 (sort-by (comp - :decided) (remove #(= :open (:status %)) rows)))))))

(defn- find! [{:keys [conn]} id]
  (let [proposal (d/entity @conn [:simmis.proposal/id (parse-uuid id)])]
    (check (:simmis.proposal/branch proposal) :missing)
    proposal))

(def ^:private shown-commits 100)
(def ^:private shown-text (* 256 1024))

(defn- commit-row [commit]
  (let [message (or (:geschichte.commit/message commit) "")]
    {:oid (:geschichte.commit/git-oid commit) :title (shorten (first (str/split-lines (str message "\n"))) 200)
     :author (files/author-id (:geschichte.commit/author commit))
     :time (inst-ms (:geschichte.commit/time commit))}))

(defn- trial
  "Try to merge `oid` into the Memory, without publishing. Remembered until
   either side moves."
  [{:keys [live merges conn]} oid]
  (let [head (files/head live) k [oid head]]
    (or (get @merges k)
        (let [result
              (try
                (checkout/with-workspace! conn
                  (fn [child]
                    (if (exchange/try-incoming! child @live (:geschichte.commit/id (commit-of conn oid))
                                                {:commit? true :message "Trial" :author "simmis"})
                      {:state :ready} {:state :merged})))
                (catch clojure.lang.ExceptionInfo e
                  (let [{:keys [reason path paths detail by]} (ex-data e)]
                    (when-not reason (throw e))
                    (cond-> {:state (if (= :conflict reason) :conflict :refused) :reason reason}
                      (or path (seq paths)) (assoc :paths (vec (take 20 (or paths [path]))))
                      detail (assoc :detail detail)
                      by (assoc :by by)))))]
          (swap! merges #(assoc (if (< (count %) 64) % {}) k result))
          result))))

(defn detail
  "One proposal with its versions, commits, the files that it changes and whether
   it can be accepted. `:version` selects an earlier one. Texts come for the
   first files, others when `:path` asks for one."
  [service memory id {:keys [version path]}]
  (call service memory nil
    (fn [{:keys [conn objects] :as repository}]
      (let [proposal (find! repository id)
            all (versions proposal)
            shown (if version (some #(when (= version (:simmis.version/number %)) %) all) (peek all))
            _ (check shown :missing)
            oid (:simmis.version/oid shown)
            revision (:simmis.proposal/revision proposal)
            ;; An accepted proposal is compared to the main it was merged into.
            against (if revision
                      (let [commit (repo/commit-by-id conn (parse-uuid revision))]
                        ;; Into an empty Memory it came as it was, without a merge.
                        (when-not (= (tip proposal) (:geschichte.commit/git-oid commit))
                          (:geschichte.commit/id (first (:geschichte.commit/parents commit)))))
                      (:geschichte.commit/id (main conn)))
            after (:geschichte.commit/id (commit-of conn oid))
            base (when against (merge/merge-base conn against after))
            commits (reverse (map #(commit-of conn (:oid %))
                                  (:commits (reachable/new-commits objects [oid] (when against [(oid-of conn against)]) #{}))))]
        (cond-> (assoc (summary proposal)
                       :text (:simmis.proposal/text proposal)
                       :shown {:number (:simmis.version/number shown) :oid oid}
                       :versions (mapv (fn [v] {:number (:simmis.version/number v) :oid (:simmis.version/oid v)
                                                :by (:simmis.version/by v) :at (inst-ms (:simmis.version/at v))}) all)
                       :commits (mapv commit-row (take-last shown-commits commits))
                       :commit-count (count commits)
                       :changes (exchange/changes conn base {:after after :strict? false :only path
                                                              :max-text (if path (* 2 1024 1024) shown-text)}))
          (open? proposal) (assoc :merge (trial repository (tip proposal))))))))

;; Changing them

(defn pushed!
  "Record what a push did to the branches of `repository`, which `call` gave to
   whoever serves the push. Returns for each branch its name, the `:event`, the
   proposal's `:id` and, if it has a new version, whether that can be merged."
  [repository actor updates options]
  (vec (for [{:keys [ref new]} updates :when (str/starts-with? ref "refs/heads/")
             :let [branch (subs ref 11)
                   {:keys [id event] :as made} (settle! repository branch new actor options)]]
         (cond-> {:branch branch :event (or event :unchanged)}
           id (merge (summary (find! repository (str id))) made {:id (str id)})
           (#{:opened :updated} event) (assoc :merge (trial repository new))))))

(defn author?
  "Whether `actor` opened the last proposal from this branch, or nobody did."
  [{:keys [conn]} branch actor]
  (let [proposal (last (proposals-of @conn branch))]
    (or (nil? proposal) (= actor (:simmis.proposal/author proposal)))))

(defn close!
  "Reject an open proposal, or withdraw it. Its commits stay for reading.
   `fence!` is as for `accept!`."
  [service memory actor id oid status fence!]
  (call service memory nil
    (fn [{:keys [conn] :as repository}]
      (let [proposal (find! repository id)]
        (if (and (= status (:simmis.proposal/status proposal)) (= actor (:simmis.proposal/decided-by proposal)))
          (summary proposal)
          (do (check (open? proposal) :decided)
              (check (= oid (tip proposal)) :stale)
              (fence! #(d/transact conn [{:simmis.proposal/id (parse-uuid id) :simmis.proposal/status status
                                          :simmis.proposal/decided-by actor :simmis.proposal/decided (java.util.Date.)}]))
              (summary (find! repository id))))))))

(def ^:private attempts "How often to start over when somebody else changes the Memory meanwhile." 5)

(defn accept!
  "Merge the reviewed version `oid` of a proposal into the Memory. The merge is
   made aside. `fence!` gets a function that publishes it and calls that, if the
   actor may still do this, once for each attempt."
  [service memory actor id oid message fence!]
  (call service memory nil
    (fn [{:keys [conn objects live] :as repository}]
      (loop [attempt 1]
        (let [proposal (find! repository id)]
          (if (and (= :accepted (:simmis.proposal/status proposal)) (= oid (tip proposal)))
            (do (check (= actor (:simmis.proposal/decided-by proposal)) :decided)
                (summary proposal))
            (let [_ (check (open? proposal) :decided)
                  _ (check (= oid (tip proposal)) :stale)
                  incoming {:oid oid :bytes (exchange/pack-bytes objects oid (main-oid repository) exchange-limits)}
                  published?
                  (checkout/with-workspace! live
                    (fn [child]
                      (let [checkpoint (d/commit-id @child)
                            revision (exchange/merge-incoming!
                                      child incoming (assoc exchange-limits :commit? true :message message
                                                            :author (files/author live actor)))]
                        (check revision :merged)
                        (d/transact child [{:file-save/id (parse-uuid id) :file-save/actor actor
                                            :file-save/revision revision :file-save/published revision
                                            :file-save/digest (hasch/uuid [::accepted id oid])}])
                        (fence! (fn []
                                  (locking live
                                    (when (= checkpoint (d/commit-id @live))
                                      (d/fast-forward! live (d/commit-id @child))
                                      true)))))))]
              (if published?
                (do (follow! repository)
                    (settle! repository (:simmis.proposal/branch proposal) oid actor nil)
                    (summary (find! repository id)))
                (do (check (< attempt attempts) :busy)
                    (follow! repository)
                    (recur (inc attempt)))))))))))
