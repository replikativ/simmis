(ns is.simm.rooms.team-host
  (:require [dvergr.room.effect :as effect]
            [dvergr.room.resident :as resident]
            [is.simm.rooms.host :as rooms]))

(defn campaign!
  "One resident for the bounded campaign. The host supplies only the current
   lead's assignment. A paused replacement stays unacknowledged for recovery."
  [{:keys [assignment ask step! ack! grant]} pause?]
  (let [phase (atom nil)
        ops
        {:execute
         (assoc grant :invoke
                (fn [request]
                  (when-not (and (= request (:request (effect/current-input)))
                                 (= request (ask :lead :next))
                                 (compare-and-set! phase :assigned :executing))
                    (throw (ex-info "Stale or unauthorized assignment" {})))
                  (let [status (step! request)]
                    (when (and (= :delegate (first request)) (not (#{:committed :duplicate} status)))
                      (throw (ex-info "Delegation failed" {:status status})))
                    (when (and (= :replace (first request)) (not (#{:installed :current} status)))
                      (throw (ex-info "Replacement failed" {:status status})))
                    (if (pause? request)
                      (reset! phase :paused)
                      (do (reset! phase :executed) :completed)))))
         :ack
         {:invoke (fn [request]
                    (when-not (and (= request (:request (effect/current-input)))
                                   (compare-and-set! phase :executed :acknowledging))
                      (throw (ex-info "Missing completed action" {})))
                    (ack! request)
                    (reset! phase :completed))}}
        session (resident/open! (assoc (rooms/resident :team (rooms/source :team) ops nil)
                                       :initial [] :timeout-ms 120000))]
    (try
      (loop [remaining 10]
        (let [[id request] (assignment)
              op (first request)
              terminal? (#{:wait :done} op)]
          (when (and (not terminal?) (zero? remaining))
            (throw (ex-info "Campaign step limit reached" {})))
          (reset! phase (if terminal? op :assigned))
          (let [status (resident/step! session {:id id :request request})]
            (when-not (= status @phase)
              (throw (ex-info "Unconfirmed team action" {})))
            (case status
              :completed (recur (dec remaining))
              (:done :wait :paused) (:state (resident/observe session))))))
      (finally (resident/close! session)))))
