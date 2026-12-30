(ns is.simm.desktop.branches
  "A Memory as a Git repository, and its branches as proposals.

   What is proposed stays beside the Memory, on Datahike branches of the same
   store. Nothing that reads the Memory sees it before it is accepted. There,
   `main` follows the Memory, and every other branch is a proposal: each push
   adds a version and deleting the branch withdraws it. Accepting one merges its
   commits into the Memory as they are.

   There are two of these repositories, the spaces of a Memory. People push to
   `:shared`, which everyone who can read the Memory may read. `:review` holds
   what is made in Simmis, by agents above all, for the reviewers alone.

   The host authorizes. `accept!` and `close!` enter its fence while they hold a
   repository. So nobody may wait for a repository inside the fence: there, only
   `listing` is allowed."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [datahike.api :as d]
            [geschichte.git.checkout :as checkout]
            [geschichte.git.project :as project]
            [geschichte.git.reachable :as reachable]
            [geschichte.git.receive-pack-server :as receive]
            [geschichte.git.store :as store]
            [geschichte.merge :as merge]
            [geschichte.repo :as repo]
            [geschichte.workspace :as ws]
            [hasch.core :as hasch]
            [is.simm.decision :as decision]
            [is.simm.desktop.actions :as actions]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-exchange :as exchange]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.proposal-checks :as checks]
            [is.simm.schema.managed :as managed]
            [replikativ.logging :as log])
  (:import [java.time LocalDate ZoneOffset]))

(defn- check
  ([ok reason] (check ok reason nil))
  ([ok reason data] (when-not ok (throw (ex-info (name reason) (assoc data :reason reason))))))

(def ^:private max-objects 200000)

(def ^:private schema
  (mapv (fn [[ident type & {:as more}]]
          (merge {:db/ident ident :db/valueType type :db/cardinality :db.cardinality/one} more))
        [[:simmis.proposal/id :db.type/uuid :db/unique :db.unique/identity]
         [:simmis.proposal/branch :db.type/string :db/index true]
         [:simmis.proposal/title :db.type/string]
         [:simmis.proposal/text :db.type/string]
         [:simmis.proposal/author :db.type/string]
         [:simmis.proposal/opened :db.type/instant]
         [:simmis.proposal/status :db.type/keyword :db/index true] ; :draft :discarded, once proposed :open :accepted :rejected :withdrawn
         [:simmis.proposal/drafted :db.type/long] ; how many versions it had as a draft
         [:simmis.proposal/decided :db.type/instant]
         [:simmis.proposal/decided-by :db.type/string]
         [:simmis.proposal/revision :db.type/string] ; the commit that accepted it
         [:simmis.proposal/agent :db.type/string] ; the handle of the agent who made it for the author
         [:simmis.proposal/room :db.type/string]
         [:simmis.proposal/thread :db.type/string] ; where people discuss it, if not in a thread of its own
         [:simmis.proposal/parent :db.type/uuid] ; the proposal that this one builds on
         [:simmis.proposal/versions :db.type/ref :db/cardinality :db.cardinality/many :db/isComponent true]
         [:simmis.version/number :db.type/long]
         [:simmis.version/oid :db.type/string]
         [:simmis.version/by :db.type/string]
         [:simmis.version/at :db.type/instant]
         [:simmis.version/agent :db.type/string]
         [:simmis.version/run :db.type/string :db/index true]
         [:simmis.version/command :db.type/uuid :db/index true] ; what somebody did in Simmis that made it
         [:simmis.version/step :db.type/string] ; the action that made it, see `actions/run!`
         [:simmis.version/base :db.type/uuid] ; the last commit it then had in common with main
         [:simmis.version/paths :db.type/string :db/cardinality :db.cardinality/many]
         [:simmis.version/file-title :db.type/string]
         [:simmis.version/reports :db.type/string]
         ;; The programs that ran on exactly these files.
         [:simmis.version/checks :db.type/ref :db/cardinality :db.cardinality/many :db/isComponent true]
         [:simmis.check/position :db.type/long]
         [:simmis.check/command :db.type/string]
         [:simmis.check/exit :db.type/long]
         [:simmis.check/ms :db.type/long]]))

;; Repositories. Open one per Memory and space, when it is first needed.

(def ^:private spaces "The Datahike branch of each." {:shared "git" :review "review"})

(declare repository!)

(defn- entry [{:keys [entries]} memory space]
  (check (spaces space) :missing)
  (let [k [memory space]
        all (swap! entries (fn [m] (cond (nil? m) m (m k) m
                                         :else (assoc m k {:lock (Object.) :repository (atom nil)}))))]
    (check all :unavailable)
    (all k)))

(defn call
  "Call `f` with a repository of a Memory while nobody else changes it. Nil if
   nobody has used it, unless `:create?`."
  [service memory {:keys [create? space] :or {space :shared}} f]
  (let [{:keys [lock] :as entry} (entry service memory space)]
    (locking lock
      (when-let [repository (repository! service entry memory space create?)]
        (f (assoc repository :checker (:checker service)))))))

(defn with-service
  "Call `f` with a service for the repositories of the Memories that `lookup`
   opens, starting with those in `memories`, which have proposals or were cloned.
   Finish all uses before leaving it, and leave it before the stores."
  [lookup memories f]
  (let [service {:lookup lookup :entries (atom {})}]
    (try (doseq [memory memories space (keys spaces)] (call service memory {:space space} identity))
         (f service)
         (finally
           (doseq [{:keys [lock repository]} (vals (first (reset-vals! (:entries service) nil)))]
             (locking lock
               (when-let [{:keys [conn objects]} @repository]
                 (store/close! objects)
                 (d/release conn))
               (reset! repository nil)))))))

