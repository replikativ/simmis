(ns is.simm.desktop.scripted
  "Agents in tests: a model that answers by script, and rooms to work in."
  (:require [clojure.test :refer [is]]
            [dvergr.model.provider :as p]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]
            [dvergr.room.store :as store]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.model-context :as context]))

(defn uuid [] (str (random-uuid)))

;; A scripted model behind every route. `respond` receives each model step
;; as {:route :model :system :task :results :step} and answers a string (the
;; final answer) or a provider response. Each output token costs one
;; microdollar.
(defonce ^:private respond (atom nil))

(defn role-of [m]
  (let [r (or (:message/role m) (:role m))] (if (string? r) (keyword r) r)))

(defrecord ScriptedModel []
  p/LLMProvider
  (provider-id [_] ::scripted) (api-type [_] ::scripted)
  (build-request [_ _ _] (throw (ex-info "no requests" {})))
  (create-accumulator [_ _] {}) (accumulate-event [_ state _ _ _] state) (extract-response [_ state] state)
  p/MessageFormatter
  (format-messages [_ messages _]
    (mapv (fn [m] (cond-> {:role (role-of m) :content (str (or (:message/content m) (:content m)))}
                    (:message/tool-use-id m) (assoc :tool-use-id (:message/tool-use-id m))))
          messages))
  p/BoundedDirectChat
  (dispatch-extent [_ messages opts]
    {:body messages :body-bytes (alength (.getBytes (pr-str messages) "UTF-8"))
     :max-output 4096 :opts opts})
  p/DirectChat
  (direct-chat [_ messages {:keys [model on-text]}]
    (p/before-dispatch!)
    (let [by-role (group-by :role messages)
          answer (@respond {:on-text on-text :users (mapv :content (by-role :user)) :route (subs model (count "scripted/")) :model model
                            :system (:content (first (by-role :system)))
                            :task (:content (first (by-role :user)))
                            :results (mapv :content (by-role :tool-result))
                            :step (count (by-role :assistant))})]
      (when (> (get-in answer [:usage :output-tokens] 0) 4096)
        (throw (ex-info "Script exceeded its declared output" {})))
      (merge {:usage {:input-tokens 0 :output-tokens 0} :usage-final? true}
             (if (string? answer)
               {:content answer :stop-reason :end-turn}
               (assoc answer :stop-reason (if (seq (:tool-calls answer)) :tool-use :end-turn)))))))

(defn with-model*
  [respond-fn f]
  (providers/register! ::scripted (->ScriptedModel))
  (reset! respond respond-fn)
  (with-redefs [context/model-policy
                (fn [{:keys [route]}]
                  (let [id (str "scripted/" route)]
                    (registry/register-model! {:id id :provider ::scripted :name id :context-window 200000
                                               :max-output-tokens 4096 :capabilities #{:tools}
                                               :pricing {:input 0 :output (if (= route "expensive") 300 1)}})
                    {:provider ::scripted :model id}))]
    (try (f) (finally (reset! respond nil)))))

(defmacro with-model
  "Run body while every turn's route calls the scripted model, answering
   each step with (respond-fn step)."
  [respond-fn & body]
  `(with-model* ~respond-fn (fn [] ~@body)))

(defn tool-call
  "A model step that calls tool with input and costs tokens microdollars."
  [tool input tokens]
  {:content "" :tool-calls [{:id (str (random-uuid)) :name tool :input input}]
   :usage {:input-tokens 0 :output-tokens tokens}})

(def budget
  "What the owner may spend. Rehearsal and admissions charge nothing."
  c/allowance)

(defn fixture
  "One room with one assignment. `open` calls back with the host and the
   owner's commands."
  [exercise]
  (c/with-rooms {}
    (fn [{actor :owner reopen :open}]
      (let [agent (uuid)
            open (fn [f]
                   (reopen
                    (fn [host]
                      (let [call (c/as host actor)]
                        (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                                        :persona "reviewer" :policy "manual"})))
                        (f host call)))))]
        (exercise open {:command (uuid) :agent agent :route "rehearsal" :text "Check draft"})))))

(defn join!
  ([host] (join! host 60000))
  ([host timeout]
   (let [deadline (+ (System/nanoTime) (* 1000000 timeout))]
     (loop []
       (when-let [worker (first (vals @(:workers (:models host))))]
         (let [left (quot (- deadline (System/nanoTime)) 1000000)
               result (if (pos? left) (deref worker left :timeout) :timeout)]
           (when (is (not= :timeout result)) (recur))))))))

(defn native [host id]
  (let [control (:control host)]
    (store/-load-run (:store control) (:id control) (parse-uuid id))))

(defn proposed
  "What a Run proposed, as its owner reads it."
  [host run] (c/proposal host (:owner host) (first (get-in @(:state host) [:turns run :reviews]))))

(defn texts "The proposed text by path." [proposal] (into {} (map (juxt :path :after)) (:changes proposal)))

(defn decide! [host proposal decision] (c/decide! host (:owner host) proposal decision))

(defn with-composite [exercise]
  (c/with-rooms {:rooms [c/room c/other-room]}
    (fn [{actor :owner reopen :open}]
      (exercise (fn [f] (reopen (fn [host] (f host (c/as host actor))))) (uuid)))))

(defn write-both! [host call agent finish]
  (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                   :persona "reviewer" :policy "manual"})))
  (is (:receipt (call :link-memory {:command (uuid) :destination c/room :memory c/other-memory
                                     :mode "attach" :permission "propose"})))
  (with-model
    (fn [{:keys [step]}]
      (case step
        0 (tool-call "write_file" {:path (str "/memories/" c/memory "/Plan.md") :content "First"} 0)
        1 (tool-call "write_file" {:path (str "/memories/" c/other-memory "/Study.md") :content "Second"} 0)
        (finish)))
    (let [run (get-in (call :ask-model {:command (uuid) :agent agent :route "rehearsal" :text "Plan"})
                      [:receipt :run])]
      (is (string? run))
      (join! host 60000)
      run)))
