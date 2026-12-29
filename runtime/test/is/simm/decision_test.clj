(ns is.simm.decision-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.decision :as decision]))

(def ^:private ready {:status :open :seen "b" :tip "b" :merge {:state :ready} :agrees? true})
(defn- needs [subject] (mapv :need (decision/missing subject)))

(deftest what-is-missing
  (testing "the yes of somebody who may agree is all that a good proposal needs"
    (is (= [{:need :agreement :yours? true}] (decision/missing ready)))
    (is (nil? (decision/refusal ready))))
  (testing "somebody else reads who can agree"
    (let [theirs (assoc ready :agrees? false :people ["Sam"])]
      (is (= [{:need :agreement :yours? false :people ["Sam"]}] (decision/missing theirs)))
      (is (= :denied (decision/refusal theirs)))))
  (testing "nothing is missing once it is decided, and it is not decided again"
    (doseq [status [:accepted :rejected :withdrawn :done :declined]]
      (is (nil? (decision/missing (assoc ready :status status))))
      (is (= :decided (decision/refusal (assoc ready :status status))))))
  (testing "what stands in the way comes before the agreement"
    (doseq [[reason need change]
            [[:stale :version {:tip "c"}]
             [:parent :parent {:parent {:title "First" :status :open}}]
             [:parent :parent {:parent {:title "First" :status :rejected}}]
             [:conflict :conflict {:merge {:state :conflict :reason :conflict :paths ["A.md"]}}]
             [:merged :commits {:merge {:state :merged}}]
             [:steps :steps {:steps [{:says "Lend Drill" :problem "It is already on loan."}]}]
             [:managed :contents {:merge {:state :refused :reason :managed :paths ["Schema/managed.edn"]}}]
             [:checks :checks {:merge {:state :refused :reason :checks :results [{:id :tests :required true :status :failed}]}}]]
            :let [subject (merge ready change)]]
      (is (= [need :agreement] (needs subject)))
      (is (= reason (decision/refusal subject)))
      (is (= reason (decision/refusal (assoc subject :agrees? false))) "It would not help if somebody else agreed.")))
  (testing "a draft has to be proposed before somebody can agree to it"
    (is (= [:proposal :agreement] (needs (assoc ready :status :draft))))
    (is (= :draft (decision/refusal (assoc ready :status :draft)))))
  (testing "a parent that was accepted is no obstacle"
    (is (nil? (decision/refusal (assoc ready :parent {:title "First" :status :accepted})))))
  (testing "everything is listed, in the order in which one can do it"
    (is (= [:version :parent :conflict :agreement]
           (needs (assoc ready :tip "c" :parent {:status :open} :merge {:state :conflict}))))))

(deftest checks-that-wait-for-the-acceptance
  (let [with (fn [required status final?]
               (decision/refusal (assoc ready :final? final? :merge {:state :ready :results [{:id :build :required required :status status}]})))]
    (is (nil? (with true :pending false)) "The page can offer it: they run when somebody accepts.")
    (is (= :checks (with true :pending true)))
    (is (= :checks (with true :timeout true)))
    (is (nil? (with true :passed true)))
    (is (nil? (with false :failed true)) "An advisory check never blocks.")))

(deftest an-action-needs-only-a-yes
  (is (= [{:need :agreement :yours? true}] (decision/missing {:status :open :agrees? true})))
  (is (= :denied (decision/refusal {:status :open})))
  (is (= :decided (decision/refusal {:status :done :agrees? true}))))
