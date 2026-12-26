(ns is.simm.desktop.view.sandbox
  "Runs a view in a worker of its own. The page draws what it describes, so the
   code never holds an element, a session or an address."
  (:require [is.simm.view.program :as program]))

(defonce ^:private state (atom nil))

(defn- data
  "What the page sent, with keywords for keys. The names of key figures under
   `metrics` are words for people and stay strings, as the rules wrote them."
  [x]
  (cond (array? x) (mapv data x)
        (object? x) (persistent! (reduce (fn [m k] (assoc! m (keyword k) (if (= k "metrics") (js->clj (aget x k)) (data (aget x k)))))
                                         (transient {}) (js-keys x)))
        :else x))

(defn- post! [m] (js/self.postMessage (clj->js m)))

(defn- change! [next]
  (let [before (:round @state) {:keys [round tree seen]} (reset! state next)]
    (when (not= round before) (post! {:type "view" :round round :tree (js/JSON.stringify (clj->js tree)) :seen seen}))))

(defn init! []
  (set! js/self.onmessage
        (fn [e]
          (try
            (let [{:keys [type code me input] :as m} (data (.-data e))]
              (case type
                "load" (do (reset! state (assoc (program/load! code nil) :input {:me me}))
                           (post! {:type "loaded" :sources (:sources @state)}))
                "show" (change! (program/show (update @state :input merge input)))
                "event" (let [[next asked] (program/hear @state m)]
                          (doseq [what asked] (post! (assoc what :type "ask")))
                          (change! next)
                          (post! {:type "seen" :seen (:n m)}))))
            (catch :default e (post! {:type "failed" :message (program/words e)})))
          (post! {:type "done"}))))
