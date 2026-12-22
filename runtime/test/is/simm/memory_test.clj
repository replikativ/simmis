(ns is.simm.memory-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is]]
            [is.simm.memory :as memory]))

(def cases [:cases :main])
(def studio [:research :main])
(def trial [:cases :trial])
(def catalog
  (-> (memory/catalog :firm)
      (memory/attach :legal cases memory/actions)
      (memory/attach :research studio memory/actions)
      (memory/attach :research cases #{:read})
      (memory/attach :research trial #{:read :propose})))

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
  (is (= :unattached (reason #(memory/default-to catalog :legal trial))))
  (is (= :invalid (reason #(memory/attach catalog :legal trial #{:read :fund}))))
  (is (= :denied (reason #(memory/admit catalog scope :legal cases :fund))))
  (is (= :denied (reason #(memory/admit catalog scope :research trial :decide)))))

(deftest changed-default-never-redirects
  (let [basis (memory/admit catalog scope :research nil :propose)
        moved (memory/default-to catalog :research cases)
        removed (memory/detach moved :research cases)]
    (is (= studio (:target basis)))
    (is (= basis (memory/recheck! moved scope (edn/read-string (pr-str basis)))))
    (is (= cases (:target (memory/admit moved scope :research nil :read))))
    (is (= :denied (reason #(memory/admit moved scope :research nil :propose))))
    (is (= :denied (reason #(memory/admit removed scope :research nil :read))))
    (is (= basis (memory/recheck! removed scope basis)))))

(deftest path-specific-withdrawal-and-replacement
  (let [shared (memory/admit catalog scope :research cases :read)
        primary (memory/admit catalog scope :legal cases :propose)
        withdrawn (memory/detach catalog :research cases)
        restored (memory/attach withdrawn :research cases #{:read})]
    (is (= :denied (reason #(memory/recheck! withdrawn scope shared))))
    (is (= :stale (reason #(memory/recheck! restored scope shared))))
    (is (= primary (memory/recheck! restored scope primary)))
    (is (= :denied (reason #(memory/recheck! catalog (assoc-in scope [:grants [:legal cases] :rights] #{:read}) primary))))
    (doseq [changed [(assoc scope :actor :other)
                     (assoc-in scope [:grants [:legal cases] :epoch] 8)
                     (assoc-in scope [:grants [:legal cases] :revision] :r2)]]
      (is (= :stale (reason #(memory/recheck! catalog changed primary)))))))
