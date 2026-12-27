(def action
  {:title  "Take a tool back"
   :button "Take back"
   :on     :tool
   :inputs [[:tool :tool]]
   :says   "Take {tool} back"
   :said   "Took {tool} back"})

(defn- open-loan [rows tool]
  (first (remove :returned (rows :loan {:tool tool}))))

(defn problem [{:keys [rows]} {:keys [tool]}]
  (when-not (open-loan rows tool) "It is not on loan."))

(defn changes [{:keys [today rows]} {:keys [tool]}]
  [[:set (:id (open-loan rows tool)) {:returned today}]])
