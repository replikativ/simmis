(ns is.simm.desktop.review.workflow
  "Inspect the source in the pinned file view. A preview is never a command."
  (:require [clojure.string :as str]
            [is.simm.desktop.sync.session :as session]
            [org.replikativ.spindel.dom.elements :as el]))

(defn available? [{:keys [status manage-agents? shown tip room]} path source]
  (and room manage-agents? (= :draft status) (= tip (:oid shown))
       (str/ends-with? path ".clj") (not (str/ends-with? path ".model.clj"))
       (string? source) (re-find #"\(ns\s+workflow[\s)]" source)))

(defn- choice [{:keys [id route]}] (str id "/" route))

(defn- setup [{:keys [pane source-id editor]} {:keys [room id agents rehearsal-agents changes funded?]} dispatch!]
  (let [path (get-in editor [:program :path])
        routes (concat rehearsal-agents agents)
        outputs (filter #(str/ends-with? % ".model.clj") (map :path (remove #(= :removed (:change %)) changes)))
        submit! (fn [e]
                  (.preventDefault e)
                  (let [data (js/FormData. (.-currentTarget e))
                        agent (some #(when (= (choice %) (.get data "agent")) %) routes)
                        text (str/trim (.get data "task"))
                        output (str/trim (.get data "output"))]
                    (when (and agent (seq text) (seq output))
                      (dispatch! [:preview-workflow pane
                                  {:room room :review id :agent (:id agent) :route (:route agent) :text text
                                   :max-microdollars (js/Math.round (* 1000000 (js/Number (.get data "limit"))))
                                   :workflow {:path path :source-id source-id :output output
                                              :timeout-ms (* 1000 (js/Number (.get data "seconds")))}}]))))]
    (cond
      (not funded?) (el/p {} "No credit left for agents.")
      (empty? routes)
      (el/p {} "Add an active agent in room settings to run a workflow.")
      :else
      (el/form {:on-submit submit!}
        (el/div {:class "workflow-fields"}
          (el/element :label {} "Coordinator and route"
            (el/element :select {:name "agent"}
              (mapv (fn [{:keys [handle route] :as row}]
                      (el/element :option {:key (choice row) :value (choice row)} (str handle " · " route))) routes)))
          (el/element :label {} "Expected output in this Memory"
            (el/element :input {:name "output" :required true :maxlength 512 :placeholder "Result.txt"
                                :ref (fn [^js node] (when node (set! (.-defaultValue node) (if (= 1 (count outputs)) (first outputs) ""))))}))
          (el/element :label {} "Total limit in USD, including helpers"
            (el/element :input {:name "limit" :type "number" :min "0.000001" :step "0.000001" :max 1000000
                                :required true :ref (fn [^js node] (when node (set! (.-defaultValue node) "1")))}))
          (el/element :label {} "Program timeout in seconds"
            (el/element :input {:name "seconds" :type "number" :min 1 :max 600 :required true :ref (fn [^js node] (when node (set! (.-defaultValue node) "60")))})))
        (el/element :label {} "Task visible in the room thread"
          (el/textarea {:name "task" :rows 2 :required true :maxlength 4000
                        :placeholder "What should this program do in the draft?"}))
        (el/div {:class "file-toolbar"}
          (el/button {:class "workflow-action" :type "submit"} "Preview permissions and checks")
          (el/span {:class "team-note"} "Previewing spends nothing."))))))

(defn- approval [{:keys [pane source-id waiting editor]} {:keys [memory shown] :as proposal} path dispatch!]
  (let [{:keys [request reply] :as program} (:program editor)
        {:keys [route text workflow max-microdollars evaluation]} request
        {:keys [access evaluations handle]} reply
        cmd (session/workflow-command proposal path source-id program)]
    (if-not cmd
      (el/p {:role "alert"} (if (:error reply) "Preview unavailable. Check the file, permissions and limits."
                             "The draft changed. Open the latest version to review it again."))
      (el/div {}
        (el/strong {} (str handle " · " route " · up to $" (/ max-microdollars 1000000)
                           " with helpers · " (/ (:timeout-ms workflow) 1000) " s"))
        (el/p {:class "proposal-text"} (el/strong {} "Room task ") text)
        (el/p {} "Expected output " (el/strong {} (:output workflow))
          ". The program can change other files and hire helpers. Model providers may receive data the program shares.")
        (el/details {}
          (el/summary {} (str "File access · " (count access) (if (= 1 (count access)) " Memory" " Memories")))
          (mapv (fn [{m :memory :keys [propose?]}]
                  (el/p {:key m} (str (if propose? "Read and propose" "Read") (when (= memory m) " · this draft") " · " m))) access))
        (el/details {}
          (el/summary {} (str "Reviewed source · version " (:number shown)))
          (el/p {} (str "Draft " (:oid shown))) (el/p {} (str "Source " source-id)))
        (when (seq evaluations)
          (el/element :label {} "Check the next version"
            (el/element :select {:value (or evaluation "") :disabled (boolean waiting)
                                 :on-change (fn [e]
                                              (let [id (not-empty (.. e -target -value))]
                                                (dispatch! [:preview-workflow pane
                                                            (cond-> (dissoc request :evaluation) id (assoc :evaluation id))])))}
              (el/element :option {:value ""} "No check")
              (mapv (fn [{:keys [id label]}] (el/element :option {:key id :value id} label)) evaluations))))
        (el/div {:class "file-toolbar"}
          (el/button {:class "workflow-action" :disabled (boolean waiting) :on-click #(dispatch! [:act cmd pane])} "Run once")
          (el/span {:class "team-note"} "Review any resulting drafts before accepting."))))))

(defn panel [{:keys [pane editor waiting] :as state} proposal path dispatch!]
  (let [{:keys [request reply]} (:program editor)]
    (el/div {:class "workflow-review"}
      (el/div {:class "file-toolbar"}
        (el/strong {} (if request "Review workflow" "Set up workflow"))
        (when request
          (el/button {:disabled (boolean waiting) :on-click #(dispatch! [:editor pane (update editor :program select-keys [:path :tip])])} "Start over"))
        (el/button {:disabled (boolean waiting) :on-click #(dispatch! [:editor pane (dissoc editor :program)])} "Cancel"))
      (el/p {} (str "Runs the saved source below from draft version " (get-in proposal [:shown :number])
                    ". The editable page may include newer Memory changes."))
      (cond reply (approval state proposal path dispatch!)
            request (el/p {:role "status"} "Checking the current draft and access…")
            :else (setup state proposal dispatch!)))))
