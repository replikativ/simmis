(ns is.simm.rooms.invoice-host
  "One serialized supervisor per company workflow. The original company
   store owns policy, scorecards and the final compare-and-set decision."
  (:require [dvergr.room.delivery :as delivery]
            [dvergr.room.commit :as commit]
            [is.simm.examples.invoice.review :as review]
            [hasch.core :as hasch]
            [is.simm.examples.invoice :as invoice]
            [dvergr.room.program :as program]
            [is.simm.rooms.host :as rooms]
            [is.simm.rooms.journal :as journal]
            [dvergr.room.meter :as meter]))

(def unit "invoice-evaluation")
(def attrs [:invoice.effect/id :invoice.effect/answer])

(defn- project [state {:keys [position op request id result]}]
  (when-not (= position (inc (:position state))) (throw (ex-info "Journal gap" {})))
  (let [s (assoc state :position position)]
    (case op
      :invoice/submit (-> s (assoc-in [:requests (:id request)] request)
                          (update :queue conj request))
      :invoice/result (do
                        (when-not (= id (:id (peek (:queue s)))) (throw (ex-info "Wrong head" {})))
                        (-> s (assoc-in [:results id] result) (update :queue pop))))))

(defn- operation-id [workflow request]
  (hasch/uuid [::evaluate workflow (:id request)]))

(defn pending [{:keys [state control workflow]}]
  (when-let [request (peek (:queue @state))]
    {:id (:id request) :outcome (meter/outcome control attrs (operation-id workflow request))}))

(defn- evaluate! [{:keys [state workflow company coder]} request]
  (when-not (= request (peek (:queue @state))) (throw (ex-info "Unadmitted proposal" {})))
  (meter/once! attrs {:id (operation-id workflow request)
                      :digest (hasch/uuid [::coder-v1 request]) :resources {unit 1M}}
               #(select-keys (invoice/propose! company coder (:threshold request) (:source request))
                             [:id :base :scorecard :checks :passed?])))

(defn- build! [workflow {:keys [control] :as opts}]
  (let [conn (get-in control [:store :conn])
        _ (meter/install! conn attrs)
        log {:conn conn :workflow workflow}
        state (atom (reduce project {:position 0 :requests {} :results {}
                                     :queue clojure.lang.PersistentQueue/EMPTY}
                            (journal/events log)))]
    (merge opts log {:state state :delivery (delivery/owner state)})))

(defn- open-stream! [{:keys [state control run workflow] :as desk} emit!]
  (let [evidence (atom nil)
        evaluate (fn [request]
                   (let [result (evaluate! desk request)]
                     (reset! evidence [(:id request) result])
                     result))
        checked (fn []
                  (let [[id result] @evidence]
                    (when-not (and id (= id (:id (peek (:queue @state)))) (uuid? (:id result)))
                      (throw (ex-info "Unconfirmed invoice evidence" {})))
                    (assoc result :route (if (and (:passed? result) (every? true? (vals (:checks result))))
                                           :review :failed))))
        publish (fn [[id route proposal]]
                  (let [result (checked)]
                    (when-not (= [id route proposal] [(first @evidence) (:route result) (:id result)])
                      (throw (ex-info "Mismatched evaluation" {})))
                    result))
        accept! (fn [answer]
                  (when-not (= answer (checked))
                    (throw (ex-info "Mismatched invoice evidence" {})))
                  (emit! answer))
        grant {:control control :run run :scope workflow :workflow-ticket (:ticket desk)}]
    (program/open!
     (rooms/resident :invoice (:source desk)
                        {:evaluate (assoc grant :invoke evaluate)
                         :publish (assoc grant :invoke publish :accept! accept!)} nil))))

(defn open! [{:keys [control company run authorized? replace] :as opts}]
  (when-not (and (uuid? run) (fn? authorized?) (:conn company))
    (throw (ex-info "Expected a stored company and a funded host" {})))
  (let [workflow (hasch/uuid [::policy (:id control) (get-in company [:room :id])])
        source (rooms/source :invoice)
        coder (invoice/coder-source)
        basis {:program ::coder-v1 :workflow workflow
               :source (hasch/uuid source) :coder (hasch/uuid coder)}]
    (journal/claim! (get-in control [:store :conn]) workflow basis replace
                    #(build! workflow (assoc opts :ticket % :source source :coder (invoice/coder coder))))))

(defn submit! [{:keys [state] :as desk} {:keys [id threshold source] :as request}]
  (when-not (and (uuid? id) (every? #{:id :threshold :source} (keys request))
                 (integer? threshold) (<= 1 threshold 1000000000)
                 (or (nil? source) (and (string? source) (<= 1 (count source) 16384))))
    (throw (ex-info "Invalid invoice request" {})))
  (locking state
    (delivery/ensure-open! (:delivery desk))
    (if-let [prior (get-in @state [:requests id])]
      (if (= prior request) (journal/acknowledge-duplicate! desk) (throw (ex-info "Request conflict" {})))
      (do (journal/record! desk project {:op :invoice/submit :request request})
          (delivery/wake! (:delivery desk))
          :accepted))))

(defn close! [{:keys [delivery] :as desk}]
  (delivery/close! delivery #(journal/release! desk)))

(defn step! [{:keys [state delivery] :as desk}]
  (delivery/with-delivery delivery
    (when-let [request (peek (:queue @state))]
      (when (= :uncertain (:outcome (pending desk)))
        (throw (ex-info "uncertain" {:type ::uncertain :id (:id request)})))
      (delivery/exchange! delivery (partial open-stream! desk) request 120000
        (fn [result]
          (journal/record! desk project {:op :invoice/result :id (:id request) :result result})
          result)))))

(defn start! [desk]
  (delivery/start! (:delivery desk) #(step! desk)))

(defn decide!
  ([desk actor request-id proposal-id decision]
   (decide! desk actor request-id proposal-id decision
            (hasch/uuid [::decision actor request-id proposal-id decision])))
  ([{:keys [company state authorized? conn ticket delivery]} actor request-id proposal-id decision command]
   (locking state
     (delivery/ensure-open! delivery)
     (let [owner (get-in company [:room :id])
           allowed? (fn [_] (authorized? actor owner decision))]
       (when-not (and actor (uuid? proposal-id) (#{:adopt :discard} decision)
                      (= proposal-id (get-in @state [:results request-id :id]))
                      (allowed? nil))
         (throw (ex-info "Review denied" {})))
       (commit/execute! conn ticket (:conn company)
                        {:command command :op :invoice/review :actor actor
                         :target {:company owner :request request-id :proposal proposal-id}
                         :decision decision}
                        allowed? #(review/publish-decision! company proposal-id decision %))))))
