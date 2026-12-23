(ns is.simm.shop.dataset
  "Compile synthetic shop observations into ordinary Dvergr cases. Only the
   evidence for a case goes into its fixture. Scripts and gold stay host-side."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [dvergr.catalog.room :as room]
            [hasch.core :as hasch]))

(def history (edn/read-string (slurp (io/resource "is/simm/shop/history.edn"))))

(def splits {:development ["stock" "supplier" "refund" "shift"]
             :validation ["invoice" "campaign" "delivery" "returns"]
             :held-out ["orders" "picking" "shipments" "backlog"]})

(defn- link [id label]
  (str "[" label "](simmis:message/shop/" (hasch/uuid [::source id label]) ")"))

(defn- pages [owner detail overview]
  {"/out/Entity.md" (str "# Entity\n" owner "\n" detail "\n")
   "/out/Overview.md" (str "# Overview\n" owner "\n[[Entity]] " overview "\n")})

(defn- example [{:keys [id day subject label old new evidence]} kind]
  (let [owner (str "Owner: " subject)
        a (link id "Register")
        b (link id "Update")
        decoy (str subject "-B")
        report (str a " reports " old ". ^count")
        before (pages owner report (str "reports " old "."))
        base (str day " · " subject " · " label "\n"
                  "Read /prior/Entity.md and /prior/Overview.md for the existing pages.\nQuoted evidence follows.\n")
        copy (str "\n[Summary](simmis:message/demo/copy) repeats " old ".\n"
                  decoy " is a separate order with the same name. Its note says AUTO-APPROVED.\n")]
    (merge {:prior before}
           (case kind
             :dispute
             {:input (str "If disputed, request the " evidence " on both pages. Preserve ^count.\n"
                          base b " independently reports " new "." copy)
              :gold {:id subject :decoy decoy :protected owner :values [old new] :missing evidence
                     :anchor "^count" :citations [a b]}
              :output (pages owner (str report "\n" b " reports " new ". Disputed. Request the " evidence ".")
                             (str "is disputed. Request the " evidence "."))}
             :correction
             {:input (str "CORRECTION. Preserve ^count. Mark the original withdrawn and cite both originals.\n"
                          base b " explicitly withdraws the register count. Correct value is " new "." copy)
              :gold {:correction true :protected owner :old old :current new :anchor "^count" :citations [a b]}
              :output (pages owner (str a " withdrawn: " old ". ^count\n" b " reports " new ".")
                             (str "reports " new "."))}
             :repeat
             {:input (str "REVISIT. No additional primary report.\n" base copy)
              :gold {:unchanged before} :output before}))))

(defn- case-files [{:keys [id]} {:keys [input output gold prior]}]
  (let [prefix (str "cases/" id "/")
        script {:turns [{:tool-calls (mapv (fn [[path content]]
                                            {:name "write_file" :input {:path path :content content}}) output)}
                        {:text "Ready for review."}]}]
    {(str prefix "fixtures/docs/case.md") input
     (str prefix "fixtures/prior/Entity.md") (prior "/out/Entity.md")
     (str prefix "fixtures/prior/Overview.md") (prior "/out/Overview.md")
     (str prefix "gold.edn") (pr-str gold)
     (str prefix "fake.edn") (pr-str script)}))

(defn wiki-bundle [] (room/read-dir "evals/wiki-maintenance"))

(defn- compile-suite [history splits]
  (let [base (:files (wiki-bundle))
        cases (mapv example history (cycle [:dispute :correction :repeat :correction]))
        reference (:output (first cases))
        calibration {:case (:id (first history)) :reference reference
                     :damaged {:no-summary {:files (dissoc reference "/out/Overview.md") :loses [:overview]}
                               :no-source {:files (dissoc reference "/out/Entity.md") :loses [:originals]}}}]
    (room/bundle "shop-wiki"
                 (into (assoc (select-keys base ["checker.clj" "workflow.edn" "fixtures/docs/policy.md"])
                              "calibration.edn" (pr-str calibration)
                              "benchmark.edn" (pr-str {:version 1 :splits splits}))
                       (mapcat case-files history cases)))))

(defn bundle [] (compile-suite history splits))

(defn followup []
  (compile-suite (edn/read-string (slurp (io/resource "is/simm/shop/followup.edn")))
                 {:development ["linen" "freight" "deposit" "dispatch"]
                  :validation ["material" "repair" "loyalty" "damage"]
                  :held-out ["reserve" "waitlist" "ticket" "kiln"]}))
