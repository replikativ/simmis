(ns is.simm.rooms.review-test
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [dvergr.room.resident :as resident]
            [is.simm.rooms.host :as rooms]))

(deftest a-review-follows-the-current-assignment-across-runs
  (let [cfg {:store {:backend :memory :id (random-uuid)} :value-caps :default
             :keep-history? false :schema-flexibility :write}
        _ (d/create-database cfg)
        conn (d/connect cfg)
        opts (assoc (rooms/resident :review (rooms/source :review) {} nil)
                    :initial {} :revision :v1 :storage {:conn conn :workflow (random-uuid)})
        first-run (random-uuid) second-run (random-uuid)
        a {:op :assign :id (random-uuid) :run first-run :basis "before"}
        b {:op :assign :id (random-uuid) :run second-run :basis "after" :request (:id a)}
        event (fn [assignment op] {:id (random-uuid) :op op :run (:run assignment)
                                    :basis (:basis assignment) :request (:id assignment)})
        ack (event b :ack)
        verdict (assoc (event b :verdict) :verdict :pass)]
    (try
      (let [session (resident/open! opts)
            step #(resident/step! session %)]
        (try
          (is (= :assigned (step a)))
          (is (= :acknowledged (step (event a :ack))))
          (is (= :assigned (step b)))
          (is (= :stale (step (assoc (event a :verdict) :verdict :pass))))
          (is (= :stale (step (assoc ack :run first-run :id (random-uuid)))))
          (is (= :stale (step (assoc ack :basis "before" :id (random-uuid)))))
          (is (= :out-of-order (step (assoc verdict :id (random-uuid)))))
          (is (= :acknowledged (step ack)))
          (finally (resident/close! session))))
      (testing "a new supervisor opens the same review without reissuing a request"
        (let [session (resident/open! opts)
              step #(resident/step! session %)]
          (try
            (is (= :acknowledged (step ack)))
            (is (= 8 (:position (resident/observe session))))
            (is (= :pass (step verdict)))
            (is (= :pass (step verdict)))
            (is (= 9 (:position (resident/observe session))))
            (is (= :out-of-order (step (assoc verdict :id (random-uuid) :verdict :revise))))
            (is (= :cancelled (step {:id (random-uuid) :op :cancel})))
            (is (= :closed (step (assoc a :id (random-uuid)))))
            (finally (resident/close! session)))))
      (finally (d/release conn) (d/delete-database cfg)))))
