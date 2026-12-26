;; Needs the types tool, member and loan. A loan links to a tool and a member
;; (to), and has the dates from, until and returned.

(def action
  {:title  "Lend a tool"
   :button "Lend"
   :on     :tool
   :inputs [[:tool :tool] [:to :member] [:until :date]]
   :says   "Lend {tool} to {to} until {until}"
   :said   "Lent {tool} to {to} until {until}"})

(defn problem [{:keys [today rows]} {:keys [tool until]}]
  (cond (some (complement :returned) (rows :loan {:tool tool})) "It is already on loan."
        (neg? (compare until today)) "The return date has passed."))

(defn changes [{:keys [today]} {:keys [tool to until]}]
  [[:create :loan {:tool tool :to to :from today :until until}]])
