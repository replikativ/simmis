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

(defn -main []
  (System/exit (if (clojure.test/successful? (run-tests 'is.simm.schema.crm-test)) 0 1)))
