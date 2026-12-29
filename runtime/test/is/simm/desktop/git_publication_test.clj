(ns is.simm.desktop.git-publication-test
  "Acceptance probe for a host-built publication. No credentials or remote."
  (:require [clojure.java.io :as io]
            [is.simm.desktop.company :as c]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [geschichte.code :as code]
            [geschichte.git.checkout :as checkout]
            [geschichte.git.ls-refs :as refs]
            [geschichte.git.receive-pack-server :as receive]
            [geschichte.git.store :as store]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-exchange :as exchange]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.office-test :as fixture]
            [is.simm.desktop.search-index :as search])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- tip [objects]
  (get-in (refs/served-refs objects #{repo/default-branch}) [repo/default-branch :oid]))

(defn- save! [conn path text]
  (files/save! conn "owner" {:command (str (random-uuid)) :basis (files/head conn)
                              :path path :text text}))

(defn- receive! [conn ref oid source]
  (with-open [objects (store/open conn)]
    (exchange/transfer! objects {:source source :oid oid} 20000)
    (let [update {:ref ref :old nil :new oid}
          result (receive/update-refs! objects [update])]
      (is (= [update] (:updates result)) (pr-str result)))))

(deftest a-local-transfer-shares-chunks-and-counts-the-blob
  (c/with-directory
    (fn [root]
      (files/with-store root c/memory
        (fn [live]
          (with-open [destination (exchange/open-objects live)]
            (let [value (byte-array 65536)]
              (.nextBytes (java.util.Random. 13) value)
              (checkout/with-workspace! live
                (fn [child]
                  (repo/write! child "clip.bin" value {:chunk-threshold 32768 :chunk-min-size 2048
                                                      :chunk-size 8192 :chunk-max-size 16384})
                  (repo/stage-all! child)
                  (repo/commit! child {:message "Clip" :author "Ada <ada@example.org>"})
                  (with-open [source (exchange/open-objects child)]
                    (let [incoming {:source source :oid (tip source)}]
                      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"limit"
                                            (exchange/transfer! destination incoming 2)))
                      (is (= {:shared 1 :copied 2}
                             (exchange/transfer! destination incoming 3)))
                      (is (nil? (repo/head-commit live)) "transferring objects does not publish them"))))))))))))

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
      (let [out (ByteArrayOutputStream.)]
        (exchange/write-pack! {:source objects :oid oid} 20000 out)
        (git! bare "index-pack" "--stdin" :in (ByteArrayInputStream. (.toByteArray out))))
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
      (receive! remote repo/default-branch base source)
      (repo/commit-files! remote {"Budget.xlsx" (fixture/workbook)
                                  "Brief.md" (.getBytes "newword [[Local]]" "UTF-8")}
                          {:message "External edit"})
      (with-open [objects (store/open remote)]
        (let [oid (tip objects)]
          (repo/commit-files! remote {"Unrelated.md" (.getBytes "private" "UTF-8")}
                              {:message "Unreviewed"})
          (save! live "Local.md" "Local edit")
          {:oid oid :excluded (tip objects) :haves [base] :remote remote})))))

(defn- prepare! [child incoming receipt]
  (let [review (with-open [objects (store/open (:remote incoming))]
                 (exchange/prepare-incoming! child (assoc incoming :source objects) {:message "Merge" :author "owner"}))]
    (is (= :review (:status review)))
    (is (= 2 (count (:geschichte.commit/parents (repo/head-commit child)))))
    (exchange/record-import! child "owner" (str receipt) review)))

(deftest git-merge-publication
  (let [root (.toFile (Files/createTempDirectory "git-memory-" (make-array FileAttribute 0)))
        receipt (random-uuid)]
    (try
      (let [{:keys [oid excluded]}
            (files/with-stores root
              (fn [lookup]
                (let [live (lookup c/memory)
                      incoming (diverge! live (lookup c/other-memory))
                      before @live]
                  (checkout/with-workspace! live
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
                          (is (= [(:oid incoming)] (mapv :commit (code/history @live "Budget.xlsx#Budget!B1" {:readers (meaning/index! live)}))))
                          (is (= ["Brief.md"] (matching @live "newword")))
                          (is (= ["Brief.md"] (matching before "oldword")))))))
                  incoming)))]
        (files/with-store root c/memory
          (fn [live]
            (is (files/receipt live "owner" (str receipt)))
            (is (= ["Brief.md"] (matching @live "newword")))
            (is (= [] (matching @live "oldword")))
            (is (seq (files/backlinks live (files/head live) "Local.md")))
            (is (store/object live oid))
            (is (= #{repo/default-branch} (set (keys (repo/refs live)))))
            (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (fixture/dependencies @live)))
            (is (= [oid] (mapv :commit (code/history @live "Budget.xlsx#Budget!B1" {:readers (meaning/index! live)}))))
            (is (nil? (store/object live excluded)))
            (is (= 2 (count (:geschichte.commit/parents (repo/head-commit live)))))
            (is (= (files/head live) (str (get-in (d/entity @live [:code.ref/name repo/default-branch])
                                                  [:code.ref/commit :geschichte.commit/id]))))
            (verify-export! root live)
            (testing "a concurrent edit fences the prepared descendant"
              (checkout/with-workspace! live
                (fn [child]
                  (save! child "Other.md" "unpublished")
                  (save! live "Local.md" "concurrent")
                  (is (= :fast-forward/diverged
                         (try (d/fast-forward! live (d/commit-id @child))
                              (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
                  (is (= ["Local.md"] (matching @live "concurrent")))
                  (is (= [] (matching @live "unpublished")))))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))