(defn- connect! [live space]
  (let [conn (d/connect (assoc (:config @live) :branch (ws/branch-key (spaces space))))]
    (when-let [missing (seq (remove #(d/entity @conn [:db/ident (:db/ident %)]) schema))]
      (d/transact conn (vec missing)))
    {:conn conn :objects (exchange/open-objects conn) :live live :space space :merges (atom {}) :views (atom {}) :tried (atom {})}))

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
(defn- steps
  "The actions that people ran in a proposal, each with the `:oid` of its commit, in their order."
  [proposal]
  (for [{:simmis.version/keys [step oid]} (versions proposal) :when step] (assoc (edn/read-string step) :oid oid)))

(defn- tip [proposal] (:simmis.version/oid (peek (versions proposal))))
(defn- open? [proposal] (= :open (:simmis.proposal/status proposal)))
(defn- draft? [proposal] (= :draft (:simmis.proposal/status proposal)))
(defn- pending? "Whether it can still change." [proposal] (or (open? proposal) (draft? proposal)))
(defn- unproposed? "Whether nobody was ever asked to decide about it." [proposal]
  (contains? #{:draft :discarded} (:simmis.proposal/status proposal)))

(defn- new-commits
  "The commits that `oid` adds to `main`, oldest first."
  [{:keys [conn objects] :as repository} oid]
  (->> (:commits (reachable/new-commits objects [oid] (some-> (main-oid repository) vector) #{}))
       (map (comp #(commit-of conn %) :oid))
       reverse))

(defn- options
  "The title and text among the options of a push."
  [push-options]
  (into {} (for [[k prefix] {:title "title=" :text "description="}
                 :let [value (some #(when (str/starts-with? % prefix) (not-empty (str/trim (subs % (count prefix))))) push-options)]
                 :when value]
             [k value])))

(defn- shorten [s n] (if (<= (count s) n) s (str (subs s 0 (dec n)) "…")))

(defn- describe
  "Title and text of a new proposal: as `given`, or those of its only commit, or
   after the branch."
  [commits branch given]
  (let [[subject body] (when (= 1 (count commits))
                         (str/split (str/trim (or (:geschichte.commit/message (first commits)) "")) #"\n\s*" 2))
        named (str/trim (str/replace branch #"[-_/]+" " "))]
    {:title (shorten (or (:title given) (not-empty subject) (not-empty named) branch) 200)
     :text (shorten (or (:text given) body "") 4000)}))

(defn- present [m] (into {} (remove (comp nil? val)) m))

(defn- checks
  "Those of the programs `ran`, each with the `:tree` it left, that ran on exactly
   the files of the commit `oid`. Of one command only the last."
  [conn oid ran]
  (when (seq ran)
    (let [files (into {} (for [[path {:keys [content mode]}] (repo/tree conn (:geschichte.commit/id (commit-of conn oid)))
                               :when (#{33188 33261} mode)]
                           [(str "/" path) content]))]
      (->> ran
           (filter #(= files (:tree %)))
           (reduce (fn [rows {:keys [command] :as row}] (conj (filterv #(not= command (:command %)) rows) row)) [])
           (take-last 12)
           (map-indexed (fn [i {:keys [command exit ms]}]
                          {:simmis.check/position i :simmis.check/command (shorten command 300)
                           :simmis.check/exit (long exit) :simmis.check/ms (long ms)}))
           vec))))

(defn- version-tx [conn oid actor number {:keys [run agent paths ran command step file-title]}]
  (present {:simmis.version/number number :simmis.version/oid oid :simmis.version/at (java.util.Date.)
            :simmis.version/base (when-let [head (main conn)]
                                   (merge/merge-base conn (:geschichte.commit/id head) (:geschichte.commit/id (commit-of conn oid))))
            :simmis.version/by actor :simmis.version/command command :simmis.version/run run :simmis.version/agent agent
            :simmis.version/step (some-> step pr-str)
            :simmis.version/file-title file-title
            :simmis.version/checks (not-empty (checks conn oid ran))
            :simmis.version/paths (not-empty (vec (take 24 paths)))}))

(defn- merged? [{:keys [objects] :as repository} oid]
  (let [main (main-oid repository)]
    (boolean (and main (reachable/ancestor? objects oid main)))))

(defn- settle!
  "Make the proposal of one branch say what its ref does. `oid` is nil once the
   branch is gone. `given` can say more about a new version or proposal. Returns
   what happened, and the proposal's id."
  [{:keys [conn live] :as repository} branch oid actor given]
  (let [prior (last (proposals-of @conn branch))
        id (:simmis.proposal/id prior)
        put! (fn [status data] (d/transact conn [(merge {:simmis.proposal/id id :simmis.proposal/status status
                                                         :simmis.proposal/decided (java.util.Date.)} data)]))
        gone (if (and prior (draft? prior)) :discarded :withdrawn)
        saved (when (and prior (open? prior)) (d/entity @live [:file-save/id id]))
        accepted (when (:file-save/revision saved) saved)]
    (cond
      ;; The Memory has it, but this was interrupted before it could say so.
      accepted
      (do (put! :accepted {:simmis.proposal/decided-by (:file-save/actor accepted)
                           :simmis.proposal/revision (str (:file-save/revision accepted))})
          (recur repository branch oid actor given))
      (nil? oid)
      (when (and prior (pending? prior))
        (put! gone (when actor {:simmis.proposal/decided-by actor}))
        {:event :withdrawn :id id})
      (= oid (some-> prior tip)) (when (pending? prior) {:event :current :id id})
      (merged? repository oid)
      (when (and prior (pending? prior))
        (put! gone (when actor {:simmis.proposal/decided-by actor}))
        {:event :withdrawn :id id})
      (and prior (pending? prior))
      (let [{:keys [title text]} (describe nil branch given)]
        (d/transact conn [(cond-> {:simmis.proposal/id id
                                   :simmis.proposal/versions [(version-tx conn oid actor (inc (count (versions prior))) given)]}
                            (:title given) (assoc :simmis.proposal/title title)
                            (:text given) (assoc :simmis.proposal/text text))])
        {:event :updated :id id})
      :else
      (let [{:keys [id agent room thread parent status]} given
            id (or id (random-uuid))
            {:keys [title text]} (describe (new-commits repository oid) branch given)]
        (d/transact conn [(present {:simmis.proposal/id id :simmis.proposal/branch branch :simmis.proposal/title title
                                    :simmis.proposal/text text :simmis.proposal/opened (java.util.Date.)
                                    :simmis.proposal/status (or status :open) :simmis.proposal/versions [(version-tx conn oid actor 1 given)]
                                    :simmis.proposal/author actor :simmis.proposal/agent agent :simmis.proposal/room room
                                    :simmis.proposal/thread thread :simmis.proposal/parent parent})])
        {:event :opened :id id}))))

(defn- settle-all!
  "Refs decide. This catches up with a push whose host stopped before it could
   record a proposal."
  [{:keys [conn] :as repository}]
  (let [refs (heads conn)
        open (d/q '[:find [?b ...] :in $ [?s ...] :where [?p :simmis.proposal/status ?s] [?p :simmis.proposal/branch ?b]] @conn [:draft :open])]
    (doseq [branch (into (set open) (keys refs))] (settle! repository branch (refs branch) nil nil))))

(defn- repository!
  "The open repository of a Memory at its current head. Nil if nobody has used
   Git with it, unless `create?`. Call while holding its lock."
  [{:keys [lookup]} {:keys [repository]} memory space create?]
  (when-not @repository
    (let [live (lookup memory)
          there? (contains? (ws/list live) (ws/branch-key (spaces space)))]
      (when (or there? create?)
        (when-not there? (ws/fork! live (spaces space)))
        (let [opened (connect! live space)]
          (reset! repository opened)
          (follow! opened)
          (settle-all! opened)))))
  (when-let [open @repository] (follow! open) open))

(defn serve
  "The Git objects of a Memory, to clone and fetch from."
  [service memory space]
  (call service memory {:create? true :space space} :objects))

;; Reading proposals

(defn- opened
  "The repository if it is open already, for reading what it has now."
  [{:keys [entries]} memory space]
  (some-> (get @entries [memory space]) :repository deref))

(defn- summary [proposal]
  (let [{:simmis.proposal/keys [id branch title author opened status drafted decided decided-by revision agent room thread parent]} proposal
        db (d/entity-db proposal)
        secret (into #{} (map first) (hidden/pairs db))
        all (versions proposal)
        runs (into [] (keep :simmis.version/run) all)]
    (cond-> (present {:id (str id) :branch branch :title (hidden/mask db title) :author author :opened (inst-ms opened) :status status :drafted drafted
                      :tip (tip proposal) :version (count all) :updated (inst-ms (:simmis.version/at (peek all)))
                      :agent agent :room room :thread thread :parent (some-> parent str) :runs (not-empty runs)
                      :paths (not-empty (vec (sort (remove secret (some (comp seq :simmis.version/paths) (rseq all))))))})
      decided (assoc :decided (inst-ms decided) :decided-by decided-by)
      (:simmis.version/base (peek all)) (assoc :base (str (:simmis.version/base (peek all))))
      revision (assoc :revision revision))))

(defn- all-paths
  "The files that any version of a proposal changed. A person who saves one after
   the other in a draft makes many versions."
  [proposal]
  (let [secret (into #{} (map first) (hidden/pairs (d/entity-db proposal)))]
    (vec (take 24 (sort (into #{} (comp (mapcat :simmis.version/paths) (remove secret)) (versions proposal)))))))

(defn- file-title [proposal path]
  ;; A later version may change only another file. Never use the label of
  ;; a hidden file, even if hiding it changed which path the list shows first.
  (when (managed/record-id path)
    (let [v (some #(when (some #{path} (:simmis.version/paths %)) %) (rseq (versions proposal)))]
      (when (= path (first (sort (:simmis.version/paths v))))
        (hidden/mask (d/entity-db proposal) (:simmis.version/file-title v))))))

(defn listing
  "The drafts and open proposals of a Memory and the last decided ones, newest first, each
   with its `:space`, and as `:paths` what any version changed. Never waits, so what a push or decision in progress changes
   may be missing."
  [service memory]
  (let [pending? (comp #{:draft :open} :status)
        rows (->> (for [space (keys spaces)
                        :let [{:keys [conn live]} (opened service memory space)] :when conn
                        :let [db @conn]
                        p (d/q '[:find [?p ...] :where [?p :simmis.proposal/id]] db)]
                    ;; Whether it can be merged depends on what the Memory has now.
                    (let [proposal (d/entity db p)
                          row (assoc (summary proposal) :space space :paths (not-empty (all-paths proposal)))
                          title (file-title proposal (first (:paths row)))]
                      (cond-> row
                        title (assoc :file-title title)
                        (pending? row) (assoc :main (files/head live)))))
                  (sort-by (comp - :updated)))]
    (into (filterv pending? rows)
          (take 24 (sort-by (comp - :decided) (remove pending? rows))))))

(defn- proposal-at [{:keys [conn]} id]
  (when-let [id (some-> id str parse-uuid)]
    (let [proposal (d/entity @conn [:simmis.proposal/id id])]
      (when (:simmis.proposal/branch proposal) proposal))))

(defn- find! [repository id]
  (doto (proposal-at repository id) (check :missing)))

(defn space-of
  "The space that holds a proposal. Never waits."
  [service memory id]
  (some #(when (some-> (opened service memory %) (proposal-at id)) %) (keys spaces)))

(defn row
  "One proposal as in `listing`, or nil. Never waits."
  [service memory id]
  (when-let [space (space-of service memory id)]
    (assoc (summary (find! (opened service memory space) id)) :space space)))

(defn- merge-key [tip conn checker]
  [tip (files/state conn) (:programs checker)])

(defn check-failure
  "Feedback for Request changes, only for the same proposal tip and Memory.
   Never wait for a repository while admitting a Run."
  [service memory tip]
  (when-let [{:keys [live merges]} (opened service memory :review)]
    (let [{:keys [failure attempts]} (get @merges (merge-key tip live (:checker service)))]
      (cond-> failure attempts (assoc :attempts attempts)))))

(def ^:private shown-commits 100)
(def ^:private shown-text (* 256 1024))

(defn- commit-row [commit]
  (let [message (or (hidden/mask (d/entity-db commit) (:geschichte.commit/message commit)) "")]
    {:oid (:geschichte.commit/git-oid commit) :title (shorten (first (str/split-lines (str message "\n"))) 200)
     :author (files/author-id (:geschichte.commit/author commit))
     :time (inst-ms (:geschichte.commit/time commit))}))

(defn- checked-merge [child before revision checker]
  (let [result (when before
                 (checks/evaluate #(hidden/read-at child before %)
                                  #(hidden/read-at child revision %)
                                  (delay (exchange/both-files child before revision)) checker))]
    (cond-> (assoc result :state :ready)
      (:failure result) (assoc :state :refused :reason :checks))))

(defn- reports [version]
  (some-> version :simmis.version/reports edn/read-string))

(defn- record-checks!
  "Record bounded summaries on submission and acceptance attempts only.
   Output stays out of history because files can later be hidden."
  [{:keys [conn] :as repository} id before phase result]
  (when-let [results (:results result)]
    (let [version (peek (versions (find! repository id)))
          row {:at (System/currentTimeMillis) :basis (str before) :phase phase
               :results (mapv #(dissoc % :report) results)}
          history (vec (take-last 12 (conj (or (reports version) []) row)))]
      (d/transact conn [{:db/id (:db/id version) :simmis.version/reports (pr-str history)}])))
  result)

(defn- remember! [merges k result]
  (swap! merges #(assoc (if (< (count %) 64) % {}) k result))
  result)

(defn- trial
  "Try to merge `oid` into the Memory, without publishing. Remembered until
   either side moves."
  [{:keys [live merges conn checker]} oid]
  (let [k (merge-key oid conn checker)
        cached (get @merges k)]
    ;; A read may retry an SCI or analyzer error. It must never start a
    ;; machine, nor replace a completed machine result with a preview.
    (or (when (or (and (:preview? checker) (some #(= :machine (:runner %)) (:results cached)))
                  (not (some #(#{:error :timeout :pending} (:status %)) (:results cached))))
          cached)
        (let [result
              (try
                (checkout/with-workspace! conn
                  (fn [child]
                    (if-let [revision (exchange/try-incoming! child @live (:geschichte.commit/id (commit-of conn oid))
                                                              {:commit? true :message "Trial" :author "simmis"})]
                      (checked-merge child (:geschichte.commit/id (main conn)) revision checker)
                      {:state :merged})))
                (catch clojure.lang.ExceptionInfo e
                  (let [{:keys [reason path paths detail by]} (ex-data e)]
                    (when-not reason (throw e))
                    (cond-> {:state (if (= :conflict reason) :conflict :refused) :reason reason}
                      (or path (seq paths)) (assoc :paths (vec (take 20 (or paths [path]))))
                      detail (assoc :detail detail)
                      by (assoc :by by)))))]
          (remember! merges k result)))))

(defn- waiting-for
  "The proposal that has to be accepted before this one, if any."
  [repository proposal]
  (let [parent (proposal-at repository (:simmis.proposal/parent proposal))]
    (when (and parent (not= :accepted (:simmis.proposal/status parent))) parent)))

(defn- sides
  "What to compare for a version of a proposal, by default the last one: the
   commit `:after`, and the last one it has in common with main, `:base`."
  [{:keys [conn] :as repository} proposal version]
  (let [all (versions proposal)
        shown (if version (some #(when (= version (:simmis.version/number %)) %) all) (peek all))
        _ (check shown :missing)
        revision (:simmis.proposal/revision proposal)
        ;; An accepted proposal is compared to the main it was merged into.
        against (if revision
                  (let [commit (repo/commit-by-id conn (parse-uuid revision))]
                    ;; Into an empty Memory it came as it was, without a merge.
                    (when-not (= (tip proposal) (:geschichte.commit/git-oid commit))
                      (:geschichte.commit/id (first (:geschichte.commit/parents commit)))))
                  ;; One that builds on another shows what it adds to that.
                  (or (when-let [parent (waiting-for repository proposal)]
                        (:geschichte.commit/id (commit-of conn (tip parent))))
                      (:geschichte.commit/id (main conn))))
        after (:geschichte.commit/id (commit-of conn (:simmis.version/oid shown)))]
    {:shown shown :against against :after after :base (when against (merge/merge-base conn against after))}))

(defn file
  "The bytes of one file `before` or `after` a version of a proposal."
  [service memory id {:keys [version path side]}]
  (call service memory {:space (space-of service memory id)}
    (fn [{:keys [conn] :as repository}]
      (let [{:keys [base after]} (sides repository (find! repository id) version)
            commit (case side "before" base "after" after)
            bytes (when commit (hidden/read-at conn commit path))]
        (check bytes :missing)
        bytes))))

(defn playtest-files
  "Read both files at the same recorded version. A caller-supplied oid
   is a precondition, never a way to address arbitrary commits."
  [service memory {:keys [proposal version tip]} paths]
  (call service memory {:space (space-of service memory proposal)}
    (fn [{:keys [conn] :as repository}]
      (let [row (find! repository proposal)
            shown (some #(when (= version (:simmis.version/number %)) %) (versions row))
            oid (:simmis.version/oid shown)]
        (check (and (pending? row) oid (= oid tip)) :stale)
        (let [commit (:geschichte.commit/id (commit-of conn oid))]
          (check commit :missing)
          (mapv #(hidden/read-at conn commit %) paths))))))

(declare overtaken)

(defn detail
  "One proposal with its versions, commits, the files that it changes and whether
   it can be accepted. `:version` selects an earlier one. Texts come for the
   first files, others when `:path` asks for one."
  [service memory id {:keys [version path]}]
  (call service memory {:space (space-of service memory id)}
    (fn [{:keys [conn objects] :as repository}]
      (let [proposal (find! repository id)
            all (versions proposal)
            {:keys [shown against after base]} (sides repository proposal version)
            oid (:simmis.version/oid shown)
            origin (some-> (first all) :simmis.version/step edn/read-string :origin)
            commits (reverse (map #(commit-of conn (:oid %))
                                  (:commits (reachable/new-commits objects [oid] (when against [(oid-of conn against)]) #{}))))]
        (cond-> (assoc (summary proposal)
                       :text (hidden/mask @conn (:simmis.proposal/text proposal))
                       :base (some-> base str)
                       :shown {:number (:simmis.version/number shown) :oid oid}
                       :checks (mapv (fn [{:simmis.check/keys [command exit ms]}] {:command command :exit exit :ms ms})
                                     (sort-by :simmis.check/position (:simmis.version/checks shown)))
                       :versions (mapv (fn [v] (present {:number (:simmis.version/number v) :oid (:simmis.version/oid v)
                                                         :by (:simmis.version/by v) :at (inst-ms (:simmis.version/at v))
                                                         :agent (:simmis.version/agent v) :run (:simmis.version/run v)})) all)
                       :commits (mapv commit-row (take-last shown-commits commits))
                       :commit-count (count commits)
                       :changes (exchange/changes conn base {:after after :strict? false :only path
                                                              :max-text (if path (* 2 1024 1024) shown-text)}))
          origin (assoc :origin origin)
          (:simmis.proposal/parent proposal)
          (assoc :builds-on (some-> (proposal-at repository (:simmis.proposal/parent proposal)) summary
                                    (select-keys [:id :title :status])))
          (:simmis.version/reports shown) (assoc :reports (reports shown))
          (pending? proposal) (assoc :merge (trial (assoc-in repository [:checker :preview?] true) (tip proposal)))
          (and (pending? proposal) (seq (steps proposal))) (assoc :steps (overtaken repository proposal (:live repository))))))))

(defn compared
  "What a version of a proposal changes, see `git-exchange/compared`."
  [service memory id {:keys [version]}]
  (call service memory {:space (space-of service memory id)}
    (fn [{:keys [conn] :as repository}]
      (let [{:keys [base after]} (sides repository (find! repository id) version)]
        (exchange/compared conn base after)))))

(defn both-files
  "The files before and after a version of a proposal, see `git-exchange/both-files`."
  [service memory id {:keys [version]}]
  (call service memory {:space (space-of service memory id)}
    (fn [{:keys [conn] :as repository}]
      (let [{:keys [base after]} (sides repository (find! repository id) version)]
        (exchange/both-files conn base after)))))

;; Changing them

(defn- take-in!
  "Merge what changed in the Memory. If that conflicts, the files `settled` stay
   as they are, or else `lenient?` leaves it out, for the draft to say so."
  [child onto {:keys [lenient? settled author]}]
  (try (exchange/merge! child onto {:message "Take in what changed in the Memory" :author author
                                    :side :ours :paths settled})
       (catch clojure.lang.ExceptionInfo e
         (when-not (and lenient? (= :conflict (:reason (ex-data e)))) (throw e)))))

(defn- commit-edit!
  "Commit `files` as somebody edited them on the commit `basis`, and merge them
   with what the branch has changed in them since."
  [child basis files options]
  (let [read-from (fn [commit] #(repo/read-at child commit (key %)))
        head (read-from (:geschichte.commit/id (main child)))
        same? (fn [a b] (every? #(java.util.Arrays/equals ^bytes (a %) ^bytes (b %)) files))]
    (cond
      (same? val head) nil
      (same? (read-from basis) head) (repo/commit-files! child files options)
      :else (do (repo/create-ref! child "edited" (repo/commit-by-id child basis))
                (repo/checkout! child "edited" {:force? true})
                (let [edited (:geschichte.commit/id (repo/commit-files! child files options))]
                  (repo/checkout! child "aside" {:force? true})
                  (exchange/merge! child edited options)
                  (main child))))))

(defn- version-files
  "Keep the label shown in the directory while the committed files are still
   open. Reading an imported Git tree later can require a write."
  [child commit paths]
  (let [path (first (sort (take 24 paths)))
        title (when-let [id (managed/record-id path)]
                (try
                  (when-let [text (files/source child path (str commit))]
                    (when-let [definition (managed/read-definition child (str commit))]
                      (:title (collections/display-record definition id path (managed/parse-record definition id text)))))
                  ;; A proposal may contain an invalid record. Review still shows its source.
                  (catch Exception _ nil)))]
    (cond-> {:paths paths} title (assoc :file-title (str title)))))

(defn- with-objects!
  "Give the `commit` of the private fork `child` its Git form, and call `publish!`
   with its `:oid` and the open objects. `known` are OIDs below it."
  [{:keys [objects]} child commit known publish!]
  (with-open [source (exchange/open-objects child)]
    (project/persist-missing! child source commit)
    (publish! {:oid (oid-of child commit)
               :source source
               ;; Following main can add packs behind this open handle.
               ;; object refreshes the catalog on a miss.
               :haves (filterv #(store/object objects %) known)})))

(defn- with-commit!
  "Commit `files`, bytes or nil by path, on top of the commit `from`, nil for
   none, and of the Memory's commit `onto`, if `from` does not have it yet.
   With `basis` they were edited on that commit, see `commit-edit!`. If that, or
   `lenient?`, a conflict with `onto` leaves it out, and with `settled` there are
   no `files`, see `take-in!`. The result is merged into the commit `into`, if
   there is one.
   Call publish! with the exact commit and a borrowed source store while its
   workspace is live. Nil if the files change nothing."
  [{:keys [conn] :as repository} from onto files {:keys [message author basis into lenient? settled]} publish!]
  (checkout/with-workspace! conn
    (fn [child]
      (if from
        (do (repo/create-ref! child "aside" from) (repo/checkout! child "aside" {:force? true}))
        ;; Two histories without a common commit could never be merged.
        (check (nil? (main child)) :stale))
      (when (and from onto)
        (take-in! child onto {:lenient? (or lenient? (some? basis)) :settled settled :author author}))
      (let [before (:geschichte.commit/id (if settled from (main child)))
            options {:message message :author author :discard-changes? true}
            own (:geschichte.commit/id (cond settled (main child)
                                             basis (commit-edit! child basis files options)
                                             :else (repo/commit-files! child files options)))
            [before commit] (if (and own into)
                              (do (repo/create-ref! child "ahead" into)
                                  (repo/checkout! child "ahead" {:force? true})
                                  (exchange/merge! child own {:message message :author author})
                                  [(:geschichte.commit/id into) (:geschichte.commit/id (main child))])
                              [before own])]
        (when (and commit (not= before commit))
          (with-objects! repository child commit
            (keep identity [(some->> from :geschichte.commit/id (oid-of child)) (some->> onto (oid-of child))
                            (some->> into :geschichte.commit/id (oid-of child))])
            #(publish! (merge % {:own (oid-of child own)}
                              (version-files child commit (or settled (exchange/changed-paths child before commit)))))))))))

(defn- free-branch [conn name]
  (let [taken (set (keys (heads conn)))]
    (first (remove #(or (taken %) (seq (proposals-of @conn %)))
                   (cons name (map #(str name "-" %) (iterate inc 2)))))))

(defn- record-version! [{:keys [objects] :as repository} actor branch old {:keys [oid own] :as commit} given]
  (exchange/transfer! objects commit max-objects)
  (let [update {:ref (str "refs/heads/" branch) :old old :new oid}
        result (receive/update-refs! objects [update])]
    (check (= [update] (:updates result)) :unavailable)
    (let [{:keys [id event]} (settle! repository branch oid actor (merge given (select-keys commit [:paths :file-title])))]
      (assoc (summary (find! repository id)) :event event :own own))))

(defn- check-submission!
  "Run the Memory's policy under the repository lock, outside the host fence. A
   draft waits with that until it is proposed."
  [{:keys [conn] :as repository} {:keys [id tip status] :as recorded}]
  (when-let [before (when-not (= :draft status) (:geschichte.commit/id (main conn)))]
    (when (repo/read-at conn before checks/settings)
      (record-checks! repository id before :trial (trial repository tip))))
  recorded)

(defn save-draft!
  "Commit `files`, as somebody edited them on the commit `basis` of the Memory, to
   the draft `proposal`, or begin one with them that has the id `command`. A draft
   takes in what changed in the Memory unless that conflicts with it. Repeating a
   call finds what it did. `fence!` is as for `accept!`."
  [service memory actor {:keys [command proposal basis files title message room]} fence!]
  (call service memory {:create? true :space :review}
    (fn [{:keys [conn] :as repository}]
      (let [prior (if proposal (find! repository proposal) (proposal-at repository command))]
        (if (and prior (not proposal))
          (assoc (summary prior) :event :current)
          (let [_ (check (or (nil? prior) (draft? prior)) :decided)
                basis (parse-uuid basis)
                old (some-> prior tip)
                branch (if prior (:simmis.proposal/branch prior) (free-branch conn (str "edits/" (files/slug title))))
                given (when-not prior {:id (parse-uuid command) :title title :room room :status :draft})]
            (or (with-commit! repository (if prior (commit-of conn old) (repo/commit-by-id conn basis))
                  (when prior (:geschichte.commit/id (main conn))) files
                  {:message message :author (files/author conn actor) :basis basis}
                  (fn [commit] (fence! #(record-version! repository actor branch old commit given))))
                (do (check prior :invalid)
                    (assoc (summary prior) :event :current)))))))))

;; The Memory with a proposal in it. The same pages, tables and forms read and
;; write it, on a private fork that nobody publishes.

(def ^:private max-views "Kept for each repository." 12)

(defn- view-key [{:keys [live]} proposal]
  ;; Actions can depend on the day.
  [(tip proposal) (files/state live) (when (seq (steps proposal)) (str (LocalDate/now ZoneOffset/UTC)))])

(defn- overtaken
  "The actions of a proposal that would not do the same on the Memory as it is at
   `from`, each with the `:problem`, its `:says` and the `:revision` that undoes it. Files alone cannot
   tell: two loans of one tool are two files. Each action is run again after what
   the proposal has before it. That is remembered, as it depends only on the two.
   One that was taken out again does not count."
  [{:keys [conn objects tried]} proposal from]
  (when-let [steps (seq (steps proposal))]
    (let [id-of #(:geschichte.commit/id (commit-of conn %))
          before (fn [{:keys [oid]}] (:geschichte.commit/git-oid (first (:geschichte.commit/parents (commit-of conn oid)))))
          changed (fn [a b] (exchange/changed-paths conn (id-of a) (id-of b)))
          there? (fn [{:keys [oid] :as step}]
                   (some (set (changed (before step) oid)) (changed (before step) (tip proposal))))
          main (some->> (files/head from) parse-uuid (oid-of conn))
          today (str (LocalDate/now ZoneOffset/UTC))
          ;; It ran on all that the Memory has.
          same? (fn [{:keys [oid] :as step}]
                  (and main (= today (:today step)) (reachable/ancestor? objects main oid)))
          steps (remove same? (filter there? steps))
          key-of (fn [{:keys [oid]}] [oid (files/state from) today])
          known @tried
          tried-again (fn [step]
                        (let [start (before step)]
                          (checkout/with-workspace! from
                            (fn [child]
                              (try
                                (when-not (and main (reachable/ancestor? objects start main))
                                  (exchange/stage-incoming! child {:oid start :source objects :haves (keep identity [main])}
                                                            {:max-objects max-objects :author "simmis" :message "Try an action again"}))
                                (actions/again child step)
                                (catch clojure.lang.ExceptionInfo e
                                  (when-not (:reason (ex-data e)) (throw e))
                                  {:problem "What the draft has before it does not fit the Memory."}))))))
          found (into {} (comp (remove #(contains? known (key-of %))) (map (juxt key-of tried-again))) steps)
          results (merge known found)]
      (swap! tried #(into (if (< (count %) 256) % {}) (remove (comp :slow? val)) found))
      (not-empty (vec (for [{:keys [oid says] :as step} steps :let [wrong (results (key-of step))] :when wrong]
                        (assoc wrong :says (hidden/mask @conn says) :revision (str (id-of oid)))))))))

(defn- view-before
  "The last view, if the proposal only got more commits since and it had nothing
   to merge. Then there is far less to do than from the Memory."
  [{:keys [conn objects] :as repository} proposal {[oid memory] :key :keys [revision error] :as known}]
  (when (and known (not error) (= memory (second (view-key repository proposal)))
             (= revision (some-> (commit-of conn oid) :geschichte.commit/id str))
             (reachable/ancestor? objects oid (tip proposal)))
    {:from (atom (:db known)) :haves [oid]}))

(defn- snapshot [live child]
  ;; A stored commit does not know where its store is.
  (assoc (d/commit-as-db @live (d/commit-id @child)) :config (:config @live)))

(defn- viewed!
  "What the Memory would be with a proposal: the `:db`, its `:revision`, the
   `:paths` where both changed the same lines, which are as in the proposal, and
   the `:steps` that are `overtaken`. Kept until either side moves. What is wrong with it is the `:error`."
  [{:keys [live objects views] :as repository} proposal]
  (let [id (:simmis.proposal/id proposal) k (view-key repository proposal) known (get @views id)]
    (if (= k (:key known))
      known
      (let [attempt (fn [f]
                      (try (f)
                           (catch Exception e
                             (when-not (:reason (ex-data e)) (log/error ::view-failed "A proposal cannot be shown" {:error (ex-message e)}))
                             {:error (merge {:reason :unavailable} (select-keys (ex-data e) [:reason :path]))})))
            make (fn [{:keys [from haves]}]
                   (attempt
                    #(checkout/with-workspace! from
                       (fn [child]
                         (let [made (exchange/stage-incoming! child {:oid (tip proposal) :source objects :haves haves}
                                                              {:max-objects max-objects :author "simmis"
                                                               :message "Take in what changed in the Memory"})]
                           (assoc made :db (snapshot live child)))))))
            made (some-> (view-before repository proposal known) make)
            ;; A record that a draft takes back was never in the Memory, though in the last view.
            made (if (and made (not (:error made))) made (make {:from live :haves (keep identity [(main-oid repository)])}))
            made (if (:error made) made (attempt #(assoc made :steps (overtaken repository proposal live))))]
        (get (swap! views #(assoc (if (or (% id) (< (count %) max-views)) % {}) id (assoc made :key k))) id)))))

(defn view
  "Return a prepared view only while the proposal and Memory still match it.
   Never wait for the repository lock. An older view can still help viewed!
   prepare the next one, but cannot be shown."
  [service memory id]
  (when-let [repository (some->> (space-of service memory id) (opened service memory))]
    (let [cached (get @(:views repository) (parse-uuid id))]
      (when (and cached (= (:key cached) (view-key repository (find! repository id))))
        cached))))

(defn view!
  "Bring `view` up to date."
  [service memory id]
  (call service memory {:space (space-of service memory id)}
    (fn [repository] (viewed! repository (find! repository id)))))

(defn- keep-view!
  "Make the fork `child`, in which somebody just made the commit `oid`, the view of
   the proposal that got it, unless the Memory was at another `state` when it was forked."
  [{:keys [conn live views] :as repository} child id oid state]
  (let [proposal (find! repository id) k (view-key repository proposal)
        ;; The repository names what it receives after its OID, as in every other view.
        revision (:geschichte.commit/id (commit-of conn oid))]
    (when (= [oid state] (subvec k 0 2))
      (d/transact child [[:db/add [:geschichte.commit/id (:geschichte.commit/id (main child))] :geschichte.commit/id revision]
                         {:kg/cut (str revision)}])
      (swap! views assoc (:simmis.proposal/id proposal)
             {:key k :db (snapshot live child) :revision (str revision) :steps (overtaken repository proposal live)}))))

(defn- version-of-command [conn command]
  (d/q '[:find ?v . :in $ ?c :where [?v :simmis.version/command ?c]] @conn (parse-uuid command)))

(defn made?
  "Whether `actor` made a version of a proposal with this command. Never waits."
  [service memory actor command]
  (boolean (some (fn [space]
                   (when-let [{:keys [conn]} (opened service memory space)]
                     (when-let [v (version-of-command conn command)]
                       (= actor (:simmis.version/by (d/entity @conn v))))))
                 (keys spaces))))

(defn change!
  "Change files in a proposal as one changes them in the Memory. `write!` gets a
   private fork that is at the revision `basis`: that of its `view`, or without a
   `proposal` that of the Memory. The files that it changes become the next
   version. With `:keep?` from `write!`, that settles where both changed the same
   lines: it stays as the view has it. Without a proposal, or if it is not `own?`,
   they begin a draft that has the id `command` and builds on it. `write!` returns
   `:reply`, as `:title` what to call the draft, and as `:step` the action that it ran. Repeating a command finds what it did. `fence!` is as for
   `accept!`. Returns a summary with the `:revision` that has the change."
  [service memory actor {:keys [command proposal own? basis room]} write! fence!]
  (call service memory {:create? true :space (if proposal (space-of service memory proposal) :review)}
    (fn [{:keys [conn live] :as repository}]
      (let [found (fn [id]
                    (let [row (find! repository id)]
                      (viewed! repository row)
                      (assoc (summary row) :revision (str (:geschichte.commit/id (commit-of conn (tip row)))))))]
        (if-let [version (version-of-command conn command)]
          (do (check (= actor (:simmis.version/by (d/entity @conn version))) :conflict)
              (found (str (d/q '[:find ?id . :in $ ?v :where [?p :simmis.proposal/versions ?v] [?p :simmis.proposal/id ?id]] @conn version))))
          (let [prior (some->> proposal (find! repository))
                _ (check (or (nil? prior) (pending? prior)) :decided)
                {:keys [db revision paths error] [_ state] :key} (if prior (viewed! repository prior) {:db @live :revision (files/head live)})
                _ (check (nil? error) (:reason error) error)
                _ (check (= basis revision) :stale)
                next? (and prior own?)
                from (if prior (commit-of conn (tip prior)) (main conn))
                old (when next? (tip prior))
                made (checkout/with-workspace! (atom db)
                       (fn [child]
                         (let [before (main child)
                               {:keys [title keep? step]} (write! child)
                               after (main child)
                               files (exchange/difference child (:geschichte.commit/id before) (:geschichte.commit/id after))
                               _ (check (if keep? (seq paths) (seq files)) :invalid)
                               branch (if next? (:simmis.proposal/branch prior) (free-branch conn (str "edits/" (files/slug title))))
                               given (cond-> {:command (parse-uuid command) :step step}
                                       (not next?) (assoc :id (parse-uuid command) :title title :room room :status :draft
                                                          ;; The title says it, and the commit has what a program needs.
                                                          :text (when step "")
                                                          :parent (:simmis.proposal/id prior)))
                               record! (fn [commit] (fence! #(record-version! repository actor branch old commit given)))
                               message (:geschichte.commit/message (repo/commit-by-id child (:geschichte.commit/id after)))]
                           ;; The view is the last version and nothing else. Then the commit that `write!` made is the next.
                           (if (and prior (not keep?) (= revision (str (:geschichte.commit/id from)))
                                    (= [revision] (map (comp str :geschichte.commit/id) (:geschichte.commit/parents after))))
                             (with-objects! repository child (:geschichte.commit/id after) [(tip prior)]
                               (fn [{:keys [oid] :as commit}]
                                 (let [made (record! (merge commit {:own oid}
                                                             (version-files child (:geschichte.commit/id after) (vec (sort (keys files))))))]
                                   (keep-view! repository child (:id made) oid state)
                                   made)))
                             (with-commit! repository from (when prior (:geschichte.commit/id (main conn))) files
                               {:message message :author (files/author conn actor) :lenient? true :settled (when keep? paths)}
                               record!)))))]
            (check made :invalid)
            (check-submission! repository made)
            (found (:id made))))))))

(defn open-draft!
  "Propose a draft, with a new `title` if there is one: ask those who decide, and
   run the checks that the Memory requires. `fence!` is as for `accept!`."
  [service memory id oid title fence!]
  (call service memory {:space (space-of service memory id)}
    (fn [{:keys [conn] :as repository}]
      (let [proposal (find! repository id)]
        (check (= oid (tip proposal)) :stale)
        (if (and (open? proposal) (:simmis.proposal/drafted proposal))
          (summary proposal)
          (do (check (draft? proposal) :decided)
              (fence! #(d/transact conn [(present {:simmis.proposal/id (parse-uuid id) :simmis.proposal/status :open
                                                   :simmis.proposal/opened (java.util.Date.)
                                                   :simmis.proposal/title (some-> title str/trim not-empty (shorten 200))
                                                   :simmis.proposal/drafted (long (count (versions proposal)))})]))
              (check-submission! repository (summary (find! repository id)))))))))

(defn- contains-work?
  "Whether the last text of one of the `paths` can have come from `other`, whose
   commit neither the Memory nor the commit `oid` has."
  [{:keys [conn]} oid paths other]
  (when-let [id (:geschichte.commit/id (commit-of conn (:oid other)))]
    (let [base #(some->> % :geschichte.commit/id (merge/merge-base conn id))
          shared (base (main conn))]
      (when-not (or (= id shared) (= id (some->> oid (commit-of conn) base)))
        (boolean (some (set (exchange/changed-paths conn shared id)) paths))))))

(defn propose!
  "Commit `files`, bytes or nil by path, to a branch of the review repository.
   They are changes to the commit `from`: `{:revision id}` of the Memory, or
   `{:oid oid}` of a proposal, there with `:onto` the revision of the Memory that
   they were made on. With `:proposal`, they are its next version as
   long as `from` is still its last one. A draft that has moved on takes them in.
   If that conflicts, if it was decided, or if somebody pushed to a proposal
   meanwhile, they become a proposal of their own, so that nothing is lost.
   What comes from a draft stays a draft, since only a person proposes that.
   `:others` are the `:proposal` and `:oid` of what the same workspace made for
   other people before, the last one first. Where the files contain some of that,
   they build on it.
   `:branch` names a new branch. `actor` proposes it, by the `:agent` with this
   handle if there is one. `:ran` are programs that ran for it, see `checks`.
   `settle!` takes more. Repeating a call with the same
   `:id` finds the proposal it made. Returns a summary with the `:event` and, as `:own`, the commit
   before it was merged, or nil if the files change nothing."
  [service memory actor {:keys [id from proposal others branch files message author] :as given}]
  (check (<= 1 (count files) exchange/max-changed-files) :limit)
  (call service memory {:create? true :space :review}
    (fn [{:keys [conn] :as repository}]
     (if-let [made (some->> id (proposal-at repository))]
      (assoc (summary made) :event :current)
      (let [below (some #(when (contains-work? repository (:oid from) (keys files) %) %) others)
            given (cond-> given
                    (some-> below :proposal (->> (proposal-at repository)) pending?)
                    (assoc :parent (parse-uuid (:proposal below))))
            proposal (when-not below proposal)
            {:keys [oid revision onto]} (if below {:oid (:oid below) :onto (or (:onto from) (:revision from))} from)
            start (cond oid (commit-of conn oid)
                        (not= "empty" revision) (repo/commit-by-id conn (parse-uuid revision)))
            _ (check (or start (= "empty" revision)) :missing)
            prior (some->> proposal (proposal-at repository))
            continue? (and prior (pending? prior) (= oid (tip prior)))
            private? (some-> (or prior (proposal-at repository (:parent given))) unproposed?)
            commit! (fn [prior into]
                      (let [branch (if prior (:simmis.proposal/branch prior) (free-branch conn branch))]
                        (with-commit! repository start (when-not (= "empty" onto) (some-> onto parse-uuid))
                          files {:message message :author author :into into}
                          #(record-version! repository actor branch (some-> prior tip)
                                            % (cond-> given prior (dissoc :title :text) private? (assoc :status :draft))))))]
        (when-let [made (if (and prior (draft? prior) (not continue?))
                          (try (commit! prior (commit-of conn (tip prior)))
                               (catch clojure.lang.ExceptionInfo e
                                 (when-not (= :conflict (:reason (ex-data e))) (throw e))
                                 (commit! nil nil)))
                          (commit! (when continue? prior) nil))]
          (check-submission! repository made)))))))

(defn pushed!
  "Record what a push did to the branches of `repository`, which `call` gave to
   whoever serves the push. Returns for each branch its name, the `:event`, the
   proposal's `:id` and, if it has a new version, whether that can be merged."
  [repository actor updates push-options]
  (vec (for [{:keys [ref new]} updates :when (str/starts-with? ref "refs/heads/")
             :let [branch (subs ref 11)
                   {:keys [id event] :as made} (settle! repository branch new actor (options push-options))]]
         (cond-> {:branch branch :event (or event :unchanged)}
           id (merge (summary (find! repository (str id))) made {:id (str id)})
           (#{:opened :updated} event) (assoc :merge (record-checks! repository id (:geschichte.commit/id (main (:conn repository)))
                                                                :trial (trial repository new)))))))

(defn copy-files!
  "Copy the difference from revision to the proposal tip while its store is open."
  [service memory id oid revision write!]
  (call service memory {:space (space-of service memory id)}
    (fn [{:keys [conn]}]
      (exchange/copy-difference! conn (when-not (= "empty" revision) (parse-uuid revision))
                                 (:geschichte.commit/id (commit-of conn oid)) write!))))

(defn author?
  "Whether `actor` opened the last proposal from this branch, or nobody did."
  [{:keys [conn]} branch actor]
  (let [proposal (last (proposals-of @conn branch))]
    (or (nil? proposal) (= actor (:simmis.proposal/author proposal)))))

(defn close!
  "Reject an open proposal or withdraw it, or discard a draft. Its commits stay for reading.
   `fence!` is as for `accept!`."
  [service memory actor id oid status fence!]
  (call service memory {:space (space-of service memory id)}
    (fn [{:keys [conn] :as repository}]
      (let [proposal (find! repository id)]
        (if (and (= status (:simmis.proposal/status proposal)) (= actor (:simmis.proposal/decided-by proposal)))
          (summary proposal)
          (do (check (or (not (draft? proposal)) (= :discarded status)) :draft)
              (check (and (pending? proposal) (or (draft? proposal) (not= :discarded status))) :decided)
              (check (= oid (tip proposal)) :stale)
              (fence! #(d/transact conn [{:simmis.proposal/id (parse-uuid id) :simmis.proposal/status status
                                          :simmis.proposal/decided-by actor :simmis.proposal/decided (java.util.Date.)}]))
              (summary (find! repository id))))))))

(def ^:private attempts "How often to start over when somebody else changes the Memory meanwhile." 5)

(defn- accepted! "Refuse unless a yes decides it now." [subject]
  (when-let [reason (decision/refusal subject)] (check false reason)))

(defn accept!
  "Merge the reviewed version `oid` of a proposal into the Memory. The merge is
   made aside. `fence!` gets a function that publishes it and calls that, if the
   actor may still do this, once for each attempt."
  [service memory actor id oid message fence!]
  (call service memory {:space (space-of service memory id)}
    (fn [{:keys [objects live] :as repository}]
      (loop [attempt 1]
        (let [proposal (find! repository id)]
          (if (and (= :accepted (:simmis.proposal/status proposal)) (= oid (tip proposal)))
            (do (check (= actor (:simmis.proposal/decided-by proposal)) :decided)
                (summary proposal))
            (let [subject {:status (:simmis.proposal/status proposal) :seen oid :tip (tip proposal)
                           :parent (some-> (waiting-for repository proposal) summary)
                           ;; Whose yes this is, `fence!` checks when it counts.
                           :agrees? true}
                  _ (accepted! subject)
                  incoming {:oid oid :source objects :haves (keep identity [(main-oid repository)])}
                  published?
                  (checkout/with-workspace! live
                    (fn [child]
                      (let [checkpoint (d/commit-id @child)
                            key (merge-key oid child (:checker repository))
                            before (:geschichte.commit/id (main child))
                            subject (assoc subject :steps (overtaken repository proposal (atom @child)))
                            _ (accepted! subject)
                            revision (exchange/merge-incoming!
                                      child incoming {:max-objects max-objects :commit? true :message message
                                                      :author (files/author live actor)
                                                      :receipt (fn [revision]
                                                                 [{:file-save/id (parse-uuid id) :file-save/actor actor
                                                                   :file-save/revision revision :file-save/published revision
                                                                   :file-save/digest (hasch/uuid [::accepted id oid])}])})]
                        ;; The trial is feedback only. Test this exact candidate on
                        ;; every retry, outside the publication fence.
                        (let [result (if revision (checked-merge child before revision (:checker repository)) {:state :merged})]
                          (when (some #(= :machine (:runner %)) (:results result))
                            (remember! (:merges repository) key result))
                          (record-checks! repository id before :accept result)
                          (accepted! (assoc subject :merge result :final? true)))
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
