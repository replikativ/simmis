(ns is.simm.desktop.examples.business
  (:require [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.experiments.simulations :refer [money]]
            [is.simm.desktop.experiments.scorecard :as scorecard]
            [org.replikativ.spindel.dom.elements :as el]))

(defn review-change [{:keys [waiting] :as state} dispatch! id stale?]
  (when (ui/allowed? state :resolve)
    (let [act #(vector :act {:op :resolve :room (or (layout/room (:pane state)) "team") :proposal id :decision %})]
      (el/div {:class "intake-actions"}
        (ui/action dispatch! "Approve proposal" (act :approved) (or waiting stale?))
        (ui/action dispatch! "Reject proposal" (act :rejected) waiting)))))

(defn inbox [{:keys [workspace cases waiting pending] :as state} dispatch!]
  (let [{:keys [mail experiments]} workspace
        source (some #(when (= (:case mail) (:case %)) %) cases)
        {:keys [contact summary]} (:fields mail)]
    (el/div {:class "team-stack"}
      (el/h2 {} "Inbox")
      (el/h3 {} "Consultation request · fictional email")
      (el/p {} (str contact " · " (:source mail) " · version " (:revision mail)))
      (el/p {:class "team-note"} summary)
      (if source
        (ui/action dispatch! "Open enquiry" [:inspect source] pending)
        (when (ui/allowed? state :import)
          (ui/action dispatch! "Assess email" [:act {:op :import}] waiting)))
      (el/h3 {} "Open work")
      (ui/open-tab dispatch! (str "Checklist proposals · " (count (:pending workspace))) (layout/pane :memory "team"))
      (ui/open-tab dispatch! (str "Campaign proposals · " (count (remove :review experiments))) :research)
      (mapv (fn [row]
              (ui/action dispatch! (str (get-in row [:fields :name] "Enquiry") " · "
                                     (if (= :review (:status row)) "Review" "Needs details"))
                      [:inspect row] pending))
            (filter #(#{:review :clarify} (:status %)) cases)))))

(defn campaigns [{:keys [study waiting drafts] :as state} dispatch!]
  (let [parent (:parent drafts)]
    (el/div {:class "team-stack"}
      (scorecard/view state dispatch!)
      (el/h2 {} "Kettle & Pine")
      (el/p {} (str "Recorded warehouse simulation · " (:draws study)
                    " demand draws. Profit covers four campaign weeks and five carryover weeks. Saving a plan commits no spend."))
      (ui/open-tab dispatch! "Review experiments" :research)
      (when parent (ui/action dispatch! (str "Branching from " parent " · cancel") [:draft :parent nil] waiting))
      (mapv
        (fn [{:keys [name plans reference-budget start-backlog reduced-weeks best-budget]}]
          (el/div {:key name :class "team-stack"}
            (el/h3 {} (str "Warehouse " name " · " start-backlog " orders waiting · " reduced-weeks " reduced weeks"))
            (el/p {} (str "Baseline " (money reference-budget) " / week · highest mean profit at " (money best-budget)))
            (el/div {:class "team-plan"}
              (el/strong {} "Weekly") (el/strong {} "Mean profit") (el/strong {} "Change") (el/strong {} "P05 – P95 profit"))
            (mapv (fn [{:keys [budget profit versus-reference]}]
                    (el/div {:key (str budget) :class "team-plan"}
                      (ui/action dispatch! (str "Save " (money budget))
                              [:act (cond-> {:op :experiment :scenario name :budget budget :study-id (:sha256 study)}
                                      parent (assoc :parent parent))] waiting)
                      (el/span {} (money (:mean profit)))
                      (el/span {} (money (:mean versus-reference)))
                      (el/span {} (str (money (:p05 profit)) " – " (money (:p95 profit))))))
                  plans)))
        (:states study)))))

(defn research [{:keys [workspace waiting] :as state} dispatch!]
  (el/div {:class "team-stack"}
    (el/h2 {} "Research")
    (el/p {} "Saved comparisons retain their original evidence. Review records a recommendation only.")
    (ui/open-tab dispatch! "Compare campaigns" :campaigns)
    (mapv (fn [{:keys [command actor parent scenario budget evidence review study-id position] :as row}]
            (el/div {:key command :class "team-item"}
              (el/h3 {} (str "#" position " · " scenario " · " (money budget) " / week"))
              (el/p {} (str ((:people workspace) actor) " · " command))
              (when parent (el/p {} (str "Branched from " parent)))
              (el/p {} (str "Mean profit change " (money (get-in evidence [:versus-reference :mean]))
                            " vs " (money (:baseline evidence)) " / week · " (:draws evidence) " draws"))
              (el/details {} (el/summary {} "Recorded evidence")
                (el/p {} (str "SHA-256 " study-id))
                (el/p {} (pr-str (:evidence row))))
              (if review
                (el/strong {} (str (name (:decision review)) " by " ((:people workspace) (:actor review))))
                (review-change state dispatch! command false))
              (el/div {} (ui/action dispatch! "Branch comparison" [:branch command] waiting))))
          (:experiments workspace))))
