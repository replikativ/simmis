(ns is.simm.desktop.access-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.mcp :as mcp]))

(defn- host []
  {:owner "owner" :operator "operator"
   :people {"owner" "Reviewer" "reader" "Reader" "operator" "Operator"}
   :state (atom ops/initial) :delivery {:closed? (atom false)}})

(deftest every-command-has-a-known-action-and-an-authenticated-caller
  (let [desk (host)
        enrolled (keys (:people desk))
        tools (into #{} (mapcat #(map :name (ops/available-tools desk %))) enrolled)]
    (is (empty? (ops/available-tools desk nil)))
    (is (= {:error :denied} (ops/invoke! desk "owner" :unknown {})))
    (is (not (ops/can? desk "owner" :unknown)))
    (doseq [[op [_ action]] (ops/catalog)]
      (testing (name op)
        (is (contains? #{:signed-in :read :contribute :admin :assess :decide :manage-agents :manage-policy} action))
        (is (tools (str "simmis_" (name op))))
        (is (= {:error :denied} (ops/invoke! desk nil op {})))
        (is (= {:error :denied} (ops/invoke! desk "unenrolled" op {})))
        (when (#{:admin :assess :decide :manage-agents :manage-policy} action)
          (is (= {:error :denied} (ops/invoke! desk "reader" op {}))))))))

(deftest discovery-is-never-a-grant
  (let [desk (host)
        session (mcp/session desk "reader")
        names #(set (map :name @(:tool-defs session)))
        refresh #(mcp/handle! session {:jsonrpc "2.0" :id 1 :method "tools/list" :params {}})]
    (is (contains? (names) "simmis_workspace"))
    (is (not (contains? (names) "simmis_grant-policy")))
    (swap! (:state desk) assoc-in [:relationships "reader" "direct"] {:active false :revision 1})
    (is (= :denied (:error (ops/invoke! desk "reader" :workspace {}))))
    (refresh)
    (is (= #{"simmis_rooms" "simmis_search" "simmis_briefing"} (names)))
    (is (= {:rows []} (ops/invoke! desk "reader" :briefing {})))
    (is (= [] (:groups (ops/invoke! desk "reader" :search {:query "team"}))))
    (swap! (:state desk) assoc-in [:relationships "reader" "organization"] {:active false :revision 2})
    (is (= :denied (:error (ops/invoke! desk "reader" :briefing {}))))
    (refresh)
    (is (empty? (names)))
    (is (= :denied (:error (ops/invoke! desk "reader" :search {:query "team"}))))))

(deftest shared-write-is-not-room-administration
  (let [studio (-> (host) (assoc :people {"owner" "Reviewer"}))
        desk (assoc (host) :studio studio)
        catalog (directory/change (directory/seed "owner")
                                  {:op :link-memory :basis 0 :destination "team"
                                   :memory "studio" :mode "attach" :permission "write"})]
    (swap! (:state studio) assoc :catalog catalog)
    (let [names (set (map :name (ops/available-tools desk "reader")))]
      (is (= ["team"] (ops/visible-rooms desk "reader")))
      (is (names "simmis_save-file"))
      (doseq [op [:evaluate :git-status :git-sync]]
        (is (not (names (str "simmis_" (name op)))))
        (is (= :denied (:error (ops/invoke! desk "reader" op {:room "team"}))))))
    (swap! (:state desk) assoc-in [:relationships "reader" "direct"] {:active false :revision 1})
    (is (empty? (ops/visible-rooms desk "reader")))))
