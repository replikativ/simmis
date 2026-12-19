(ns is.simm.desktop.memory-fs-test
  (:require [clojure.test :refer [deftest is testing]]
            [dvergr.runtime.ctx :as rctx]
            [is.simm.desktop.memory-fs :as memory-fs]
            [muschel.fs :as fs]
            [muschel.fs.virtual :as virtual]))

(deftest every-operation-is-checked-when-it-happens
  (let [rights (atom #{:read})
        mounted (memory-fs/guarded "team" (virtual/make {"/Intake.md" "# Intake"}) #(contains? @rights %))
        refused (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))]
    (testing "a read right reads, a write needs the propose right"
      (is (= "# Intake" (fs/read-file mounted "/Intake.md")))
      (is (= "Memory team is read-only for this Run"
             (refused #(fs/write-string! mounted "/Intake.md" "changed" false))))
      (is (= "# Intake" (fs/read-file mounted "/Intake.md"))))
    (testing "a right granted later is used at once"
      (swap! rights conj :propose)
      (is (fs/write-string! mounted "/Intake.md" "changed" false))
      (is (= "changed" (fs/read-file mounted "/Intake.md"))))
    (testing "a right revoked during a Run stops the next operation"
      (reset! rights #{})
      (is (= "Memory team is not readable by this Run" (refused #(fs/read-file mounted "/Intake.md"))))
      (is (= "Memory team is not readable by this Run" (refused #(fs/list-dir mounted "/")))))))

(deftest only-run-worlds-mount-memories
  (let [provider (memory-fs/provider (fn [_] (throw (ex-info "not asked" {}))))]
    (is (nil? (memory-fs/run-of (rctx/world))))
    (is (nil? (provider {:world (rctx/world)})) "a world that is no Run's asks again later")))
