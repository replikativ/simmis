(ns is.simm.desktop.git-exchange
  "Exchange one branch. Fetch into an unrelated database, copy only reachable
   objects into a disposable Memory fork, and publish only at the host fence."
  (:require [clojure.java.io :as io]
            [datahike.api :as d]
            [geschichte.content :as content]
            [geschichte.git.budget :as budget]
            [geschichte.git.checkout :as checkout]
            [geschichte.git.http :as http]
            [geschichte.git.ls-refs :as refs]
            [geschichte.git.pack-write :as pack]
            [geschichte.git.push :as push]
            [geschichte.git.reachable :as reachable]
            [geschichte.git.receive-pack :as wire]
            [geschichte.git.receive-pack-server :as receive]
            [geschichte.git.store :as store]
            [geschichte.git.transfer :as transfer]
            [geschichte.merge :as merge]
            [geschichte.merge.core :as trees]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.search-index :as search]
            [is.simm.desktop.typed :as typed]
            [is.simm.schema.managed :as managed])
  (:import [java.io ByteArrayOutputStream]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- check
  ([ok reason] (check ok reason nil))
  ([ok reason data] (when-not ok (throw (ex-info (name reason) (assoc data :reason reason))))))

(defn pack-limit [setting]
  (let [mib (if setting (parse-long setting) 512)]
    (when-not (and (pos-int? mib) (<= mib (quot Long/MAX_VALUE (* 4 1024 1024))))
      (throw (ex-info "SIMMIS_GIT_PACK_MIB must be a positive whole number of MiB" {:reason :invalid})))
    (* mib 1024 1024)))

(def max-pack "Network ingress per pack. Local transfers have already been admitted."
  (pack-limit (System/getenv "SIMMIS_GIT_PACK_MIB")))

(def max-changed-files "One exchange or proposal changes at most as many." 5000)

(def ^:private cache-bytes (* 16 1024 1024))

(defn open-objects
  "Every Memory can keep both a shared and a private repository open.
   Budget their pack chunks and decoded objects separately, per store."
  [conn]
  (store/open conn {:limits {:chunk-bytes cache-bytes :resolved-bytes cache-bytes}}))

(defn- missing [{:keys [source oid haves]} max-objects]
  (let [{:keys [oids] :as result} (reachable/missing source [oid] (vec haves))]
    ;; Count all objects, including blobs shared without a pack.
    (check (<= (count oids) max-objects) :limit)
    result))

(defn write-pack!
  "Write just the reachable difference while both stores are open. The writer
   copies compressed ranges directly, including thin deltas against haves."
  [{:keys [source] :as incoming} max-objects out]
  (let [{:keys [oids known?]} (missing incoming max-objects)]
    (pack/write! source oids out {:known known?})))

(defn transfer!
  "Copy the reachable difference, sharing large files within the same store.
   Ref checks and publication still belong to receive/update-refs!."
  [destination {:keys [source] :as incoming} max-objects]
  (let [{:keys [oids known?]} (missing incoming max-objects)]
    (transfer/copy! destination source oids
                    {:known known? :max-pack-objects max-objects :delta-cache-bytes cache-bytes})))

(defn- outbound-pack
  "The configured remote push API requires bytes. Enforce its own smaller
   transport budget even at preview, independently of the ingress setting."
  [incoming maximum]
  (let [out (proxy [ByteArrayOutputStream] []
              (write
                ([x] (check (<= (+ (.size this) (if (bytes? x) (alength ^bytes x) 1)) maximum) :limit)
                     (proxy-super write x))
                ([buf off len] (check (<= (+ (.size this) len) maximum) :limit)
                               (proxy-super write buf off len))))]
    (write-pack! incoming 20000 out)
    (.toByteArray out)))

(defn scratch-root
  "Keep temporary Git data beside the file store, off a possible RAM-backed /tmp."
  [conn]
  (if-let [path (get-in @conn [:config :store :path])]
    (.getParent (.toAbsolutePath (.toPath (io/file path))))
    (.toPath (io/file (System/getProperty "java.io.tmpdir")))))

