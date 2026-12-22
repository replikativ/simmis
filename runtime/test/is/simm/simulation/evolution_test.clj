(ns is.simm.simulation.evolution-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.discourse :as d]
            [dvergr.runtime.ctx :as ctx]
            [is.simm.simulation.network-test :as council]
            [is.simm.simulation.network :as net]
            [is.simm.simulation.room :as room]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.foerster.core :as f]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.measure :as measure]))

(def host {:rules (assoc council/rules :quorum/v2 #(>= % 4)) :permit? (constantly true)})
(def variant
  (-> (first (:components council/council))
      (assoc-in [:dynamics :derived 0 :rule] :quorum/v2)
      (assoc-in [:dynamics :schedules 0 :every] 2)
      (assoc-in [:speakers 2 :address] :secretary)))

(deftest organizational-variation
  (let [r (d/room :board (ctx/world))
        parent (room/bind! r council/council host)
        migrated
        (try
          (room/start! parent)
          (net/tick! (:network parent) {:arrivals 2})
          (let [child (room/variant! parent variant)]
            (try
              (is (:quorum @(:view (:network parent))))
              (is (false? (:quorum @(:view (:network child)))))
              (is (contains? @(:participants (:room child)) :secretary))
              (is (not (contains? @(:participants r) :secretary)))
              (net/tick! (:network child) {:arrivals 1})
              (is (= 4 (:present @(:view (:network child)))))
              (is (= 3 (:present @(:view (:network parent)))))
              (finally (d/discard (:room child)))))
          (is (thrown? Exception (room/variant! parent (assoc-in variant [:dynamics :initial :present] 0))))
          (room/revise-network (room/export parent) variant)
          (finally (d/close-room! r)))
        next-room (d/room :board (ctx/world))]
    (try
      (let [next-team (room/bind! next-room (:room/schema migrated) host)]
        (room/recover! next-team migrated)
        (is (= #{:secretary :chair :clerk} (set (keys @(:participants next-room)))))
        (is (= {:present 3 :quorum false} @(:view (:network next-team))))
        (net/tick! (:network next-team) {:arrivals 1})
        (net/tick! (:network next-team) {:arrivals 1})
        (is (= {:present 4 :quorum true} @(:view (:network next-team))))
        (net/ask! (:network next-team) :chair :clerk "quorum?" 10)
        (is (thrown? Exception (room/revise-network (room/export next-team) variant))))
      (finally (d/close-room! next-room)))))

(deftest forecast-is-a-pure-snapshot
  (let [r (d/room :committee (ctx/world))
        b (room/bind! r council/council host)
        w (sp/world)]
    (try
      (room/start! b)
      (let [net (:network b)
            forecast (net/forecast net 2 {:arrivals (fn [_ _] (dist/categorical [[1 1.0]]))}
                                   (fn [_ _] 0.0))]
        (net/tick! net {:arrivals 5})
        (let [posterior (sp/with-world w @(f/infer forecast {:method :smc :particles 8 :seed 3}))
              samples (map first (measure/get-particles posterior))]
          (is (= 8 (count samples)))
          (is (every? #(= {:present 3 :quorum true} (:result %)) samples))
          (is (every? #(= #{[:input 1 :arrivals] [:input 2 :arrivals]}
                           (set (keys (:trace %)))) samples))
          (is (= 6 (:present @(:view net))))
          (is (empty? (d/log r)))))
      (finally (sp/release-world! w) (d/close-room! r)))))
