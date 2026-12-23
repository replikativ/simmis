(ns is.simm.desktop.adoption-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [geschichte.repo :as repo]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.substrate.geschichte :as workspace]
            [dvergr.substrate.systems :as systems]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.memory-mount :as mount]
            [is.simm.memory :as memory]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [is.simm.desktop.adoption :as adopt]
            [is.simm.desktop.block-editor :as block]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.office-test :as office]
            [is.simm.desktop.knowledge :as kg]
            [jsonista.core :as json]
            [muschel.fs]
            [simmis.model :as model]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as p]))

(defn- id [] (str (random-uuid)))
(defn- command [c path] {:command (id) :basis (files/head c) :path path})
(defn- save [c path text] (files/save! c "author" (assoc (command c path) :text text)))
(defn- reason [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(defn- rehearsal [f]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "adoption" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f root)
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(defn- fork [parent f]
  (let [overlay (p/overlay (gy/create parent {:system-name "memory"}) {})]
    (try (f overlay (gy/connection overlay))
         (finally (p/discard! overlay)))))

(deftest nested-atomic-publication
  (rehearsal
   (fn [root]
     (let [cmd (id)
           result
           (files/with-store root c/other-memory
             (fn [parent]
               (save parent "A.md" "# One")
               (save parent "Index.md" "[[A]]")
               (fork parent
                     (fn [overlay child]
                       (let [prior (files/head parent)
                             op (get-in (save child "A.md" "# Two") [:receipt :command])
                             old (adopt/review parent overlay)]
                         (fork child
                               (fn [inner nested]
                                 (block/write! nested "author" (assoc (command nested "A.md")
                                                                     :op :edit-block :kind "rename" :destination "B.md"))
                                 (let [cut (adopt/review child inner)]
                                   (is (= :denied (reason #(adopt/adopt! parent "editor" cmd cut inner))))
                                   (adopt/adopt! child "editor" (id) cut inner))))
                         (is (= :stale (reason #(adopt/adopt! parent "editor" cmd old overlay))))
                         (is (= prior (files/head parent)))
                         (is (not (files/receipt parent "editor" cmd)))
                         (let [cut (adopt/review parent overlay)
                               ack (adopt/adopt! parent "editor" cmd cut overlay)
                               revision (files/head parent)]
                           (is (= {"A.md" :remove "B.md" :add "Index.md" :edit} (:changes cut)))
                           (is (= revision (get-in ack [:receipt :revision])))
                           (is (kg/at @parent revision))
                           (is (= "# Two" (:text (files/document parent {:path "B.md"}))))
                           (is (= ["Index.md"] (files/backlinks parent revision "B.md")))
                           (is (= ["Index.md"] (files/backlinks parent prior "A.md")))
                           (is (not (files/receipt parent "author" op)))
                           (is (files/receipt child "author" op))
                           (is (= cut (clojure.edn/read-string
                                       (:file-save/adoption (d/entity @parent [:file-save/id (parse-uuid cmd)])))))
                           (save parent "Later.md" "Later")
                           ack))))))]
       (files/with-store root c/other-memory
         (fn [parent]
           (let [cut (get-in result [:receipt :adoption])
                 later (files/head parent)]
             (is (= result (adopt/adopt! parent "editor" cmd cut nil)))
             (is (= :conflict (reason #(adopt/adopt! parent "other" cmd cut nil))))
             (is (= :conflict (reason #(adopt/adopt! parent "editor" cmd (assoc cut :revision (id)) nil))))
             (is (= later (files/head parent))))))))))

(defn- check-publication! [parent overlay cut cmd]
  ;; The model only compares identities. Preserve equality without hashing.
  (let [head (files/head parent)
        checkpoint (d/commit-id @(gy/connection overlay))
        token (zipmap (distinct [head (:basis cut) checkpoint (:checkpoint cut)]) (range))
        publish? (model/publish-cut (files/receipt parent "editor" cmd)
                                    (token (:basis cut)) (token head)
                                    (token (:checkpoint cut)) (token checkpoint))
        outcome (reason #(adopt/adopt! parent "editor" cmd cut overlay))]
    (is (= publish? (not= head (files/head parent))))
    (when publish?
      ;; Join the receipt, Geschichte commit and changed page by Datahike
      ;; transaction. Independent later indexing would fail this assertion.
      (is (= #{[(parse-uuid (files/head parent)) "A.md"]}
             (d/q '[:find ?commit ?path :in $ ?command
                    :where [?r :file-save/id ?command]
                           [?r :file-save/published ?commit ?tx]
                           [_ :geschichte.commit/id ?commit ?tx]
                           [?page :kg/content _ ?tx]
                           [?page :kg/page ?path]]
                  @parent (parse-uuid cmd)))))
    outcome))

(deftest reviewed-cut-conformance
  (doseq [parent-edit? [false true] source-edit [:none :file :facts]]
    (rehearsal
     (fn [root]
       (files/with-store root c/memory
         (fn [parent]
           (save parent "A.md" "base")
           (fork parent
                 (fn [overlay child]
                   (save child "A.md" "child")
                   (let [cut (adopt/review parent overlay)
                         cmd (id)
                         stale? (or parent-edit? (not= source-edit :none))]
                     (when parent-edit? (save parent "A.md" "parent"))
                     (case source-edit
                       :none nil
                       :file (save child "A.md" "unreviewed")
                       :facts (do (d/transact child [{:db/ident :example/added-after-review}])
                                  (is (= (:revision cut) (files/head child)))
                                  (is (not= (:checkpoint cut) (d/commit-id @child)))))
                     (dotimes [_ 2]
                       (is (= (when stale? :stale) (check-publication! parent overlay cut cmd))))
                     (is (= (not stale?) (files/receipt parent "editor" cmd)))
                     (is (= (cond parent-edit? "parent" stale? "base" :else "child")
                            (:text (files/document parent {:path "A.md"})))))))))))))

(deftest managed-schema-rows-and-annotations
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
       (fn [parent]
         (fork parent
               (fn [overlay child]
                 (let [schema "Schema/managed.edn"
                       _ (coll/write! child "editor" (assoc (command child schema) :op :install-crm))
                       fields (get-in (coll/browse child {:path schema}) [:document :domain :fields])
                       field #(some (fn [f] (when (= [%1 %2] [(:role f) (:label f)]) (:id f))) fields)
                       client (id)
                       path (str "Entities/" client ".md")
                       matter (str "Entities/" (id) ".md")
                       payload #(json/write-value-as-string {:roles [%1] :values %2 :body ""})
                       customer (payload "customer" {(field "party" "Name") "Ada"})
                       entity! #(coll/write! child "editor" (assoc (command child %1) :op :save-entity :text %2))
                       _ (entity! path customer)
                       _ (entity! matter (payload "matter" {(field "matter" "Title") "Example"
                                                           (field "matter" "Client") client}))
                       _ (save child "Note.md" "A block.")
                       edit! #(block/write! child "editor" (merge (command child "Note.md") {:op :edit-block} %))
                       _ (edit! {:kind "promote" :position 0})
                       group (first (mapcat :groups (:sections (files/document child {:path "Note.md"}))))
                       _ (edit! {:kind "properties" :identity group :text customer})
                       cut (adopt/review parent overlay)]
                   (is (nil? (d/entity @parent [:db/ident :simmis.row/id])))
                   (adopt/adopt! parent "editor" (id) cut overlay)
                   (is (= "Ada" (get-in (coll/browse parent {:path path}) [:document :domain :record :title])))
                   (is (= [matter] (mapv :path (get-in (coll/browse parent {:path path}) [:document :incoming]))))
                   ;; A later batch can retract an existing value while
                   ;; preserving both physical identity and inbound links.
                   (let [eid (:db/id (d/entity @parent [:simmis.row/id (parse-uuid client)]))]
                     (fork parent
                           (fn [next-overlay next-child]
                             (coll/write! next-child "editor"
                                          (assoc (command next-child path) :op :save-entity
                                                 :text (payload "customer" {(field "party" "Name") "Lin"})))
                             (adopt/adopt! parent "editor" (id) (adopt/review parent next-overlay) next-overlay)))
                     (is (= eid (:db/id (d/entity @parent [:simmis.row/id (parse-uuid client)]))))
                     (is (= "Lin" (get-in (coll/browse parent {:path path}) [:document :domain :record :title])))
                     (is (= [matter] (mapv :path (get-in (coll/browse parent {:path path}) [:document :incoming])))))
                   (is (= ["Ada"] (mapv #(get (d/entity @parent (:e %)) :annotation/text)
                                        (d/datoms @parent :avet :annotation/block (parse-uuid group)))))))))))))

(deftest world-mount
  (rehearsal
   (fn [root]
     (files/with-stores root
       (fn [lookup]
         (let [w (ctx/world)
               parent (lookup c/memory)
               target [c/memory :main]
               catalog (atom (memory/attach (memory/catalog :org) "desk" target memory/actions))
               permissions (atom {"assistant" #{:read :propose} "editor" #{:read :decide}})
               scope (fn [actor] {:organization :org :actor actor
                                  :grants {["desk" target] {:rights (@permissions actor) :epoch 1 :revision 1}}})
               admit #(memory/admit @catalog (scope %1) "desk" target %2)
               approved (atom nil)
               config {:room "desk" :target target :fence catalog
                       :current #(hash-map :catalog @catalog :scope (scope %))
                       :decision (fn [_] @approved)}]
           (try
             (sp/with-world w
               (save parent "A.md" "base")
               (save (lookup c/other-memory) "A.md" "code")
               (is (= :denied (reason #(mount/register! w lookup config))))
               (systems/register! w (gy/create (lookup c/other-memory) {:system-name "code"}) :repo)
               (workspace/select-workspace! w "code")
               (let [m (mount/register! w lookup config)
                     sid (:sid m)
                     read-grant (admit "assistant" :read)
                     propose (admit "assistant" :propose)
                     grants {:read read-grant :propose propose}
                     ops (mount/operations m w grants)
                     read! #(sp/with-world % ((:read ops) "A.md"))
                     edit (assoc (command parent "A.md") :text "child")
                     frozen (systems/fork! w {})]
                 (try
                   (save parent "A.md" "later")
                   (is (= "base" (:text (read! (:world frozen)))))
                   (is (nil? (get-in (ygg/locators frozen) [sid :workspace-id])))
                   (finally (ygg/discard! frozen {})))
                 (is (= :denied (reason #((:save! ops) edit))))
                 (let [fork (systems/fork! w {})
                       child (:world fork)
                       cmd (id)]
                   (try
                     (sp/with-world child
                       ((:save! ops) (assoc edit :basis (files/head parent))))
                     (let [retained (:read (mount/operations m child grants))
                           sibling (systems/fork! w {})]
                       (try
                         (is (= :denied (reason #(retained "A.md"))))
                         (is (= :denied (reason #(sp/with-world (:world sibling) (retained "A.md")))))
                         (is (= "child" (:text (sp/with-world child (retained "A.md")))))
                         (finally (ygg/discard! sibling {}))))
                     (is (= "child" (:text (read! child))))
                     (is (= "later" (:text (read! w))))
                     (is (= "code" (workspace/selected-system-id w)))
                     (let [cut (get (ygg/diff fork) sid)]
                       (is (= {"A.md" :edit} (:changes cut)))
                       (is (thrown? Exception (ygg/merge! fork {:force? true})))
                       (reset! approved {:grant (admit "editor" :decide) :command cmd :cut cut})
                       (swap! permissions assoc "editor" #{:read})
                       (is (thrown? Exception (ygg/merge! fork {})))
                       (is (= "later" (:text (read! w))))
                       (swap! permissions assoc "editor" #{:read :decide})
                       (let [publish adopt/adopt!]
                         (with-redefs [adopt/adopt! (fn [& args]
                                                     (apply publish args)
                                                     (throw (ex-info "Lost acknowledgement" {})))]
                           (is (thrown? Exception (ygg/merge! fork {})))))
                       (is (files/receipt parent "editor" cmd))
                       (let [settled (files/head parent)]
                         (is (= :merged (:status (ygg/merge! fork {}))))
                         (is (= settled (files/head parent))))
                       (is (= "child" (:text (read! w))))
                       (is (kg/at @parent (files/head parent))))
                     (finally (when (= :open (:status (ygg/status fork))) (ygg/discard! fork {})))))
                 (swap! catalog memory/detach "desk" target)
                 (swap! catalog memory/attach "desk" target memory/actions)
                 (is (= :stale (reason #(read! w))))))
             (finally
               (sp/release-world! w)
               (is (sp/await-complete w 10000 false))))))))))

(deftest fork-merges-carry-files-and-adoption-stays-reviewed
  ;; A Run is a fork of its workspace, itself a fork of the room. What a Run
  ;; writes through its filesystem is uncommitted; it must reach the
  ;; workspace when the Run settles, and still reach the Memory only by
  ;; reviewed adoption.
  (rehearsal
   (fn [root]
     (files/with-stores root
       (fn [lookup]
         (let [w (ctx/world)
               parent (lookup c/memory)
               target [c/memory :main]
               catalog (atom (memory/attach (memory/catalog :org) "desk" target memory/actions))
               scope (fn [actor] {:organization :org :actor actor
                                  :grants {["desk" target] {:rights #{:read :propose :decide} :epoch 1 :revision 1}}})
               approved (atom nil)
               config {:room "desk" :target target :fence catalog
                       :current #(hash-map :catalog @catalog :scope (scope %))
                       :decision (fn [_] @approved)}
               text (fn [world sid path]
                      (some-> (systems/system world sid) (->> (workspace/workspace-for-system! world))
                              workspace/filesystem (muschel.fs/read-file path)))
               write! (fn [world sid path s]
                        (-> (workspace/workspace-for-system! world (systems/system world sid))
                            workspace/filesystem (muschel.fs/write-string! path s false)))]
           (try
             (sp/with-world w
               (save parent "A.md" "base")
               (systems/register! w (gy/create (lookup c/other-memory) {:system-name "code"}) :repo)
               (workspace/select-workspace! w "code")
               (let [{:keys [sid]} (mount/register! w lookup config)
                     held (systems/fork! w {})
                     run (systems/fork! (:world held) {})]
                 (try
                   (write! (:world run) sid "/A.md" "written in a Run")
                   (is (= :merged (:status (ygg/merge! run {}))) "a Run settles into its workspace unreviewed")
                   (is (= "written in a Run" (text (:world held) sid "/A.md")) "its uncommitted edit arrived")
                   (is (= "base" (:text (files/document parent {:path "A.md"}))) "the Memory is unchanged")
                   (let [later (systems/fork! (:world held) {})]
                     (is (= "written in a Run" (text (:world later) sid "/A.md")) "the next Run starts from it")
                     (ygg/discard! later {}))
                   ;; A clean parent at settlement does not prove that the Run
                   ;; started clean. Include both untracked and staged files.
                   (let [world (:world held)
                         conn (gy/connection (systems/system world sid))
                         head (files/head conn)]
                     (doseq [staged? [false true]]
                       (write! world sid "/Other.md" "not part of this Run")
                       (when staged? (repo/stage! conn ["Other.md"]))
                       (let [child (systems/fork! world {})]
                         (try
                           (is (= "not part of this Run" (text (:world child) sid "/Other.md")))
                           (write! (:world child) sid "/A.md" "another edit")
                           (repo/restore-paths! conn ["Other.md"] {:source :head :staged? true :worktree? true})
                           (is (:clean? (repo/status conn)))
                           (is (= [:dirty-memory-origin] (mapv :reason (ygg/conflicts child))))
                           (is (thrown? Exception (ygg/merge! child {})))
                           (is (= :open (:status (ygg/status child))))
                           (is (= head (files/head conn)))
                           (is (= "written in a Run" (text world sid "/A.md")))
                           (finally
                             (when (= :open (:status (ygg/status child)))
                               (ygg/discard! child {})))))))
                   (is (thrown? Exception (ygg/merge! held {})) "adoption needs an approval")
                   (write! (:world held) sid "/A.md" "never reviewed")
                   (is (thrown? Exception (ygg/merge! held {}))
                       "uncommitted edits are refused at adoption, not dropped")
                   (is (= "base" (:text (files/document parent {:path "A.md"}))))
                   (finally
                     (doseq [f [run held] :when (= :open (:status (ygg/status f)))]
                       (ygg/discard! f {}))))))
             (finally
               (sp/release-world! w)
               (is (sp/await-complete w 10000 false))))))))))

(deftest classic-form-pins-and-failed-publication
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
       (fn [parent]
         (let [schema "Types/customer.md"
               record (str "Records/" (id) ".md")
               fence #(str "```json\n" (json/write-value-as-string %) "\n```\n")
               shape (fence {:title "Customer" :fields [{:id "name" :label "Name" :type "text"}]})
               value #(fence {:schema schema :schema-revision % :values {:name "Ada"}})]
           (save parent "Index.md" "Original")
           (fork parent
                 (fn [overlay child]
                   (save child schema shape)
                   (save child record (value (files/head child)))
                   (let [cut (adopt/review parent overlay)]
                     (is (= :private-schema (reason #(adopt/adopt! parent "editor" (id) cut overlay))))
                     (is (= (:basis cut) (files/head parent))))))
           (save parent schema shape)
           (fork parent
                 (fn [overlay child]
                   (save child record (value (files/head parent)))
                   (let [cut (adopt/review parent overlay)
                         cmd (id)
                         publish! #(adopt/adopt! parent "editor" cmd cut overlay)]
                     ;; Fail after private staging, before publication.
                     (with-redefs [kg/changes (fn [& _] (throw (ex-info "Fault" {:reason :fault})))]
                       (is (= :fault (reason publish!))))
                     ;; Simulate a publisher losing graph changes. The
                     ;; transaction must reject even its ref and receipt.
                     (with-redefs [kg/changes (constantly [])]
                       (is (thrown? Exception (publish!))))
                     (is (= (:basis cut) (files/head parent)))
                     (is (not (files/receipt parent "editor" cmd)))
                     (is (empty? (get-in (files/browse parent {:path schema}) [:document :table :rows])))
                     (publish!)
                     (is (= [{:path record :values {"name" ["Ada"]}}]
                            (get-in (files/browse parent {:path schema}) [:document :table :rows]))))))))))))

(deftest mixed-office-and-markdown-cut
  (rehearsal
   (fn [root]
     (files/with-store root c/memory
       (fn [parent]
         (save parent "Plan.md" "Old plan")
         (fork parent
               (fn [overlay child]
                 (let [before (files/head parent)
                       bytes (office/workbook)]
                   (files/save! child "author" (office/upload child "Budget.xlsx" bytes))
                   (save child "Plan.md" "Use Budget.xlsx")
                   (let [cut (adopt/review parent overlay)
                         cmd (id)]
                     (is (empty? (office/dependencies @parent)))
                     (is (:receipt (adopt/adopt! parent "editor" cmd cut overlay)))
                     (let [revision (files/head parent)]
                       (is (not= before revision))
                       (is (= "Use Budget.xlsx" (files/source parent "Plan.md" revision)))
                       (is (java.util.Arrays/equals ^bytes bytes ^bytes (repo/read-at parent (parse-uuid revision) "Budget.xlsx")))
                       (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (office/dependencies @parent)))
                       (is (= (:tx (first (d/datoms @parent :avet :kg/cut revision)))
                              (:tx (first (d/datoms @parent :avet :code.file/path "Budget.xlsx")))))))))))))))