(defn- with-fetch [child {:keys [send url ref last-tip]} op use!]
  (let [dir (Files/createTempDirectory (scratch-root child) ".simmis-fetch-" (make-array FileAttribute 0))
        cfg {:store {:backend :file :path (str (.resolve dir "objects")) :id (random-uuid)}
             :schema-flexibility :write :keep-history? true :commit-graph? true}]
    (try
      (d/create-database cfg)
      (let [conn (d/connect cfg)]
        (try
          (repo/init! conn)
          (let [result (http/fetch! send conn "origin" url
                         {:prefixes [ref] :exact-ref ref :haves [] :import-budget op})
                oid (get-in result [:refs 0 :oid])]
            (check (push/oid? oid) :missing)
            (with-open [objects (open-objects conn)]
              (reachable/require-connected! objects [oid] #{})
              (when last-tip
                (check (reachable/ancestor? objects last-tip oid) :rewritten))
              (use! {:oid oid :source objects
                     :ref (if (= "HEAD" ref) (get-in result [:refs 0 :attributes :symref-target]) ref)})))
          (finally (d/release conn))))
      (finally
        (try (d/delete-database cfg)
             (finally (run! io/delete-file (reverse (file-seq (.toFile dir))))))))))

(defn- plan
  "How to merge `theirs` into `ours`. Without a common commit, as when a Memory
   got its first file while somebody proposed another one, or for a project from
   elsewhere, both keep all their files."
  [child base ours theirs]
  (if base
    (merge/plan child ours theirs)
    (let [views (map #(repo/source-view child %) [ours theirs])
          {:keys [clean? tree] :as merged} (trees/plan-trees nil ours theirs {} (:tree (first views)) (:tree (second views)))]
      (when clean?
        (repo/ensure-tree-content! child tree (fn [path {:keys [content]}]
                                                (some #(when (= content (get-in % [:tree path :content])) (:db %)) views))))
      merged)))

(defn- combined
  "The text of a file with what both sides did to it, which `combine` makes of the
   three texts, or `:conflict` if it cannot. Nil if one side has it so."
  [child commits path combine]
  (let [views (map #(if % (repo/source-view child %) {:tree {}}) commits)
        entries (map (comp :content #(get % path) :tree) views)]
    (when (and (apply distinct? entries) (every? some? (rest entries)))
      (let [read-it (fn [{:keys [db]} content] (when content (files/decode (content/read-by-id (atom db) content))))]
        (or (try (apply combine (map read-it views entries)) (catch clojure.lang.ExceptionInfo _)) :conflict)))))

(defn- merged-schema [& texts]
  (some-> (apply managed/merged (map #(some-> % managed/submitted-definition) texts)) managed/source-text))

(defn merge!
  "Merge the commit `theirs` into the branch of `child`. `:commit?` makes a merge
   commit also where main could move to `theirs` itself. The files `:paths` become
   those of the `:side`, `:ours` or `:theirs`, whatever the other did to them."
  [child theirs {:keys [message author commit? side paths]}]
  (let [ours (:geschichte.commit/id (repo/head-commit child))
        base (merge/merge-base child ours theirs)]
    (when-not (= base theirs)
      (if (and (= base ours) (not commit?))
        (repo/fast-forward! child theirs)
        (let [{:keys [conflicts] :as plan} (plan child base ours theirs)
              conflicts (apply dissoc conflicts paths)
              texts (into {} (for [[path combine]
                                   (cond-> []
                                     ;; Lines that merge can still contradict each other.
                                     (not (some #{managed/path} paths)) (conj [managed/path merged-schema])
                                     (contains? conflicts large/attributes-path) (conj [large/attributes-path large/merged-attributes]))
                                   :let [text (combined child [base ours theirs] path combine)] :when text]
                               [path text]))
              open (into (apply dissoc conflicts (keys texts)) (filter (comp #{:conflict} val)) texts)]
          (check (empty? open) :conflict {:paths (vec (sort (keys open)))})
          (check (not-any? :moved (:open (repo/prepare-merge! child plan {:message message :keep-conflicts? true}))) :conflict)
          (when (seq paths)
            (repo/restore-paths! child paths {:source (case side :ours ours :theirs theirs) :staged? true :worktree? true}))
          (doseq [[path text] texts]
            (repo/write! child path (.getBytes ^String text "UTF-8"))
            (repo/stage! child [path]))
          (repo/commit! child {:message message :author author}))))))

(defn- receive!
  "Bring in the received commits and call `merge-with!` with the id of the last of
   them, unless `child` is empty. Returns that id."
  [child {:keys [oid] :as incoming} {:keys [max-objects] :or {max-objects 20000}} merge-with!]
  (let [empty? (= "empty" (files/head child))
        branch (str "incoming-" (random-uuid))
        ref (if empty? repo/default-branch (str "refs/heads/" branch))
        update {:ref ref :old nil :new oid}]
    (with-open [objects (open-objects child)]
      ;; A push knows main through the review store. A private checkout can
      ;; still have only its Memory form. Project main before scanning a thin
      ;; pack, just as receive/update-refs! does before reading a network pack.
      (when (seq (:haves incoming))
        (refs/served-refs objects #{repo/default-branch}))
      (transfer! objects incoming max-objects)
      (let [result (receive/update-refs! objects [update]
                     {:authorize #(= update (select-keys % [:ref :old :new]))})]
        (check (= [update] (:updates result)) :invalid)))
    (let [theirs (get (repo/refs child) ref)]
      (when-not empty?
        (merge-with! theirs)
        (repo/delete-branch! child branch {:force? true}))
      theirs)))

(defn- at
  "The files of a commit, for `raw`. Nil has none. Finding a commit takes much
   longer than reading a file, so do it once for all of them."
  [conn commit]
  (if commit (hidden/source-view conn commit) {:tree {}}))

(defn- raw [{:keys [db]} {:keys [content]}]
  (when content (content/read-by-id (atom db) content)))

(defn- changed
  "The paths that differ between two trees, with their entries."
  [before after]
  (into [] (comp (map (fn [path] [path (before path) (after path)]))
                 (remove (fn [[_ a b]] (= a b))))
        (into (sorted-set) (concat (keys before) (keys after)))))

(defn changed-paths [conn before after]
  (mapv first (changed (:tree (at conn before)) (:tree (at conn after)))))

(defn difference
  "The files changed from before to after, as bytes by path or nil for a
   removal. The two commits can belong to different snapshots."
  ([conn before after] (difference conn before conn after))
  ([base before child after]
   (let [new (at child after)]
     (into {} (map (fn [[path _ entry]] [path (raw new entry)]))
           (changed (:tree (at base before)) (:tree new))))))

(def ^:private seed-bytes (* 16 1024 1024))

(defn copy-difference!
  "Apply changes to a disposable Run in batches. Drop deleted paths first so
   a file can become a folder or vice versa. Never publish intermediate heads."
  [conn before after write!]
  (let [new (at conn after)
        rows (changed (:tree (at conn before)) (:tree new))
        deleted (into {} (keep (fn [[path _ entry]] (when-not entry [path nil]))) rows)]
    (when (seq deleted) (write! deleted))
    (loop [[[path _ entry :as row] & more :as remaining] rows batch {} size 0]
      (cond
        (nil? row) (when (seq batch) (write! batch))
        (nil? entry) (recur more batch size)
        (and (seq batch) (> (+ size (or (:size entry) seed-bytes)) seed-bytes))
        (do (write! batch) (recur remaining {} 0))
        :else (let [bytes (raw new entry)]
                (recur more (assoc batch path bytes) (+ size (alength ^bytes bytes))))))))

(def ^:private max-compared "Bytes on both sides." (* 16 1024 1024))

(defn changes
  "What `after`, by default the head, changes since the commit `base`: per path
   the kind of change and, where both sides are text, the texts, up to
   `:max-text` bytes. Without `:strict?`, texts beyond the limits are left out
   instead of refused. `:only` names the one path to look at."
  [child base & [{:keys [after strict? only max-text] :or {strict? true max-text (* 2 1024 1024)}}]]
  (let [old (at child base)
        new (at child (or after (:geschichte.commit/id (repo/head-commit child))))
        rows (cond->> (changed (:tree old) (:tree new))
               only (filterv #(= only (first %))))
        size #(or (:size %) 0)
        text? (fn [[path a b]] (and (not (files/binary? path))
                                    (every? #(<= (size %) files/max-text-bytes) [a b])))
        _ (check (<= (count rows) (if strict? 500 max-changed-files)) :limit)
        texts (loop [[row & more] rows left max-text result #{}]
                (if row
                  (let [[path a b] row n (if (text? row) (+ (size a) (size b)) 0)]
                    (check (or (not strict?) (<= n left)) :limit)
                    (if (and (text? row) (<= n left))
                      (recur more (- left n) (conj result path))
                      (recur more left result)))
                  result))]
    (mapv (fn [[path a b]]
            (cond-> {:path path :change (cond (nil? b) :removed (nil? a) :added :else :modified) :size (:size b)}
              (texts path)
              (merge (let [found {:before (files/decode (raw old a)) :after (files/decode (raw new b))}]
                       ;; Bytes on either side leave nothing to compare.
                       (when (and (= (some? (:before found)) (some? a)) (= (some? (:after found)) (some? b)))
                         found)))
              (and (not strict?) (office/office? path) (or only (<= (count rows) 8)))
              (merge (office/compare-files path (raw old a) (raw new b)))))
          rows)))

(defn compared
  "What the commit `after` changes since `before`, as functions, sections, cells
   and so on, see `meaning/compare-files`. `:more?` if it is too much to read all."
  [conn before after]
  (let [old (at conn before)
        new (at conn after)
        rows (remove (fn [[_ a b]] (some #(< files/max-bytes (or (:size %) 0)) [a b])) (changed (:tree old) (:tree new)))
        sized (reductions (fn [[total] [_ a b :as row]] [(+ total (or (:size a) 0) (or (:size b) 0)) row]) [0 nil] rows)
        fits (map second (rest (take-while #(<= (first %) max-compared) sized)))]
    {:files (meaning/compare-files (meaning/readers (repo/source-view conn after))
                                   (map (fn [[path a b]] [path (raw old a) (raw new b)]) fits))
     :more? (not= (count fits) (count rows))}))

(defn both-files
  "The files of the commits `before`, nil for none, and `after` for `meaning/findings`.
   They can be read after `conn` has moved on."
  [conn before after]
  (mapv (fn [commit]
          (let [{:keys [tree] :as view} (at conn commit)]
            {:files (into {} (comp (filter (comp #{33188 33261} :mode val)) (map (fn [[path {:keys [content]}]] [path (str content)]))) tree)
             :executable (into #{} (keep (fn [[path {:keys [mode]}]] (when (= 33261 mode) path))) tree)
             :read #(raw view (tree %))}))
        [before after]))

(defn- incoming-facts
  "Check every file that the merge `revision` changes in main, `base`, as a
   user's edit would be. Returns the facts that links, search and records need
   in the Memory `db`. The files `kept` are as in `theirs` in any case."
  [child db base theirs revision & [kept]]
  (let [old (at child base)
        new (at child revision)
        other (if (= theirs revision) new (at child theirs))
        rows (changed (:tree old) (:tree new))
        _ (check (<= (count rows) max-changed-files) :limit)
        docs (into {}
                   (keep (fn [[path was {:keys [mode content] :as entry}]]
                           (try
                             (let [bytes (when content
                                           (check (#{33188 33261} mode) :special)
                                           (raw new entry))
                                   text (files/decode bytes)
                                   before (when (and was (.startsWith ^String path "Entities/")) (files/decode (raw old was)))]
                               (files/check-path! path)
                               (when bytes (files/binary-bytes path bytes))
                               (typed/check-kind! path before text (some? bytes))
                               (check (or (= content (:content (get (:tree other) path))) (not (typed/whole? path)) (some #{path} kept)
                                          ;; `merge!` knows what a schema is.
                                          (= managed/path path))
                                      :conflict {:paths [path]})
                               (when-not (files/binary? path) [path {:after text :content content}]))
                             (catch clojure.lang.ExceptionInfo e
                               (throw (ex-info (ex-message e) (assoc (ex-data e) :path path) e))))))
                   rows)
        records (typed/changes db docs (:tree new))]
    (concat records
            (kg/changes db (update-vals docs (juxt :after :content)))
            (search/changes db (update-vals docs :after)))))

(defn- take-over!
  "Commit the files `paths` as they are in the commit `theirs`."
  [child theirs paths options]
  (let [{:keys [tree] :as view} (at child theirs)]
    (repo/commit-files! child (into {} (map (fn [path] [path (raw view (tree path))])) paths)
                        (assoc options :discard-changes? true))))

(defn stage-incoming!
  "Make `child`, a private fork of a Memory, what the Memory would be with the
   received commits. Where both changed the same lines, it has the files of the
   commits, and `:paths` names them. This is for reading, never for publishing."
  [child incoming merging]
  (let [db @child
        before (:geschichte.commit/id (repo/head-commit child))
        kept (volatile! nil)
        theirs (receive! child incoming merging
                         (fn [theirs]
                           (try (merge! child theirs merging)
                                (catch clojure.lang.ExceptionInfo e
                                  (let [{:keys [reason paths]} (ex-data e)]
                                    (when-not (and (= :conflict reason) (seq paths)) (throw e))
                                    (vreset! kept paths)
                                    (merge! child theirs (assoc merging :side :theirs :paths paths)))))))
        head #(:geschichte.commit/id (repo/head-commit child))
        ;; No lines of both make one record either.
        facts (loop []
                (when-not (= before (head))
                  (let [{:keys [paths facts]}
                        (try {:facts (vec (incoming-facts child db before theirs (head) @kept))}
                             (catch clojure.lang.ExceptionInfo e
                               (if (= :conflict (:reason (ex-data e))) (select-keys (ex-data e) [:paths]) (throw e))))]
                    (if paths
                      (do (take-over! child theirs paths (select-keys merging [:message :author]))
                          (vswap! kept #(vec (sort (into (set %) paths))))
                          (recur))
                      facts))))]
    (when facts
      (meaning/index! child)
      (d/transact child (into [{:kg/cut (str (head))}] facts)))
    {:revision (str (or (head) "empty")) :paths @kept}))

(defn merge-incoming!
  "Merge received commits into the main branch of `child`, a private fork of a
   Memory, and bring its links, records and search up to date. `:receipt` makes
   transaction data to keep with that from the revision. Nil if it has them all."
  [child incoming {:keys [receipt] :as merging}]
  (let [db @child
        before (:geschichte.commit/id (repo/head-commit child))
        theirs (receive! child incoming merging #(merge! child % merging))
        revision (:geschichte.commit/id (repo/head-commit child))]
    (when-not (= before revision)
      (let [facts (vec (incoming-facts child db before theirs revision))]
        (meaning/index! child)
        (d/transact child (-> [{:kg/cut (str revision)}] (into facts) (into (when receipt (receipt revision)))))
        revision))))

(defn try-incoming!
  "The trial merge revision of `theirs`, which `child` already has, after checking
   the files against the Memory `db`. Leaves out what cannot fail. Nil if main
   has it. `child` is a private fork."
  [child db theirs merging]
  (let [before (:geschichte.commit/id (repo/head-commit child))]
    (when (or (nil? before) (merge! child theirs merging))
      (let [revision (if before (:geschichte.commit/id (repo/head-commit child)) theirs)]
        (run! identity (incoming-facts child db before theirs revision))
        revision))))

(defn prepare-incoming! [child incoming merging]
  (let [before (:geschichte.commit/id (repo/head-commit child))]
    (if-not (merge-incoming! child incoming merging)
      {:status :current}
      {:status :review :tip (:oid incoming) :changes (changes child before)
       :tree (hasch/uuid (repo/tree-at child))})))

(defn- incoming! [child {:keys [send url ref last-tip] :as remote} author]
  (let [op (budget/create {:timeout-ms 300000
                           :limits {:objects 20000 :pack-bytes max-pack :response-bytes (* 2 max-pack)
                                    :object-bytes files/max-bytes :inflated-bytes (* 4 max-pack)
                                    :reconstructed-bytes (* 4 max-pack) :delta-depth 64}})
        ;; An unchanged linked branch needs no pack or temporary Git database.
        unchanged? (when last-tip
                     (let [refs (http/ls-remote! send url {:prefixes [ref] :import-budget op})
                           oid (some #(when (= ref (:ref %)) (:oid %)) refs)]
                       (check (push/oid? oid) :missing)
                       (= last-tip oid)))]
    (if unchanged?
      {:status :current :ref ref}
      (with-fetch child remote op
        (fn [{branch :ref :as incoming}]
          (check (push/ref? branch) :missing)
          (assoc (prepare-incoming! child incoming
                   {:message (str "Merge " (subs branch 11) " from " url) :author author})
                 :ref branch))))))

(defn- outgoing [child {:keys [send url ref]}]
  (let [op (budget/create (push/recommended-policy 60000))
        response (http/advertise! send url "git-receive-pack" {:import-budget op})
        old (get-in (wire/parse-advertisement response) [:refs ref] wire/zero-oid)
        exists? (not= old wire/zero-oid)]
    (with-open [objects (open-objects child)]
      (let [tip (get-in (refs/served-refs objects #{repo/default-branch}) [repo/default-branch :oid])]
        (check tip :missing)
        (if (= tip old)
          {:status :current}
          (do
            (check (or (not exists?) (and (store/stored? objects old)
                                          (reachable/ancestor? objects old tip))) :behind)
            (let [prior (when exists?
                          (d/q '[:find ?id . :in $ ?oid :where
                                 [?e :geschichte.commit/git-oid ?oid] [?e :geschichte.commit/id ?id]]
                               @child old))]
              (check (or (not exists?) prior) :behind)
              {:status :review :tip tip :old old
               :changes (changes child prior)
               :pack (outbound-pack {:source objects :oid tip :haves (when exists? [old])}
                                    (get-in op [:limits :pack-bytes]))})))))))

(def ^:private connection-schema
  [{:db/ident :simmis.git/key :db/valueType :db.type/keyword :db/cardinality :db.cardinality/one :db/unique :db.unique/identity}
   {:db/ident :simmis.git/url :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :simmis.git/ref :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :simmis.git/tip :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
   {:db/ident :simmis.git/credential :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
   {:db/ident :simmis.git/ownership :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}
   {:db/ident :simmis.git/version :db/valueType :db.type/uuid :db/cardinality :db.cardinality/one}])

(defn- connection-row [db]
  (when (d/entity db [:db/ident :simmis.git/key])
    (d/entity db [:simmis.git/key :github])))

(defn connection
  "The tracked upstream tip, which can differ from the Memory's own merge commit."
  [live]
  (when-let [row (connection-row @live)]
    (cond-> {:url (:simmis.git/url row) :ref (:simmis.git/ref row)
             :last-tip (:simmis.git/tip row) :connection (str (:simmis.git/version row))}
      (:simmis.git/credential row) (assoc :credential (str (:simmis.git/credential row))
                                         :ownership (:simmis.git/ownership row)))))

(defn disconnect! [live version]
  (locking live
    (let [row (connection-row @live)]
      (check (and row (= version (str (:simmis.git/version row)))) :stale)
      (d/transact live [[:db/retractEntity (:db/id row)]]))))

(defn record-import! [child actor command {:keys [upstream ref tip credential ownership] :as review}]
  ;; Only the disposable workspace gets this metadata. The owner's approval
  ;; publishes it, the files and the receipt in one fast-forward.
  (when upstream
    (when-let [missing (seq (remove #(d/entity @child [:db/ident (:db/ident %)]) connection-schema))]
      (d/transact child (vec missing))))
  (d/transact child
    (cond-> [{:file-save/id (parse-uuid command) :file-save/actor actor
              :file-save/revision (parse-uuid (files/head child))
              :file-save/digest (hasch/uuid review)}]
      upstream (conj (cond-> {:simmis.git/key :github :simmis.git/url upstream :simmis.git/ref ref
                              :simmis.git/tip tip :simmis.git/version (parse-uuid command)}
                       credential (assoc :simmis.git/credential (parse-uuid credential)
                                         :simmis.git/ownership ownership)))))
  (d/commit-id @child))

(defn exchange!
  "An approval repeats the preview against fresh evidence. The host's fence
   rechecks ownership and the exact checkpoint at publication or send admission."
  [live {:keys [send url ref] :as remote} {:keys [direction actor command expected]} fence!]
  (let [checkpoint (d/commit-id @live)]
    (checkout/with-workspace! live
      (fn [child]
        (check (= checkpoint (d/commit-id @live)) :stale)
        (when expected (check (= checkpoint (:checkpoint expected)) :stale))
        (let [basis (files/head child)
              pull? (= direction :pull)
              _ (when (:github? remote) (check (and pull? (= "empty" basis)) :stale))
              result (if pull?
                       (incoming! child remote (files/author live actor))
                       (outgoing child remote))
              review (cond-> (assoc (dissoc result :pack) :basis basis :direction direction :checkpoint checkpoint)
                       (or (:keep remote) (:connection remote)) (assoc :upstream url)
                       (:credential remote) (merge (select-keys remote [:credential :ownership :credential-version])))]
          (cond
            (nil? expected) review
            (not= expected review) (throw (ex-info "Review changed" {:reason :stale}))
            pull?
            (let [target (record-import! child actor command review)]
              (fence! checkpoint #(d/fast-forward! live target))
              {:status :adopted :revision (files/head child) :tip (:tip result) :ref (:ref result)})
            :else
            (let [{:keys [old tip pack]} result
                  op (budget/create (push/recommended-policy 60000))
                  remote (push/inspect-remote! send url ref old op)
                  prepared (assoc remote :version 1 :projection push/projection :new tip :pack pack)]
              (fence! checkpoint (constantly nil))
              (try (select-keys (push/send-http! send url prepared op) [:status :new])
                   (catch Exception _ {:status :unconfirmed})))))))))
