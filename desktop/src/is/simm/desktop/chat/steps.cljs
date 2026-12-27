(ns is.simm.desktop.chat.steps
  "What an agent did for an answer: a row of dots, one per tool call. It opens
   into a line per step, and each line into what went in and came out."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.markdown :as markdown]
            [is.simm.desktop.ui.syntax :as syntax]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- duration [ms]
  (when ms (if (< ms 1000) (str ms " ms") (str (.toFixed (/ ms 1000) 1) " s"))))

(defn- pane [label language {:keys [text cut?]}]
  (el/div {:class "step-pane"}
    (el/div {:class "step-pane-head"}
      (el/span {} label)
      (when-let [clipboard (and (seq text) (.-clipboard js/navigator))]
        (el/button {:class "thread-action" :type "button" :on-click #(.writeText clipboard text)} "Copy")))
    (if (seq text) (syntax/block language text) (el/element :small {} "Empty"))
    (when cut? (el/element :small {} "Only the beginning is shown."))))

(defn- detail [{:keys [step error]}]
  (let [{:keys [thought input result clojure? status]} step]
    (el/div {:class "step-body"}
      (cond
        thought (el/div {:class "message-body"} (markdown/view (:text thought) {}))
        step [(el/div {:key "input"} (pane (if clojure? "Code" "Input") (when clojure? "clojure") input))
              (when result
                (el/div {:key "result"} (pane (if (= :failed status) "Error" "Result")
                                              (when (and clojure? (not= :failed status)) "clojure") result)))]
        error (el/element :small {:role "alert"} "This step is not available.")
        :else (el/element :small {} "Loading…")))))

(defn- step-line [{:keys [steps] room :pane} dispatch! private? run {:keys [id kind tool line status ms] :as step}]
  (let [thought? (= :thought kind)
        ;; A call that has finished since it was opened is read again.
        wanted [id status]
        head [(el/span {:key "dot" :class (str "step-dot " (if thought? "thought" (name status)))})
              (el/span {:key "tool" :class "step-tool"} (if thought? "Thinking" tool))
              (el/span {:key "line" :class "step-preview"} line)
              (el/span {:key "end" :class "step-meta"}
                (cond thought? nil (= :running status) "running" (= :failed status) "failed" :else (duration ms)))]]
    (if private?
      (el/div {:key id :class "step-line"} head)
      (el/details {:key id :class "step"}
        (el/summary {:class "step-line"
                     :on-click #(when-not (contains? steps wanted) (dispatch! [:step room run wanted]))}
          head)
        (detail (get steps wanted))))))

(defn view [state dispatch! {:keys [run steps steps-omitted steps-private?]}]
  (when (seq steps)
    (let [calls (filterv #(= :call (:kind %)) steps)
          total (+ (count calls) (or steps-omitted 0))
          failed (count (filter #(= :failed (:status %)) calls))]
      (el/details {:key (str "steps-" run) :class "steps"}
        (el/summary {:class "steps-summary"}
          (el/span {:class "step-dots" :aria-hidden "true"}
            (mapv (fn [{:keys [id tool status]}]
                    (el/span {:key id :class (str "step-dot " (name status))
                              :title (str tool (when (= :failed status) " · failed"))}))
                  calls))
          (el/span {:class "step-meta"}
            (if (seq calls)
              (str total (if (= 1 total) " step" " steps") (when (pos? failed) (str " · " failed " failed")))
              "Thinking")))
        (el/div {:class "steps-body"}
          (when steps-omitted (el/element :small {} (str steps-omitted " earlier steps are not shown.")))
          (when steps-private?
            (el/element :small {} "Details are hidden because this work could use a Memory you cannot read."))
          (mapv #(step-line state dispatch! steps-private? run %) steps))))))

(defn failure
  "Why there is no answer. The person who runs the agents also sees what was
   reported."
  [{:keys [workspace]} {:keys [run failure handle]}]
  (when failure
    (let [receipt (some #(when (= run (:run %)) %) (get-in workspace [:models :runs]))
          handle (or handle "The agent")]
      (el/div {:class "run-failure" :role "status"}
        (el/span {} (str handle
                         (case failure
                           :credit " stopped. There wasn’t enough credit to reserve the next call."
                           :room-limit " stopped. Reserving the next call would exceed the room’s monthly limit."
                           :too-long " wrote more than one message can hold, so it was not posted."
                           :interrupted " was interrupted by a restart of the server."
                           :cancelled " was stopped."
                           " could not finish.")))
        (when-let [text (:failure-detail receipt)]
          (el/details {} (el/summary {} "What was reported") (el/pre {} text)))))))
