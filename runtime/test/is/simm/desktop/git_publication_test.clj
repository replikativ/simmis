(ns is.simm.desktop.git-publication-test
  "Acceptance probe for a host-built publication. No credentials or remote."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [geschichte.code :as code]
            [geschichte.git.command :as git]
            [geschichte.git.ls-refs :as refs]
            [geschichte.git.pack-write :as pack]
            [geschichte.git.reachable :as reachable]
            [geschichte.git.receive-pack-server :as receive]
            [geschichte.git.store :as store]
            [geschichte.repo :as repo]
            [geschichte.workspace :as workspace]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.office-test :as fixture]
            [is.simm.desktop.search-index :as search])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- tip [objects]
  (get-in (refs/served-refs objects #{repo/default-branch}) [repo/default-branch :oid]))

(defn- bundle [objects want have]
  (let [out (ByteArrayOutputStream.)
        {:keys [oids known?]} (reachable/missing objects [want] (if have [have] []))]
    (pack/write! objects oids out {:known known?})
    (.toByteArray out)))

(defn- save! [conn path text]
  (files/save! conn "owner" {:command (str (random-uuid)) :basis (files/head conn)
                              :path path :text text}))

(defn- on-branch [conn f]
  (let [branch (workspace/branch-key (str (random-uuid)))]
    (workspace/fork! conn branch)
    (try
      (let [child (d/connect (assoc (:config @conn) :branch branch))]
        (try (f child) (finally (d/release child))))
      (finally (workspace/remove! conn branch)))))

(defn- receive! [conn ref oid bytes]
  (with-open [objects (store/open conn)]
    (let [update {:ref ref :old nil :new oid}
          result (receive/update-refs! objects [update]
                   {:authorize #(= update (select-keys % [:ref :old :new]))
                    :max-pack-bytes 1048576 :pack (ByteArrayInputStream. bytes)})]
      (is (= [update] (:updates result)) (pr-str result)))))

(defn- matching [db term]
  (mapv :path (:files (search/find-files db [term]))))

(defn- git! [dir & args]
  (let [{:keys [exit out err]} (apply shell/sh "git" "-C" (str dir) args)]
    (is (zero? exit) err)
    out))

(defn- verify-export! [root live]
  ;; No linked worktree or access to the source's object store.
  (with-open [objects (store/open live)]
    (let [oid (tip objects)
          bare (io/file root "published.git")
          clone (io/file root "checkout")]
      (git! root "init" "--bare" "--initial-branch=main" "--object-format=sha1" (str bare))
      (git! bare "index-pack" "--stdin" :in (ByteArrayInputStream. (bundle objects oid nil)))
      (git! bare "update-ref" repo/default-branch oid)
      (git! root "clone" "--no-local" (str bare) (str clone))
      (git! clone "fsck" "--full")
      (is (= (str oid "\n") (git! clone "rev-parse" "HEAD")))
      (is (= "newword [[Local]]" (slurp (io/file clone "Brief.md"))))
      (is (= "Local edit" (slurp (io/file clone "Local.md")))))))

(defn- diverge! [live remote]
  (save! live "Brief.md" "oldword")
  (with-open [source (store/open live)]
    (let [base (tip source)]
      (receive! remote repo/default-branch base (bundle source base nil))
      (repo/commit-files! remote {"Budget.xlsx" (fixture/workbook)
                                  "Brief.md" (.getBytes "newword [[Local]]" "UTF-8")}
                          {:message "External edit"})
      (with-open [objects (store/open remote)]
        (let [oid (tip objects)]
          (repo/commit-files! remote {"Unrelated.md" (.getBytes "private" "UTF-8")}
                              {:message "Unreviewed"})
          (save! live "Local.md" "Local edit")
          {:oid oid :excluded (tip objects) :bytes (bundle objects oid base)})))))

(defn- prepare! [child {:keys [oid bytes]} receipt]
  (receive! child "refs/heads/incoming" oid bytes)
  (let [merged (git/execute {:conn child :config (atom {})} ["merge" "incoming"])]
    (is (zero? (:exit merged)) (pr-str merged)))
  (is (= 2 (count (:geschichte.commit/parents (repo/head-commit child)))))
  (repo/delete-branch! child "incoming" {:force? true})
  (code/index! child office/options)
  ;; Only Brief.md changes in the wiki relative to the live parent in this fixture.
  (let [path "Brief.md"
        revision (files/head child)
        text (files/source child path revision)
        content (:content (files/revision-entry @child path))]
    (d/transact child
      (into [{:kg/cut revision} {:file-save/id receipt :file-save/actor "owner"
                                :file-save/revision (parse-uuid revision)}]
            (concat (kg/changes @child {path [text content]})
                    (search/changes @child {path text}))))
    (d/commit-id @child)))

(deftest git-merge-publication
  (let [root (.toFile (Files/createTempDirectory "git-memory-" (make-array FileAttribute 0)))
        receipt (random-uuid)]
    (try
      (let [{:keys [oid excluded]}
            (files/with-stores root
              (fn [lookup]
                (let [live (lookup "team")
                      incoming (diverge! live (lookup "studio"))
                      before @live]
                  (on-branch live
                    (fn [child]
                      (let [target (prepare! child incoming receipt)]
                        (is (= ["Brief.md"] (matching @live "oldword")))
                        (is (= [] (matching @live "newword")))
                        (is (= ["Brief.md"] (matching @child "newword")))
                        (is (not (files/receipt live "owner" (str receipt))))
                        (is (= (d/commit-id before) (d/commit-id @live)))
                        (let [report (d/fast-forward! live target)]
                          (is (empty? (:tx-data report)))
                          (is (= target (d/commit-id @live)))
                          (is (= [(:oid incoming)] (mapv :commit (code/history @live "Budget.xlsx#Budget!B1" office/options))))
                          (is (= ["Brief.md"] (matching @live "newword")))
                          (is (= ["Brief.md"] (matching before "oldword")))))))
                  incoming)))]
        (files/with-store root "team"
          (fn [live]
            (is (files/receipt live "owner" (str receipt)))
            (is (= ["Brief.md"] (matching @live "newword")))
            (is (= [] (matching @live "oldword")))
            (is (seq (files/backlinks live (files/head live) "Local.md")))
            (is (store/object live oid))
            (is (not (contains? (repo/refs live) "refs/heads/incoming")))
            (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (fixture/dependencies @live)))
            (is (= [oid] (mapv :commit (code/history @live "Budget.xlsx#Budget!B1" office/options))))
            (is (nil? (store/object live excluded)))
            (is (= 2 (count (:geschichte.commit/parents (repo/head-commit live)))))
            (is (= (files/head live) (str (get-in (d/entity @live [:code.ref/name repo/default-branch])
                                                  [:code.ref/commit :geschichte.commit/id]))))
            (verify-export! root live)
            (testing "a concurrent edit fences the prepared descendant"
              (on-branch live
                (fn [child]
                  (save! child "Other.md" "unpublished")
                  (save! live "Local.md" "concurrent")
                  (is (= :fast-forward/diverged
                         (try (d/fast-forward! live (d/commit-id @child))
                              (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
                  (is (= ["Local.md"] (matching @live "concurrent")))
                  (is (= [] (matching @live "unpublished")))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))
