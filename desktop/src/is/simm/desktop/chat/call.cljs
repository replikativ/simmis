(ns is.simm.desktop.chat.call
  "One ephemeral call per desktop, independent of the active column."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.ui.controls :as ui]
            [is.simm.desktop.workspace.navigation :as nav]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- transcript-picker [{:keys [pane directory waiting]} dispatch!]
  (let [room (layout/room pane)
        name (:title (nav/room-info directory room))]
    (el/span {}
      (el/button {:class "thread-action" :disabled (boolean waiting)
                  :title "Share a short WebVTT meeting transcript with this room"
                  :on-click #(.click (.. % -currentTarget -nextElementSibling))}
        "Import transcript")
      (el/input
       {:type "file" :hidden true :accept ".vtt,text/vtt" :aria-label "WebVTT file"
        :on-change
        (fn [e]
          (let [input (.-currentTarget e)
                file (aget (.-files input) 0)]
            (set! (.-value input) "")
            (when file
              (if (> (.-size file) 48000)
                (js/alert "Choose a shorter WebVTT file (up to 12,000 characters).")
                (-> (.text file)
                    (.then (fn [text]
                             (when (.-isConnected input)
                               (cond
                                 (or (> (count text) 12000) (not (re-find #"^WEBVTT(?:\s|$)" text)))
                                 (js/alert "Choose a WebVTT transcript of up to 12,000 characters.")
                                 (js/confirm (str "Share " (.-name file) " with " name "?\n\n"
                                                  "The transcript will remain in room history. Room agents and enabled wiki automation may send it to a model provider. Only share with permission."))
                                 (dispatch! [:act {:op :import-transcript :room room :text text
                                                   :title (subs (.-name file) 0 (min 120 (count (.-name file))))} pane])))))
                    (.catch (fn [_] (js/alert "Could not read the transcript."))))))))}))))

(defn tools [{:keys [pane directory] :as state} dispatch!]
  (let [room (layout/room pane)
        info (nav/room-info directory room)]
    (el/details {:class "room-source"}
      (el/summary {} "Meetings and recordings")
      (when (:meeting? info)
        (el/button {:class "thread-action" :on-click #(dispatch! [:meeting room])} "Open call"))
      (when (ui/allowed? state :import-transcript)
        (transcript-picker state dispatch!))
      (when (and (exists? js/MediaRecorder) (.-getDisplayMedia js/navigator.mediaDevices)
                 (.isTypeSupported js/MediaRecorder "video/webm"))
        (el/div {}
          (el/p {} "Record up to five minutes. Video stays in this browser until you save or discard it.")
          (when (:narration? info)
            (el/element :label {}
              (el/input {:type "checkbox" :name "narrate"})
              " Include microphone and transcribe locally. Review before sharing."))
          (el/button {:class "thread-action"
                      :on-click (fn [e]
                                  (dispatch! [:capture info
                                              (boolean (some-> (.. e -currentTarget -parentElement)
                                                               (.querySelector "input") .-checked))]))}
            "Record screen"))))))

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
            (when (and (:captions? info) (not small?))
              (el/element :small {} "With consent, start closed captions in Jitsi. Speech is shared with this room and any enabled wiki agent."))
            (el/button {:class "thread-action" :on-click #(dispatch! [:toggle-call])}
              (if small? "Restore call" "Minimize call"))
            (el/button {:class "thread-action" :on-click #(dispatch! [:leave-call])} "Leave call"))
          (cond
            failed? (el/p {:role "alert"} "Could not join. Check room access and try again.")
            src (el/element :iframe {:title "Jitsi meeting" :src src :referrerpolicy "no-referrer"
                                     :allow "camera; microphone; fullscreen; display-capture; autoplay"})
            :else (el/p {:role "status"} "Joining…")))))))
