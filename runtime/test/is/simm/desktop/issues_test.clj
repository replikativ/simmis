(ns is.simm.desktop.issues-test
  "Who may do what to an issue, and who sees it."
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.operations :as ops]))

(defn- in-room [host actor room] (some #(when (= room (:room %)) %) (:rooms (ops/invoke! host actor :issues {}))))
(defn- issue [host actor room id] (some #(when (= id (:id %)) %) (:rows (in-room host actor room))))
(defn- on [host actor room id args] (merge {:room room :issue id :basis (:version (issue host actor room id))} args))

(deftest an-issue-from-raising-to-done
  (c/with-company
    (fn [{:keys [admin open]}]
      (let [ids (atom nil)]
        (open
          (fn [host]
            (let [sam (c/add-person! host admin "Sam") kim (c/add-person! host admin "Kim") lee (c/add-person! host admin "Lee")
                  room (c/room! host sam "Launch") agent (c/id) id (c/id) raise {:command id :room room :title "Answer Birke" :due "2027-01-08"}]
              (reset! ids {:sam sam :room room :id id})
              (doseq [p [kim]] (do! host sam :add-member {:room room :person p}))
              (do! host sam :add-agent {:command agent :room room :basis (:agent-version (ops/invoke! host sam :workspace {:room room}))
                                        :name "Mira" :handle "mira" :persona "researcher" :policy "contextual"})
              (do! host sam :raise-issue raise)
              (testing "it is a card in the room, once, and only people of the room see it"
                (do! host sam :raise-issue raise)
                (is (= [["Answer Birke" id]] (mapv (juxt :text (comp :id :issue)) (:chat (ops/invoke! host kim :workspace {:room room})))))
                (is (= ["todo" "2027-01-08" "Sam"] ((juxt :stage :due (comp :name :by)) (issue host kim room id))))
                (is (nil? (in-room host lee room)))
                (is (nil? (in-room host admin room)))
                (is (= #{"Sam" "Kim" "Mira"} (set (map :name (:who (in-room host sam room)))))))
              (testing "only people and assistants of the room can be asked, by real days"
                (is (= :invalid (refused host sam :change-issue (on host sam room id {:owner lee}))))
                (is (= :invalid (refused host sam :change-issue (on host sam room id {:due "2027-02-30"}))))
                (is (= :denied (refused host lee :change-issue (on host sam room id {:owner sam})))))
              (let [before (on host kim room id {:owner kim :helpers [agent kim]})]
                (do! host kim :change-issue before)
                (is (= ["doing" "Kim" ["Mira"]] ((juxt :stage (comp :name :owner) #(mapv :name (:helpers %))) (issue host sam room id))))
                (is (= :stale (refused host sam :change-issue before)))
                (do! host sam :change-issue (on host sam room id {:owner kim}))
                (is (= [:raise-issue :change-issue] (map :op (:log (issue host sam room id)))) "choosing the same again is not news"))
              (testing "whoever is responsible says it is solved, whoever raised it agrees"
                (do! host kim :settle-issue (on host kim room id {:answer "solved"}))
                (is (= ["review" [] ["agreed" "reopened"]]
                       [(:stage (issue host sam room id)) (:can (issue host kim room id)) (:can (issue host sam room id))]))
                (is (= :denied (refused host kim :settle-issue (on host kim room id {:answer "agreed"}))))
                (do! host sam :settle-issue (on host sam room id {:answer "reopened" :note "The price is missing"}))
                (is (= ["doing" "The price is missing"] ((juxt :stage (comp :note peek :log)) (issue host kim room id))))
                (do! host kim :settle-issue (on host kim room id {:answer "solved"}))
                (do! host sam :settle-issue (on host sam room id {:answer "agreed"}))
                (is (= "done" (:stage (issue host kim room id))))
                (is (= :invalid (refused host kim :change-issue (on host kim room id {:title "Else"})))))
              (testing "an assistant's issue is closed by the person who raised it"
                (let [other (c/id)]
                  (do! host sam :raise-issue {:command other :room room :title "Compare hosting" :owner agent})
                  (is (= :denied (refused host kim :settle-issue (on host kim room other {:answer "solved"}))))
                  (do! host sam :settle-issue (on host sam room other {:answer "solved"}))
                  (is (= "done" (:stage (issue host sam room other))))))
              (testing "a post becomes the issue, and is one only once"
                (let [post (get-in (do! host kim :post {:room room :text "The door sticks"}) [:receipt :message]) door (c/id)]
                  (do! host sam :raise-issue {:command door :room room :title "Repair the door" :message post})
                  (is (= post (:message (issue host sam room door))))
                  (is (= :conflict (refused host sam :raise-issue {:room room :title "Again" :message post})))
                  (is (= 3 (count (:chat (ops/invoke! host sam :workspace {:room room})))))
                  (testing "and the owner of the room decides once who raised it has left"
                    (let [hers (c/id)]
                      (do! host kim :raise-issue {:command hers :room room :title "Order chairs" :owner sam})
                      (do! host sam :remove-member {:room room :person kim})
                      (is (= ["solved"] (:can (issue host sam room hers))))
                      (do! host sam :settle-issue (on host sam room hers {:answer "solved"}))
                      (is (= ["done" "Kim"] ((juxt :stage (comp :name :by)) (issue host sam room hers)))))))))))
        (testing "it is all there after a restart"
          (open (fn [host]
                  (let [{:keys [sam room id]} @ids]
                    (is (= ["done" 6] ((juxt :stage (comp count :log)) (issue host sam room id))))
                    (is (= 4 (count (:chat (ops/invoke! host sam :workspace {:room room})))))))))))))
