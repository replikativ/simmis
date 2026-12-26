(ns is.simm.desktop.memory-fs-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.sandbox.mounts :as mounts]
            [dvergr.substrate.systems :as systems]
            [is.simm.desktop.memory-fs :as memory-fs]))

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
    (is (nil? (memory-fs/run-of (rctx/world))))
    (is (nil? (provider {:world (rctx/world)})) "a world that is no Run's asks again later")))

(deftest a-run-mounts-the-memories-its-world-holds-as-repositories
  (let [run {:run-id (random-uuid) :room-id :desk}
        provider (memory-fs/provider {:memories (fn [r] (when (= run r) [{:id "team" :native? true} {:id "absent"}]))})]
    (with-redefs [memory-fs/run-of (constantly run)
                  systems/has? (fn [_ sid] (= "simmis-memory-team" sid))]
      (is (= {"/memories/team" (mounts/repository "simmis-memory-team" {:working-directory? true :git-read? true})}
             (provider {:world ::run})))
      (testing "without Git for a Memory with hidden files, whose history has them"
        (is (= {"/memories/team" (mounts/repository "simmis-memory-team" {:working-directory? true :git-read? false})}
               ((memory-fs/provider {:memories (constantly [{:id "team" :native? true :git? false}])}) {:world ::run})))))))
