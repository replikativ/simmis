(ns is.simm.desktop.messages-test
  "Who may change or delete a message, and that the old text is not given out."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.operations :as ops]))

(deftest authors-change-and-owners-delete
  (c/with-company
    (fn [{:keys [admin open]}]
      (let [kept (atom nil)]
        (open
          (fn [host]
            (let [sam (c/add-person! host admin "Sam") kim (c/add-person! host admin "Kim") lee (c/add-person! host admin "Lee")
                  room (c/room! host sam "Launch")
                  _ (do! host sam :add-member {:room room :person kim})
                  look (fn [who] (:chat (ops/invoke! host who :workspace {:room room})))
                  row (fn [who id] (some #(when (= id (:id %)) %) (look who)))
                  said (fn [who args] (get-in (do! host who :post (merge {:room room} args)) [:receipt :message]))
                  found (fn [who word] (seq (mapcat :messages (:groups (ops/invoke! host who :search {:query word})))))
                  everything #(pr-str (look sam) (ops/invoke! host sam :message-history {:room room})
                                      (ops/invoke! host sam :briefing {}) (ops/invoke! host kim :calendar {:room room}))
                  command (c/id)
                  hers (said kim {:command command :text "The card is zebra 4111"})
                  reply (said sam {:text "Noted" :reply hers})
                  his (said sam {:text "Launch on Friday"})]
              (testing "authors change their own, the owner of the room deletes any, others nothing"
                (is (= [#{:edit :delete} #{:delete} nil #{:edit :delete}]
                       [(:may (row kim hers)) (:may (row sam hers)) (:may (row kim his)) (:may (row sam his))]))
                (is (= :denied (refused host sam :change-message {:room room :message hers :text "Mine now"})))
                (is (= :denied (refused host kim :change-message {:room room :message his :delete true})))
                (is (= :denied (refused host lee :change-message {:room room :message his :delete true})))
                (is (= :invalid (refused host kim :change-message {:room room :message hers})))
                (is (= :missing (refused host kim :change-message {:room room :message (c/id) :delete true}))))
              (is (found sam "zebra"))
              (testing "a corrected message is what everybody reads and finds"
                (do! host kim :change-message {:room room :message hers :text "The card is in the safe"})
                (is (= ["The card is in the safe" true] ((juxt :text (comp some? :edited)) (row sam hers))))
                (is (= "The card is in the safe" (get-in (ops/invoke! host sam :workspace {:room room :thread hers}) [:root :text])))
                (is (not (str/includes? (everything) "zebra")))
                (is (nil? (found sam "zebra")))
                (is (found sam "safe")))
              (testing "sending the original again does not bring it back"
                (do! host kim :post {:room room :command command :text "The card is zebra 4111"})
                (is (= "The card is in the safe" (:text (row sam hers)))))
              (testing "a deleted one keeps its place in the conversation, and can't be changed any more"
                (do! host sam :change-message {:room room :message hers :delete true})
                (is (= [conversation/deleted nil true] ((juxt :text :may (comp some? :deleted)) (row kim hers))))
                (is (= hers (:reply (row kim reply))))
                (is (nil? (found sam "safe")))
                (is (= :denied (refused host kim :change-message {:room room :message hers :text "Again"}))))
              (reset! kept {:sam sam :room room :hers hers}))))
        (testing "it stays that way after a restart"
          (open (fn [host]
                  (let [{:keys [sam room hers]} @kept]
                    (is (= conversation/deleted (:text (some #(when (= hers (:id %)) %) (:chat (ops/invoke! host sam :workspace {:room room}))))))))))))))

(deftest assistants-go-on-from-the-new-text
  (let [s {:trigger-run {"q" "r"} :turns {"r" {:text "old question" :answer "old answer" :response "a"}}}
        s (-> s (conversation/change {:message "q" :text "new question" :actor "kim" :at 1})
              (conversation/change {:message "a" :actor "sam" :at 2}))]
    (is (= {:text "new question" :answer conversation/deleted :response "a"} (get-in s [:turns "r"])))
    (is (= {"q" {:at 1 :by "kim"} "a" {:at 2 :by "sam" :deleted? true}} (:changed s)))))

(deftest only-the-message-itself-is-forgotten
  (let [text "What does the hall cost?" now "Never mind" forget #(conversation/forget-in-row % "q1" "r1" text now)]
    (is (= {:op :ask-model :trigger "q1" :run "r9" :text now :intent {:text now}}
           (forget {:op :ask-model :trigger "q1" :run "r9" :text text :intent {:text text}})))
    (is (= {:op :model-result :run "r1" :result {:answer now}} (forget {:op :model-result :run "r1" :result {:answer text}})))
    (is (= {:maintenance {:posts [{:id "q1" :text now} {:id "q2" :text text}]}}
           (forget {:maintenance {:posts [{:id "q1" :text text} {:id "q2" :text text}]}})))
    (testing "a batch is asked by the last of its sources"
      (is (= {:trigger "q1" :maintenance {:posts [{:id "q2" :text text} {:id "q1" :text now}]}}
             (forget {:trigger "q1" :maintenance {:posts [{:id "q2" :text text} {:id "q1" :text text}]}}))))
    (doseq [other [{:op :ask-model :trigger "q2" :run "r2" :text text :intent {:text text}}
                   {:op :model-result :run "r2" :result {:answer text}}]]
      (is (= other (forget other)) "somebody else said the same"))))
