(ns is.simm.schema.crm-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [is.simm.schema.crm :as crm]
            [katzen.acset :as ac]))

(def plan (crm/plan crm/schema))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(deftest two-roles-one-person
  (let [{:keys [types asserted fields]} (get (crm/project plan crm/contacts) "a")]
    (is (= #{:customer :partner} asserted))
    (is (= #{:customer :partner :person :party} types))
    (is (= 1 (count (filter #(= :person/email (:name %)) fields))))
    (is (= #{:partner/status :customer/status}
           (set (map :name (filter #(= "Status" (:label %)) fields))))))
  (let [removed (update-in crm/contacts ["a" :roles] disj :customer)]
    (is (= :orphaned-value (refusal #(crm/project plan removed))))
    (is (= #{:party :person :partner}
           (get-in (crm/project plan (update-in removed ["a" :values] dissoc :customer/status))
                   ["a" :types]))))
  (is (= #{:party :person} (:types (crm/describe plan #{:person}))))
  (is (= #{:company :party} (:types (crm/describe plan #{:company})))))

(deftest relationship-targets-and-set-semantics
  (let [check #(refusal (fn [] (crm/project plan %)))]
    (is (= :invalid-value (check (assoc-in crm/contacts ["ab" :values :agreement/supplier] "a"))))
    (is (= :invalid-value (check (dissoc crm/contacts "b"))))
    (is (= :required (check (update-in crm/contacts ["ab" :values] dissoc :agreement/year))))
    (is (= :expected-set (check (assoc-in crm/contacts ["a" :values :partner/regions] ["BC"]))))))

(deftest one-logical-definition
  (is (= :cycle (refusal #(crm/plan (assoc-in crm/schema [:requires :party] #{:customer})))))
  (is (= :unknown-type (refusal #(crm/plan (assoc-in crm/schema [:requires :party] #{:unknown})))))
  (is (= :ambiguous-property
         (refusal #(crm/plan (assoc-in crm/schema [:attrs 0 :name] :person/email)))))
  (is (= :unsupported-scalar (refusal #(crm/plan (assoc-in crm/schema [:attrs 0 :codom] :Unsupported)))))
  (is (= (:bindings plan)
         (:bindings (crm/plan (assoc-in crm/schema [:attrs 0 :label] "Display name")))))
  (is (= :party (:codom (ac/hom-by-name (:native plan) (crm/ident :agreement/client)))))
  (is (= :many (:cardinality (ac/attr-by-name (:native plan) (crm/ident :partner/regions))))))

(deftest evolution
  (let [changed #(crm/plan (update-in crm/schema [:attrs 1] merge %))]
    (is (= #{} (crm/conflicts plan (changed {:label "Work email"}))))
    (is (= #{:person/email} (crm/conflicts plan (changed {:cardinality :many}))))
    (is (= #{:person/email} (crm/conflicts plan (changed {:codom :Long}))))
    (is (= :invalid-value
           (refusal #(crm/project plan (assoc-in crm/contacts ["b" :roles] #{:person})))))))

(deftest kinds-of-values
  (let [schema (-> crm/schema
                   (update :attr-types into [:Decimal :Date :Boolean])
                   (update :attrs into [{:name :agreement/fee :dom :agreement :codom :Decimal}
                                        {:name :agreement/ends :dom :agreement :codom :Date}
                                        {:name :agreement/signed :dom :agreement :codom :Boolean}
                                        {:name :agreement/stage :dom :agreement :codom :String
                                         :choices ["Draft" "Final"]}]))
        plan (crm/plan schema)
        with #(assoc-in crm/contacts ["ab" :values %1] %2)
        ok? (fn [k v] (nil? (refusal #(crm/project plan (with k v)))))]
    (doseq [[k good bad] [[:agreement/fee [12.50M 0M -3M] [12.5 "12.50" 1 1E+3M 0.12345678901M]]
                          [:agreement/ends ["2028-02-29"] ["2027-02-29" "29.02.2028" 20280229]]
                          [:agreement/signed [true false] ["true" nil]]
                          [:agreement/stage ["Draft"] ["Sent" ""]]]]
      (is (= [] (remove (partial ok? k) good)) k)
      (is (= [] (filter (partial ok? k) bad)) k))
    (is (= [:BigDec :String :Boolean]
           (map #(:codom (ac/attr-by-name (:native plan) (crm/ident %)))
                [:agreement/fee :agreement/ends :agreement/signed])))
    (doseq [choices [[] ["A" "A"] [""] "AB" ["A" 1]]]
      (is (= :invalid-field (refusal #(crm/plan (assoc-in crm/schema [:attrs 0 :choices] choices))))))
    (is (= :invalid-field (refusal #(crm/plan (assoc-in crm/schema [:attrs 5 :choices] ["1"])))))))

(defn -main []
  (System/exit (if (clojure.test/successful? (run-tests 'is.simm.schema.crm-test)) 0 1)))
