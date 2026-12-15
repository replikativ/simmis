(ns is.simm.intake.inference
  (:require [dvergr.room.program :as program]
            [hasch.core :as hasch]
            [is.simm.intake.host :as host]
            [org.replikativ.foerster.core :as f]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.measure :as m]
            [org.replikativ.spindel.core :as sp]))

(def ^:dynamic *grade* nil)

(def proposals
  (dist/categorical [[:clarify 0.5] [:review 0.5]]))

(sp/defeffect propose [[_ request plan] _]
  (host/validate! :simulated request plan)
  (let [grade *grade*]
    [:await
     (sp/task
       (let [action (f/sample proposals :id [:suggest (:id request)])
             candidate {:route :simulated :action action
                        :content (case action
                                   :clarify "Ask for missing details."
                                   :review "Send for human review.")}
             score (double (grade request plan candidate))]
         (when-not (Double/isFinite score)
           (throw (ex-info "Expected finite log score" {})))
         (sp/with-path [:grade (:id request)] (f/factor score :barrier true))
         candidate))]))

(defn agreement [_ plan candidate]
  (if (= (:route plan) (:action candidate)) 0.0 -8.0))

(defn- model [source requests grade]
  (fn []
    (binding [*grade* grade]
      (let [options (host/options source 'is.simm.intake.inference/propose)
            {:keys [events start]} (program/prepare (sp/current-world) options)]
        (doseq [request requests] (sp/append! events request))
        (sp/close! events)
        (start)))))

(defn infer
  "Run a closed synthetic inbox. Supply a trusted pure log scorer and its revision."
  [requests {:keys [grade revision seed]}]
  (let [ids (mapv :id requests)]
    (when-not (and (vector? requests) (seq ids) (every? uuid? ids)
                   (= (count ids) (count (set ids)))
                   (fn? grade) (keyword? revision) (integer? seed))
      (throw (ex-info "Expected unique request UUIDs and a versioned seeded grader" {}))))
  (let [source (host/source)
        driver (sp/world)
        opts {:seed seed :genealogy? true :resampling :systematic
              :world-policy :fresh :resample-threshold 1.0}]
    (try
      (sp/with-world driver
        (let [measure (sp/value (f/smc-infer (model source requests grade) 32 opts) 30000 nil)]
          (when-not measure (throw (ex-info "Intake inference timed out" {})))
          {:source (hasch/uuid source) :score-kind :log-potential
           :grader revision :proposal :uniform-actions-v1 :options opts
           :history (:history measure) :log-weights (m/get-log-weights measure)
           :drafts (mapv :result (m/get-contexts measure))}))
      (finally (sp/release-world! driver)))))

(def example
  [{:id #uuid "94e01fd6-1494-43d3-b189-66833d7f353a"
    :name "Example A" :summary "Request for a callback."}
   {:id #uuid "00000000-0000-0000-0000-000000000002"
    :name "Example B" :summary "Request for a callback." :contact "b@example.invalid"}])

(def settings {:grade agreement :revision :agreement-v1 :seed 17})

(defn actions [drafts]
  (mapv #(get-in % [:suggestion :action]) drafts))

(defn -main []
  (let [{:keys [drafts] :as result} (infer example settings)]
    (prn (assoc (dissoc result :drafts :log-weights) :actions (frequencies (map actions drafts))))
    (shutdown-agents)))
