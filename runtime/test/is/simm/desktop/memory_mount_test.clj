(ns is.simm.desktop.memory-mount-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [dvergr.runtime.ctx :as ctx]
            [dvergr.substrate.geschichte :as workspace]
            [dvergr.substrate.systems :as systems]
            [geschichte.repo :as repo]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.memory-mount :as mount]
            [muschel.fs]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.yggdrasil :as ygg]
            [yggdrasil.adapters.geschichte :as gy]))

(defn- save [conn path text]
  (files/save! conn "author" {:command (c/id) :basis (files/head conn) :path path :text text}))
(defn- reason [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(defn- rehearsal [f]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "memory-mount" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f root)
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(deftest forks-carry-files-and-never-into-the-memory
  ;; A Run is a fork of its workspace, itself a fork of the room. What a Run
  ;; writes through its filesystem is uncommitted; it must reach the
  ;; workspace when the Run settles. The Memory gets it by a proposal only.
  (rehearsal
   (fn [root]
     (files/with-stores root
       (fn [lookup]
         (let [w (ctx/world)
               parent (lookup c/memory)
               text (fn [world sid path]
                      (some-> (systems/system world sid) (->> (workspace/workspace-for-system! world))
                              workspace/filesystem (muschel.fs/read-file path)))
               write! (fn [world sid path s]
                        (-> (workspace/workspace-for-system! world (systems/system world sid))
                            workspace/filesystem (muschel.fs/write-string! path s false)))]
           (try
             (sp/with-world w
               (save parent "A.md" "base")
               (is (= :denied (reason #(mount/register! w lookup c/memory)))
                   "Dvergr would take the first repository for the code workspace")
               (systems/register! w (gy/create (lookup c/other-memory) {:system-name "code"}) :repo)
               (workspace/select-workspace! w "code")
               (let [sid (mount/register! w lookup c/memory)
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
                   (is (= [:needs-a-proposal] (mapv :reason (ygg/conflicts held))))
                   (is (thrown? Exception (ygg/merge! held {})))
                   (is (thrown? Exception (ygg/merge! held {:force? true})))
                   (let [fresh (systems/fork! w {})]
                     (write! (:world fresh) sid "/A.md" "not committed")
                     (is (thrown? Exception (ygg/merge! fresh {:force? true})) "refused, and not dropped")
                     (when (= :open (:status (ygg/status fresh))) (ygg/discard! fresh {})))
                   (is (= "base" (:text (files/document parent {:path "A.md"}))))
                   (finally
                     (doseq [f [run held] :when (= :open (:status (ygg/status f)))]
                       (ygg/discard! f {}))))))
             (finally
               (sp/release-world! w)
               (is (sp/await-complete w 10000 false))))))))))
