(ns is.simm.desktop.access-test
  "Every command, for every kind of person. Access that ends stays ended."
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]))

(def ^:private managing #{:admin :assess :decide :manage-agents :manage-policy :manage-people})

(defn- change! [conn actor request]
  (organization/change! conn (parse-uuid actor) (assoc request :command (random-uuid))))

(defn- closed?
  "Refused, either for the person or for the incomplete arguments. Never answered."
  [reply]
  (and (= [:error] (keys reply)) (contains? #{:denied :invalid} (:error reply))))

(deftest every-command-has-a-known-action-and-an-authenticated-caller
  (c/with-rooms {:peers ["Member" "Stranger"]}
    (fn [{owner :owner [member stranger] :peers :keys [open organization]}]
      (change! organization owner {:op :remove-member :room (parse-uuid c/room) :person (parse-uuid stranger)})
      (open
       (fn [host]
         (let [tools (into #{} (mapcat #(map :name (ops/available-tools host %))) [owner member])]
           (is (empty? (ops/available-tools host nil)))
           (is (= {:error :denied} (ops/invoke! host owner :unknown {})))
           (doseq [[op [_ action]] (ops/catalog)]
             (testing (name op)
               (is (contains? (into managing [:signed-in :read :contribute :ask :create-room :create-memory]) action))
               (is (tools (str "simmis_" (name op))))
               (is (= {:error :denied} (ops/invoke! host nil op {:room c/room})))
               (is (= {:error :denied} (ops/invoke! host (c/id) op {:room c/room})) "someone unknown here")
               (when (contract/room-required op)
                 (is (closed? (ops/invoke! host owner op {})) "no room named")
                 (is (closed? (ops/invoke! host owner op {:room (c/id)})) "no such room")
                 (is (closed? (ops/invoke! host stranger op {:room c/room})) "not in this room"))
               (when (= :ask action)
                 (is (closed? (ops/invoke! host member op {:room c/room :agent (c/id) :command (c/id) :run (c/id) :text "Hi"}))
                     "no agent the owner opened to them"))
               (when (managing action)
                 (is (closed? (ops/invoke! host member op {:room c/room})) "not theirs to manage"))))))))))

(deftest discovery-is-never-a-grant
  (c/with-rooms {:peers ["Reader"]}
    (fn [{owner :owner [reader] :peers :keys [open organization]}]
      (open
       (fn [host]
         (let [session (mcp/session host reader)
               names #(set (map :name @(:tool-defs session)))
               refresh #(mcp/handle! session {:jsonrpc "2.0" :id 1 :method "tools/list" :params {}})
               read! (c/as host reader)]
           (is (contains? (names) "simmis_workspace"))
           (is (not (contains? (names) "simmis_add-person")))
           (is (not (:error (read! :workspace {}))))
           (testing "out of the room, still in the organization"
             (change! organization owner {:op :remove-member :room (parse-uuid c/room) :person (parse-uuid reader)})
             (is (= :denied (:error (read! :workspace {}))))
             (refresh)
             (is (= {:rows []} (read! :briefing {})))
             (is (= [] (:groups (read! :search {:query "project"})))))
           (testing "suspended"
             (change! organization owner {:op :set-status :person (parse-uuid reader) :status :suspended})
             (refresh)
             (is (empty? (names)))
             (doseq [[op args] {:briefing {} :rooms {} :search {:query "project"} :create-room {:command (c/id) :title "Mine"}}]
               (is (= :denied (:error (read! op args))))))))))))

(deftest withdrawal-survives-a-lost-reply
  (c/with-rooms {:peers ["Colleague"]}
    (fn [{owner :owner [peer] :peers :keys [open]}]
      (let [args {:command (c/id) :room c/room :person peer}
            change! organization/change!]
        (open
         (fn [host]
           (is (= :denied (:error (ops/invoke! host peer :remove-member (assoc args :person owner)))))
           (is (= :invalid (:error (ops/invoke! host peer :workspace {:room c/room :actor owner}))))
           (with-redefs [organization/change! (fn [& all] (apply change! all) (throw (ex-info "lost reply" {})))]
             (is (= :unavailable (:error (ops/invoke! host owner :remove-member args)))))
           (is (not (access/can? host peer :read)))
           (is (access/can? host owner :read))))
        (open
         (fn [host]
           (is (= :denied (:error (ops/invoke! host peer :workspace {:room c/room}))))
           (is (:receipt (ops/invoke! host owner :remove-member args)) "repeating it only confirms it")
           (is (= :conflict (:error (ops/invoke! host owner :remove-member (assoc args :person owner)))))))))))

(deftest a-detached-memory-is-closed-at-once
  (c/with-rooms {:rooms [c/room c/other-room]}
    (fn [{:keys [owner open]}]
      (let [link {:destination c/other-room :memory c/memory :mode "attach" :command (c/id)}
            detach (assoc link :mode "detach" :command (c/id))
            generation #(some (fn [m] (when (= c/memory (:id m)) (:generation m))) (:memories (c/entry % owner c/other-room)))
            path (atom nil) change! organization/change!]
        (open
         (fn [host]
           (let [invoke (partial ops/invoke! host owner)]
             (is (:receipt (invoke :link-memory link)))
             (reset! path {:room c/other-room :memory c/memory :generation (generation host)})
             (is (not (:error (invoke :files @path))))
             (with-redefs [organization/change! (fn [& all] (apply change! all) (throw (ex-info "lost reply" {})))]
               (is (= :unavailable (:error (invoke :link-memory detach)))))
             (is (= :denied (:error (invoke :files @path))))
             (is (nil? (generation host))))))
        (open
         (fn [host]
           (is (:receipt (ops/invoke! host owner :link-memory detach)))
           (is (= :denied (:error (ops/invoke! host owner :files @path))))
           (is (:receipt (ops/invoke! host owner :link-memory (assoc link :command (c/id)))))
           (is (= :stale (:error (ops/invoke! host owner :files @path))) "attached again is a new attachment")))))))
