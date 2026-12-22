(ns is.simm.desktop.rehearsal
  "The rehearsal route as a local model: a Dvergr provider that answers
   every request with the same text, charges nothing and sends nothing
   anywhere. A rehearsal Run is an ordinary agent Run in the agent's
   workspace, so rehearsing exercises everything but the model."
  (:require [dvergr.model.provider :as p]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]))

(def model "local-rehearsal")

(def answer "Local rehearsal. Nothing was charged. No prompt left this machine.")

(defn- role-of [m]
  (let [r (or (:message/role m) (:role m))] (if (string? r) (keyword r) r)))

(defrecord Rehearsal []
  p/LLMProvider
  (provider-id [_] ::provider)
  (api-type [_] ::provider)
  (build-request [_ _ _]
    (throw (ex-info "The rehearsal makes no requests" {:type ::no-http})))
  (create-accumulator [_ _] {})
  (accumulate-event [_ state _ _ _] state)
  (extract-response [_ state] state)

  p/MessageFormatter
  (format-messages [_ messages _]
    (mapv (fn [m] (cond-> {:role (role-of m)
                           :content (str (or (:message/content m) (:content m)))}
                    (:message/tool-use-id m) (assoc :tool-use-id (:message/tool-use-id m))))
          messages))

  p/BoundedDirectChat
  (dispatch-extent [_ messages opts]
    {:body messages :body-bytes (alength (.getBytes (pr-str messages) "UTF-8"))
     :max-output 0 :opts opts})
  p/DirectChat
  (direct-chat [_ _ _]
    ;; the Run acknowledges entry here, as at an HTTP send
    (p/before-dispatch!)
    {:content answer
     :usage {:input-tokens 0 :output-tokens 0}
     :usage-final? true
     :stop-reason :end-turn}))

(defn install!
  "Register the rehearsal provider and its model. Idempotent."
  []
  (providers/register! ::provider (->Rehearsal))
  (registry/register-model! {:id model :provider ::provider :name "Local rehearsal"
                             :context-window 200000 :max-output-tokens 4096
                             :capabilities #{:tools} :pricing {:input 0 :output 0}})
  nil)
