(ns is.simm.desktop.chat.call
  "One ephemeral call per desktop, independent of the active column."
  (:require [is.simm.desktop.workspace.navigation :as nav]
            [org.replikativ.spindel.dom.elements :as el]))

(defn reconcile [state directory]
  (let [room (get-in state [:meeting :room])]
    (if (and room (not (:meeting? (nav/room-info directory room))))
      (dissoc state :meeting)
      state)))

(defn join! [state request! token room]
  (let [current (:meeting @state)]
    (cond
      (= room (:room current)) (swap! state assoc-in [:meeting :small?] false)
      (or (nil? current) (js/confirm "Leave the current call and open this room’s call?"))
      (let [ticket (random-uuid)]
        (swap! state assoc :meeting {:room room :ticket ticket})
        (request! token room
                  (fn [{:keys [src]}]
                    (when (= ticket (get-in @state [:meeting :ticket]))
                      (swap! state update :meeting assoc :src src :failed? (nil? src)))))))))

(defn view [{:keys [meeting enquiries]} dispatch!]
  (when-let [{:keys [room src small? failed?]} meeting]
    (let [info (nav/room-info (:directory enquiries) room)]
      (when (:meeting? info)
        (el/section {:class (str "room-call" (when small? " minimized")) :aria-label "Room call"}
          (el/div {:class "call-bar"}
            (el/strong {} (str (:title info) " · Jitsi"))
            (el/button {:class "thread-action" :on-click #(dispatch! [:toggle-call])}
              (if small? "Restore call" "Minimize call"))
            (el/button {:class "thread-action" :on-click #(dispatch! [:leave-call])} "Leave call"))
          (cond
            failed? (el/p {:role "alert"} "Could not join. Check room access and try again.")
            src (el/element :iframe {:title "Jitsi meeting" :src src :referrerpolicy "no-referrer"
                                     :allow "camera; microphone; fullscreen; display-capture; autoplay"})
            :else (el/p {:role "status"} "Joining…")))))))
