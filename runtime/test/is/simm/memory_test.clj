(ns is.simm.memory-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [is.simm.memory :as memory]))

(def cases [:cases :main])
(def studio [:research :main])
(def trial [:cases :trial])
(def catalog
  {:organization :firm
   :rooms {:legal {:default cases :links {cases {:generation 1 :ceiling memory/actions}}}
           :research {:default studio :links {studio {:generation 2 :ceiling memory/actions}
                                              cases {:generation 3 :ceiling #{:read}}
                                              trial {:generation 4 :ceiling #{:read :propose}}}}}})

(def scope
  {:organization :firm :actor :alex
   :grants (zipmap [[:legal cases] [:research studio] [:research cases] [:research trial]]
                   (repeat {:epoch 7 :revision :r1 :rights memory/actions}))})

(defn- reason [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(deftest navigation-and-defaults
  (is (= #{cases trial studio}
         (set (map :target (memory/paths catalog scope {:room :research})))))
  (is (= #{:legal :research}
         (set (map :room (memory/paths catalog scope {:memory :cases})))))
  (let [guest (update scope :grants select-keys [[:research cases]])
        visible (memory/paths catalog guest {:memory :cases})]
    (is (= [[:research cases #{:read} false]]
           (mapv (juxt :room :target :rights :default?) visible)))
    (is (= :denied (reason #(memory/admit catalog guest :research nil :read))))
    (is (= :denied (reason #(memory/admit catalog guest :legal cases :read)))))
  (is (empty? (memory/paths catalog (assoc scope :organization :other) {:room :legal})))
  (is (= :denied (reason #(memory/admit catalog scope :legal cases :fund))))
  (is (= :denied (reason #(memory/admit catalog scope :research trial :decide)))))

(deftest changed-default-never-redirects
  (let [basis (memory/admit catalog scope :research nil :propose)
        moved (assoc-in catalog [:rooms :research :default] cases)
        removed (-> moved (update-in [:rooms :research] dissoc :default)
                    (update-in [:rooms :research :links] dissoc cases))]
    (is (= studio (:target basis)))
    (is (= basis (memory/recheck! moved scope (edn/read-string (pr-str basis)))))
    (is (= cases (:target (memory/admit moved scope :research nil :read))))
    (is (= :denied (reason #(memory/admit moved scope :research nil :propose))))
    (is (= :denied (reason #(memory/admit removed scope :research nil :read))))
    (is (= basis (memory/recheck! removed scope basis)))))

(deftest path-specific-withdrawal-and-replacement
  (let [shared (memory/admit catalog scope :research cases :read)
        primary (memory/admit catalog scope :legal cases :propose)
        withdrawn (update-in catalog [:rooms :research :links] dissoc cases)
        restored (assoc-in withdrawn [:rooms :research :links cases] {:generation 5 :ceiling #{:read}})]
    (is (= :denied (reason #(memory/recheck! withdrawn scope shared))))
    (is (= :stale (reason #(memory/recheck! restored scope shared))))
    (is (= primary (memory/recheck! restored scope primary)))
    (is (= :denied (reason #(memory/recheck! catalog (assoc-in scope [:grants [:legal cases] :rights] #{:read}) primary))))
    (doseq [changed [(assoc scope :actor :other)
                     (assoc-in scope [:grants [:legal cases] :epoch] 8)
                     (assoc-in scope [:grants [:legal cases] :revision] :r2)]]
      (is (= :stale (reason #(memory/recheck! catalog changed primary)))))))
