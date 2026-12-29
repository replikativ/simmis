(ns is.simm.desktop.study-review-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-server :as git]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.study-review :as review]
            [is.simm.simulation.evaluation :as e]
            [is.simm.simulation.evaluation-test :refer [forecast evidence]]))

(defn- submit! [h owner path text]
  (let [conn ((:file-conn h) c/memory)
        p (git/propose! h owner c/memory
                        {:room c/room :branch (c/id) :message "Check the gate"
                         :author (files/author conn owner) :from {:revision (files/head conn)}
                         :files {path (.getBytes text "UTF-8")}})]
    {:memory c/memory :proposal (:id p) :version (:version p) :tip (:tip p) :path path}))

(defn- decide! [h actor pin decision]
  (is (:receipt (ops/invoke! h actor :decide-proposal
                             (merge (select-keys pin [:memory :proposal :tip])
                                    {:command (c/id) :decision decision})))))

(deftest review-belongs-to-two-exact-decisions
  (c/with-rooms {}
    (fn [{:keys [open owner]}]
      (let [pins (atom nil)]
        (open
         (fn [h]
           (let [pin (submit! h owner "Forecast.md" (e/forecast-page forecast))
                 early (submit! h owner "Early.md"
                                (review/comparison-page {:id (:proposal pin) :tip (:tip pin)}
                                                        (e/score forecast evidence)))
                 reads (atom 0)
                 read! #(do (swap! reads inc) evidence)
                 evaluate #(review/evaluate! h owner %1 %2 read!)
                 check #(review/checked! h owner pin % forecast read!)]
             (is (thrown? Exception (evaluate pin forecast)))
             (decide! h owner pin "accepted")
             (is (thrown? Exception (evaluate (assoc pin :tip "wrong") forecast)))
             (is (thrown? Exception (evaluate pin (e/freeze (assoc forecast :result-id "changed")))))
             (is (thrown? Exception (review/evaluate! h (c/id) pin forecast read!)))
             (is (zero? @reads))
             (decide! h owner early "accepted")
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"before opening" (check early)))
             (let [page (:page (evaluate pin forecast))
                   rejected (submit! h owner "Rejected.md" page)]
               (decide! h owner rejected "rejected")
               (is (thrown? Exception (check rejected)))
               (let [edited (submit! h owner "Edited.md" (str page "extra"))]
                 (decide! h owner edited "accepted")
                 (is (thrown? Exception (check edited))))
               (let [review (submit! h owner "Review.md" page)]
                 (is (thrown? Exception (check review)))
                 (decide! h owner review "accepted")
                 (is (:checked? (check review)))
                 (is (thrown? Exception (check (assoc review :version 2))))
                 (is (thrown? Exception (review/checked! h owner pin review forecast
                                                        #(assoc evidence :revision "r3"))))
                 (reset! pins [pin review]))))))
        (open (fn [h]
                (let [[pin review] @pins]
                  (is (= (:id (e/score forecast evidence))
                         (:comparison (review/checked! h owner pin review forecast (constantly evidence))))))))))))
