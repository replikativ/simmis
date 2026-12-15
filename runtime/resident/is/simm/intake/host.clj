(ns is.simm.intake.host
  "Trusted host for a reviewed SCI room. World handles, payers and providers
   stay outside the interpreted program. Durable workflows also require a generation."
  (:require [clojure.java.io :as io]
            [dvergr.model.chat :as model]
            [dvergr.resource :as resource]
            [dvergr.room.effect :as effect]
            [dvergr.room.meter :as meter]
            [hasch.core :as hasch]
            [org.replikativ.spindel.core :as sp]
            [dvergr.room.program :as program]
            [org.replikativ.spindel.savepoint :as sv]))

(def unit "intake-assessment")
(def ^:dynamic *preference* :stub)
(def ^:private attrs [:intake/id :intake/answer])

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:type reason}))))

(defn install! [conn] (meter/install! conn attrs))

(defn operation-id [scope event-id]
  (hasch/uuid [::suggest scope event-id]))

(defn outcome [control scope event-id]
  (meter/outcome control attrs (operation-id scope event-id)))

(defn evidence [db scope id]
  (meter/evidence db attrs (operation-id scope id)))

(defn digest [route request plan] (hasch/uuid [route request plan]))

(defn- metered! [{:keys [run handler scope admitted?]} route request plan]
  (when admitted? (check (admitted? request) ::unadmitted))
  (meter/once! attrs {:id (operation-id (or scope run) (:id request))
                      :digest (digest route request plan) :resources {unit 1M}}
               #(assoc (handler request plan) :route route)))

(defn validate! [preference request plan]
  (check (and (keyword? preference) (map? request) (uuid? (:id request))
              (every? #{:id :name :contact :summary} (keys request))
              (= #{:id :route :missing} (set (keys plan)))
              (vector? (:missing plan)) (<= (count (:missing plan)) 3)
              (every? #{:name :contact :summary} (:missing plan))
              (= (:id request) (:id plan)) (#{:review :clarify :hold} (:route plan)))
         ::invalid-request))

(sp/defeffect suggest [[preference request plan] _]
  (let [choice (if (= :default preference) *preference* preference)]
    (validate! choice request plan)
    (effect/operation choice [request plan])))

(defn- operation [[route {:keys [handler run] :as endpoint}]]
  (check (fn? handler) ::invalid-environment)
  [route (assoc (select-keys endpoint [:control :run :scope :revision :model])
                :workflow-ticket (:ticket endpoint)
                :invoke (fn [[request plan]]
                          (if run
                            (metered! endpoint route request plan)
                            (assoc (handler request plan) :route route))))])

(defn- grant [env]
  (check (and (map? env) (every? keyword? (keys env))) ::invalid-environment)
  {:room :intake :actor :intake :operations (into {} (map operation) env)})

(defn bind-world! [world env]
  (effect/install! world (grant env)))

(defn unbind! [world]
  (effect/revoke! world))

(defn close! [world] (effect/close! world))

(defn stub [_ plan]
  {:content (case (:route plan)
           :hold "Keep this draft on hold."
           :clarify "Collect the missing details before review."
           :review "Send this draft to a human reviewer.")})

(def simulation {:stub {:handler stub}
                 :brief {:handler (fn [_ _] {:content "Check the intake details."})}})

(defn luna [control run]
  (check (and control (uuid? run)) ::missing-payer)
  {:control control :run run :model "codex-subscription-luna-6"
   :handler
   (fn [_ plan]
     (let [scope (resource/model-scope control run)]
       (check scope ::missing-payer)
       (binding [resource/*model-scope* scope]
         (let [answer (model/chat
                       [{:role "user"
                         :content (str "Synthetic intake UI test. Return one short sentence asking "
                                       "for the missing form fields. No advice. Missing fields "
                                       (pr-str (:missing plan)))}]
                       {:provider :codex-subscription :model "codex-subscription-luna-6"
                        :effort "low" :max-tokens 160})]
           (check (seq (:content answer)) ::empty-answer)
           (select-keys answer [:content :model :usage])))))})

(sp/defeffect publish-plan [[draft] _]
  (sv/publish-op :intake/plan draft [:plan (:id draft)]))

(sp/defeffect emit [[acc draft] _]
  ;; A stream sink is a world-local capability. Bounded runs collect values.
  (if (program/emit! (get-in draft [:suggestion :route]) draft)
    [:value nil]
    [:value (conj acc draft)]))

(defn source [] (slurp (io/resource "is/simm/intake/room.clj")))

(defn options
  "The same interpreter contract for an owned inbox, fork or SMC particle.
   The caller supplies the suggestion interpretation and exact source."
  [source suggestion-effect]
  {:source source :preference :default
   :effects {'intake/plan 'is.simm.intake.host/publish-plan
             'intake/emit 'is.simm.intake.host/emit
             'intake/suggest suggestion-effect}})

(defn open-stream! [{:keys [route endpoint source]} emit!]
  (binding [*preference* route]
    (program/open! (assoc (options source 'is.simm.intake.host/suggest)
                          :grant (assoc (grant {route endpoint}) :output emit!)))))

(defn prepare [world]
  (program/prepare world (options (source) 'is.simm.intake.host/suggest)))

(defn once [world request]
  (let [{:keys [events start]} (prepare world)
        task (start)]
    (sp/append! events request)
    (sp/close! events)
    (or (first (sp/value task 90000 nil))
        (throw (ex-info "Intake timed out" {:type ::timeout})))))
