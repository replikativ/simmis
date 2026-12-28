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
      (when (and (exists? js/MediaRecorder) (some-> js/navigator.mediaDevices .-getDisplayMedia)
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

(defn- consent? [live?]
  (js/confirm (str "Does everyone agree to transcription? "
                   (if live? "Everyone in the room can read what is said right away, also people who are not in the call, and so can its assistants when somebody asks them."
                       "Speech will be shared with the entire room.")
                   " It may go to an enabled wiki model.")))

(defn- connect! [state request! token room key src ticket offer? live?]
  ;; Use the scoped Jitsi iframe event protocol. Do not execute remote
  ;; external_api.js in the desktop origin or consume live transcript text.
  (let [scope-id (js/Date.now)
        scope (str "jitsi_meet_external_api_" scope-id)
        origin (.-origin (js/URL. src))
        current? #(= key (get-in @state [:meeting :ticket]))
        patch! #(when (current?) (swap! state update :meeting merge %))
        frame #(some-> (.querySelector js/document ".room-call iframe") .-contentWindow)
        send! (fn [method params]
                (when-let [target (frame)]
                  (.postMessage target (js/JSON.stringify #js {:postis true :scope scope :method method :params params}) origin)))
        joined? (atom false)
        wanted? (atom (and offer? (consent? live?)))
        captions! (fn []
                    (patch! {:status :requesting})
                    (send! "message" #js {:type "event" :data #js {:name "set-subtitles" :data #js [true true]}}))
        signal! (fn [event]
                  (request! token {:room room :ticket ticket :event event}
                            #(when (:error %) (patch! {:unconfirmed? true}))))
        handle! (fn [data]
                  (case (.-name data)
                    "video-conference-joined"
                    (when (compare-and-set! joined? false true)
                      (patch! {:joined? true})
                      (signal! "joined")
                      (when @wanted? (captions!)))
                    ("video-conference-left" "video-ready-to-close")
                    (swap! state dissoc :meeting)
                    "transcribing-status-changed"
                    (if (.-on data)
                      (do (patch! {:status :running}) (signal! "captions"))
                      (patch! {:status :off}))
                    nil))
        listener (fn [e]
                   (when (and (current?) (= origin (.-origin e)) (identical? (frame) (.-source e))
                              (string? (.-data e)))
                     (when-let [msg (try (js/JSON.parse (.-data e)) (catch :default _ nil))]
                       (when (and (.-postis msg) (= scope (.-scope msg)))
                         (let [params (.-params msg)]
                           (case (.-method msg)
                             "__ready__" (send! "__ready__" params)
                             "message" (when (and (= "event" (some-> params .-type)) (.-data params))
                                         (handle! (.-data params)))
                             nil))))))
        heartbeat (js/setInterval #(when @joined? (signal! "heartbeat")) 45000)]
    (.addEventListener js/window "message" listener)
    (patch! {:src (str src "&jitsi_meet_external_api_id=" scope-id)
             :status (if @wanted? :queued :off)
             :enable! #(when (consent? live?)
                         (reset! wanted? true)
                         (if @joined? (captions!) (patch! {:status :queued})))
             :dispose! (fn []
                         (.removeEventListener js/window "message" listener)
                         (js/clearInterval heartbeat)
                         (signal! "left"))})))

(defn join! [state request! token room]
  (let [current (:meeting @state)
        info (nav/room-info (get-in @state [:enquiries :directory]) room)]
    (cond
      (= room (:room current)) (swap! state assoc-in [:meeting :small?] false)
      (or (nil? current) (js/confirm "Leave the current call and open this room’s call?"))
      (let [key (random-uuid)]
        (swap! state assoc :meeting {:room room :ticket key})
        (request! token {:room room}
                  (fn [{:keys [src ticket]}]
                    (when (= key (get-in @state [:meeting :ticket]))
                      (if src
                        (connect! state request! token room key src ticket (and (:captions? info) (:offer-captions? info)) (:live-speech? info))
                        (swap! state assoc-in [:meeting :failed?] true)))))))))

(defn view [{:keys [meeting enquiries]} dispatch!]
  (when-let [{:keys [room src small? failed? joined? enable! status unconfirmed?]} meeting]
    (let [info (nav/room-info (:directory enquiries) room)]
      (when (:meeting? info)
        (el/section {:class (str "room-call" (when small? " minimized")) :aria-label "Room call"}
          (el/div {:class "call-bar"}
            (el/strong {} (str (:title info) " · Jitsi"))
            (when unconfirmed? (el/element :small {:role "alert"} "Room history not confirmed"))
            (when (and (:captions? info) src)
              (case status
                :running (el/span {:role "status"} "Transcribing · shared with room")
                :queued (el/span {:role "status"} "Transcription selected · join below")
                :requesting (el/span {:role "status"} "Waiting for transcription · check CC in Jitsi")
                (el/button {:class "thread-action" :on-click enable!}
                  (if joined? "Start transcription" "Join with transcription"))))
            (el/button {:class "thread-action" :on-click #(dispatch! [:toggle-call])}
              (if small? "Restore call" "Minimize call"))
            (el/button {:class "thread-action" :on-click #(dispatch! [:leave-call])} "Leave call"))
          (cond
            failed? (el/p {:role "alert"} "Could not join. Check room access and try again.")
            src (el/element :iframe {:title "Jitsi meeting" :src src :referrerpolicy "no-referrer"
                                     :allow "camera; microphone; fullscreen; display-capture; autoplay"})
            :else (el/p {:role "status"} "Joining…")))))))
