(ns simmis.transport
  "Phase B probe. Feed packets through the actual receive strategy with
   a deterministic suspension between reading a signal and committing it."
  (:require [clojure.core.async :as async]
            [clojure.test :refer [deftest is run-tests successful?]]
            [kabel.pubsub.protocol :as wire]
            [org.replikativ.spindel.core :as sp]
            [org.replikativ.spindel.distributed.signal-sync :as sync]
            [simmis.model :as model]))

(defn- await-result [channel]
  (let [[result port] (async/alts!! [channel (async/timeout 5000)])]
    (when-not (= port channel) (throw (ex-info "Sync timeout" {})))
    (when-let [error (:error result)] (throw error))
    result))

;; Independent client candidate with actual payloads. A snapshot or patch
;; carries the complete value of one bounded row in this fixture.
(defn- integrate [{:keys [epoch allowed shown basis] :as old}
                  {:keys [stamp base version value]}]
  (if (and allowed (= epoch stamp)
           (if (some? base)
             (and shown (= basis base) (< base version))
             (<= basis version)))
    (assoc old :basis version :shown true :origin stamp :value value)
    old))

(def initial {:epoch 1 :allowed true :shown true :origin 1 :basis 2})
(defn- rotate [state allowed]
  (assoc initial :epoch (inc (:epoch state)) :allowed allowed :shown false :origin 0 :basis 0))

(deftest late-traffic
  (let [world (sp/world)
        page (sp/with-world world (sp/signal (assoc initial :value "old")))
        chat (sp/with-world world (sp/signal (assoc initial :value "hello")))
        paused (promise)
        calls (atom 0)
        updates (atom [])
        integrate-async (fn [old packet]
                          (fn [resume _]
                            (let [answer (integrate old packet)]
                              (if (= 1 (swap! calls inc))
                                (deliver paused #(resume answer))
                                (resume answer)))))
        reader (sync/->SignalSyncStrategy page #(swap! updates conj %)
                                         integrate-async integrate-async false nil)
        other (sync/->SignalSyncStrategy chat nil integrate integrate true nil)]
    (try
      (let [pending (wire/-apply-publish reader {:delta {:stamp 1 :base 2 :version 3 :value "late"}})
            resume (deref paused 5000 nil)]
        (when-not resume (throw (ex-info "No overlap" {})))
        (try
          (swap! page rotate false)
          (is (nil? (:value (sp/value page 5000 nil))))
          (is (:changed? (await-result (wire/-apply-publish other
                                        {:delta {:stamp 1 :base 2 :version 3 :value "next"}}))))
          (swap! page rotate true)
          (finally (resume)))
        (is (= {:ok true :changed? false} (await-result pending)))
        (is (= 2 @calls))
        (is (empty? @updates))
        (is (= "next" (:value (sp/value chat 5000 nil))))
        (let [start (model/observe-all initial [[0 false] [0 true] [2 1 2 3]])]
          (is (= (into {} start) (sp/value page 5000 nil)))
          (reduce
           (fn [s [packet event expected]]
             (let [snapshot? (nil? (:base packet))
                   answer (await-result (if snapshot?
                                          (wire/-apply-handshake-item reader {:value packet})
                                          (wire/-apply-publish reader {:delta packet})))
                   observed (sp/value page 5000 nil)
                   predicted (model/observe s event)]
               (is (:ok answer))
               (is (= (into {} predicted) (dissoc observed :value)))
               (is (= expected (:value observed)))
               predicted))
           start
           [[{:stamp 1 :version 99 :value "old session"} [1 1 99] nil]
            [{:stamp 3 :version 1 :value "fresh"} [1 3 1] "fresh"]
            [{:stamp 3 :base 2 :version 3 :value "gap"} [2 3 2 3] "fresh"]
            [{:stamp 3 :base 1 :version 4 :value "updated"} [2 3 1 4] "updated"]
            [{:stamp 3 :version 1 :value "obsolete"} [1 3 1] "updated"]])
          (is (= ["fresh" "updated"] (mapv :value @updates)))))
      (finally
        (sp/release! page)
        (sp/release! chat)
        (sp/release-world! world)))))

(defn -main []
  (System/exit (if (successful? (run-tests 'simmis.transport)) 0 1)))
