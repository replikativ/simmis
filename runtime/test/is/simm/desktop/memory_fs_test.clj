(ns is.simm.desktop.memory-fs-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.memory-fs :as memory-fs]
            [muschel.fs :as fs]
            [muschel.fs.mount :as mount]
            [muschel.fs.virtual :as virtual]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(deftest every-operation-is-checked-when-it-happens
  (let [rights (atom #{:read})
        run {:run-id (random-uuid) :room-id :desk}
        asked (atom [])
        admit (memory-fs/admit {:allowed? (fn [r id action]
                                            (swap! asked conj [r id action])
                                            (contains? @rights action))})
        ask (fn [action]
              (try (admit {:world ::run :system "simmis-memory-team" :action action})
                   (catch clojure.lang.ExceptionInfo e (ex-message e))))]
    (with-redefs [memory-fs/run-of #(when (= ::run %) run)]
      (testing "a read right reads, a write needs the propose right"
        (is (true? (ask :read)))
        (is (= "Memory team is read-only for this Run" (ask :write)))
        (is (= [[run "team" :read] [run "team" :propose]] @asked)))
      (testing "a right granted later is used at once"
        (swap! rights conj :propose)
        (is (true? (ask :write))))
      (testing "a right revoked during a Run stops the next operation"
        (reset! rights #{})
        (is (= "Memory team is not readable by this Run" (ask :read))))
      (testing "a world that is no Run's is refused, and so is a system that is no Memory"
        (reset! rights #{:read :propose})
        (is (string? (try (admit {:world ::other :system "simmis-memory-team" :action :read})
                          (catch clojure.lang.ExceptionInfo e (ex-message e)))))
        (is (string? (try (admit {:world ::run :system "drive" :action :read})
                          (catch clojure.lang.ExceptionInfo e (ex-message e)))))))))

(deftest only-run-worlds-mount-memories
  (let [provider (memory-fs/provider {:memories (fn [_] (throw (ex-info "not asked" {})))})]
    (let [world (rctx/world)]
      (try
        (is (nil? (memory-fs/run-of world)))
        (is (nil? (provider {:world world})) "a world that is no Run's asks again later")
        (finally (spindel/release-world! world))))))

(deftest a-run-mounts-the-memories-its-world-holds-as-repositories
  (let [run {:run-id (random-uuid) :room-id :desk}
        provider (memory-fs/provider {:memories (fn [r] (when (= run r) [{:id "team" :native? true} {:id "absent"}]))})]
    (with-redefs [memory-fs/run-of (constantly run)
                  systems/has? (fn [_ sid] (= "simmis-memory-team" sid))]
      (is (= {"/memories/team" (mounts/repository "simmis-memory-team" {:working-directory? true :git-read? true})}
             (dissoc (provider {:world ::run}) "/memories")))
      (testing "without Git for a Memory with hidden files, whose history has them"
        (is (= {"/memories/team" (mounts/repository "simmis-memory-team" {:working-directory? true :git-read? false})}
               (dissoc ((memory-fs/provider {:memories (constantly [{:id "team" :native? true :git? false}])})
                        {:world ::run}) "/memories")))))))

(deftest an-absent-memory-never-resolves-to-private-scratch
  (let [path "/memories/gone/file"
        scratch (virtual/make {path "private"})
        world (rctx/world)
        mounts #(mounts/mounts world {:room-id :test})]
    (try
      (with-redefs [memory-fs/run-of (constantly {:room-id :test :run-id (random-uuid)})]
        (memory-fs/serve {:memories (constantly [])}
          (fn []
            (let [view (mount/make scratch (mounts))]
              (is (empty? (fs/list-dir view "/memories")))
              (doseq [requested [path "/memories/other/../gone/file" "memories/gone/file"]]
                (is (nil? (fs/read-file view requested))))
              (is (not (fs/write-string! view path "changed" false)))
              (is (= "private" (fs/read-file scratch path))))))
        (testing "a failed catalog lookup stops composition"
          (memory-fs/serve {:memories (fn [_] (throw (ex-info "unavailable" {})))}
            #(is (= :provider-failed
                    (try (mounts)
                         (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))))
      (finally (spindel/release-world! world)))))

(deftest propose-after-catching-up
  (let [root (.toFile (Files/createTempDirectory "workspace-" (make-array FileAttribute 0)))
        bytes #(files/write-bytes "Page.md" %)]
    (try
      (files/with-stores root
        (fn [lookup]
          (let [memory (lookup (str (random-uuid)))
                workspace (lookup (str (random-uuid)))
                shared {"Same.md" (bytes "shared") "Removed.md" (bytes "old")}]
            (repo/commit-files! memory shared {:message "Published"})
            ;; Catch-up copies content into a commit of the workspace's own.
            (repo/commit-files! workspace shared {:message "Caught up"})
            (repo/commit-files! workspace {"Prior.md" (bytes "submitted")} {:message "First proposal"})
            (let [basis (files/head memory)
                  prior (files/head workspace)
                  before (atom @memory)]
              (is (not= basis prior))
              (repo/commit-files! workspace {"Added.md" (bytes "ours") "Removed.md" nil} {:message "Run"})
              (repo/commit-files! memory {"Later.md" (bytes "theirs")} {:message "Someone else"})
              (let [change {:basis basis :before before :workspace {:conn (atom @workspace)} :revision (files/head workspace)}
                    edits #(update-vals (memory-fs/written change %) (fn [b] (when b (files/decode b))))]
                (is (= {"Added.md" "ours" "Removed.md" nil "Prior.md" "submitted"} (edits basis)))
                (is (= {"Added.md" "ours" "Removed.md" nil} (edits prior))))))))
      (finally (run! io/delete-file (reverse (file-seq root)))))))
