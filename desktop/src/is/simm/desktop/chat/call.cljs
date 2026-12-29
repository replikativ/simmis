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

(def ^:private kinds [:transcript :video])

(defn- about
  "What the room decided about writing its calls down, or recording their video."
  [info kind]
  (case kind
    :transcript {:here? (:captions? info) :runs? (:transcript (:call-goes-on info)) :default? (:offer-captions? info) :off (:call-off info)
                 :wished? (contains? (:call-wished info) :transcript)}
    :video {:here? (:records-calls? info) :runs? (:video (:call-goes-on info)) :default? (:offer-video? info) :off (:video-off info) :busy? (:video-busy? info)
            :wished? (contains? (:call-wished info) :video)}))

(defn- stopped? [{:keys [off busy?]}] (boolean (or off busy?)))

(defn follow!
  "Do what the people of the call decided. Jitsi writes down as long as one browser
   asks for it, so all of them stop asking when somebody turns it off. A recording
   ends when a moderator asks, and no browser knows whether it is one, so all do."
  [{:keys [meeting enquiries]}]
  (when-let [decided! (:decided! meeting)]
    (decided! (nav/room-info (:directory enquiries) (:room meeting)))))

(defn- connect! [state request! token room key src ticket {:keys [title] :as info}]
  ;; Use the scoped Jitsi iframe event protocol. Do not execute remote
  ;; external_api.js in the desktop origin or consume live transcript text.
  (let [scope-id (js/Date.now)
        scope (str "jitsi_meet_external_api_" scope-id)
        origin (.-origin (js/URL. src))
        current? #(= key (get-in @state [:meeting :ticket]))
        patch! #(when (current?) (swap! state update :meeting merge %))
        show! (fn [kind value] (when (current?) (swap! state update-in [:meeting kind] merge value)))
        frame #(some-> (.querySelector js/document ".room-call iframe") .-contentWindow)
        send! (fn [method params]
                (when-let [target (frame)]
                  (.postMessage target (js/JSON.stringify #js {:postis true :scope scope :method method :params params}) origin)))
        joined? (atom false)
        ;; Of each kind: whether this person wants it, whether they chose that themselves or said no
        ;; before joining, whether it is stopped for everyone and whether it runs. Only who unticks the box decides for the others. A room
        ;; that does without by default does not. What goes on already is ticked, so that nobody joins unaware.
        offered? (fn [{:keys [here? default? runs? wished?]}] (boolean (and here? (or default? runs? wished?))))
        now (atom (into {} (for [kind kinds :let [{:keys [here?] :as facts} (about info kind)]]
                             [kind {:here? here? :wanted? (offered? facts) :chosen? false :refused? false
                                    :stopped? (stopped? facts) :running? false}])))
        put! (fn [kind value] (swap! now update kind merge value))
        command! (fn [kind on?]
                   (send! "message"
                     (clj->js {:type "event"
                               :data (case kind
                                       :transcript {:name "set-subtitles" :data [on? on?]}
                                       :video (if on? {:name "start-recording" :data [{:mode "file" :shouldShare false}]}
                                                  {:name "stop-recording" :data ["file" false]}))})))
        signal! (fn [event & [then!]]
                  (request! token {:room room :ticket ticket :event event}
                            #(if (:error %) (patch! {:unconfirmed? true}) (when then! (then! %)))))
        ;; One browser starts it. The others ask for the transcriber when it runs, so that it stays for them.
        ask! (fn [kind]
               (let [open? #(let [{:keys [wanted? stopped?]} (@now kind)] (and wanted? (not stopped?)))]
                 (when (and @joined? (open?))
                   (if (:running? (@now kind))
                     (when (= kind :transcript) (command! kind true))
                     (do (show! kind {:status :requesting})
                         (signal! (str (name kind) "-ask") #(when (and (:start? %) (open?)) (command! kind true))))))))
        ran! (fn [kind on?]
               (put! kind {:running? on?})
               (show! kind {:status (if on? :running :off)})
               (when (and (= kind :video) (not on?)) (signal! "video-ended"))
               (cond (and on? (:stopped? (@now kind))) (do (when (= kind :video) (signal! "video")) (command! kind false))
                     on? (do (signal! ({:transcript "captions" :video "video"} kind)) (ask! kind))
                     ;; It was turned off and on again, and this was the one that left
                     :else (ask! kind)))
        handle! (fn [data]
                  (case (.-name data)
                    "video-conference-joined"
                    (when (compare-and-set! joined? false true)
                      (patch! {:joined? true})
                      (signal! "joined" (fn [_]
                                          (doseq [kind kinds :let [{:keys [refused? stopped? chosen? wanted?]} (@now kind)]]
                                            (cond stopped? nil
                                                  refused? (signal! (str (name kind) "-off"))
                                                  :else (do (when (and chosen? wanted?) (signal! (str (name kind) "-on")))
                                                            (ask! kind)))))))
                    ("video-conference-left" "video-ready-to-close")
                    (swap! state dissoc :meeting)
                    "transcribing-status-changed" (ran! :transcript (boolean (.-on data)))
                    "recording-status-changed"
                    ;; Jitsi also sends this when the transcriber comes or goes, for a mode other than file
                    (when (= "file" (.-mode data))
                      (if-let [error (.-error data)]
                        (do (when (:running? (@now :video)) (signal! "video-ended"))
                            (put! :video {:running? false})
                            (show! :video {:status :off})
                            (signal! (if (#{"busy" "resource-constraint" "service-unavailable"} error) "video-busy" "video-failed")))
                        (when (not= (boolean (.-on data)) (:running? (@now :video)))
                          (ran! :video (boolean (.-on data))))))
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
        heartbeat (js/setInterval #(when @joined?
                                     (signal! "heartbeat")
                                     (doseq [kind kinds :let [{:keys [running? stopped?]} (@now kind)]]
                                       (cond (not running?) (ask! kind)
                                             ;; Who was no moderator then can be one now
                                             (and stopped? (= kind :video)) (command! kind false))))
                                  45000)]
    (.addEventListener js/window "message" listener)
    (patch! {:src (str src "&config.localSubject=" (js/encodeURIComponent (js/JSON.stringify title))
                       "&jitsi_meet_external_api_id=" scope-id)
             :transcript {:status :off :wanted? (:wanted? (:transcript @now))}
             :video {:status :off :wanted? (:wanted? (:video @now))}
             ;; Before joining
             :choose! (fn [kind on?]
                        (put! kind {:wanted? on? :chosen? true :refused? (not on?)})
                        (show! kind {:wanted? on?}))
             ;; In the call
             :turn! (fn [kind on?]
                      (put! kind {:wanted? on?})
                      ;; The others hear of it too. Only some browsers can start a recording.
                      (signal! (str (name kind) (if on? "-on" "-off")))
                      (when on? (ask! kind)))
             :decided! (fn [info]
                         (when-not @joined?
                           (doseq [kind kinds
                                   :let [{:keys [wanted? chosen?]} (@now kind) offered (offered? (about info kind))]
                                   :when (and (not chosen?) (not= wanted? offered))]
                             (put! kind {:wanted? offered})
                             (show! kind {:wanted? offered})))
                         (doseq [kind kinds
                                 :let [before (:stopped? (@now kind)) facts (about info kind) after (stopped? facts)]
                                 :when (not= before after)]
                           (put! kind {:stopped? after})
                           (when @joined?
                             (cond after (do (show! kind {:status (if (:running? (@now kind)) :running :off)})
                                             (when (:off facts) (command! kind false)))
                                   ;; Somebody wants it again
                                   :else (do (put! kind {:wanted? true}) (ask! kind)))))
                         (when @joined?
                           (doseq [kind kinds
                                   :when (and (:wished? (about info kind)) (not (:wanted? (@now kind))) (not (:stopped? (@now kind))))]
                             (put! kind {:wanted? true})
                             (ask! kind))))
             :dispose! (fn []
                         (.removeEventListener js/window "message" listener)
                         (js/clearInterval heartbeat)
                         (signal! "left"))})))

(defn join! [state request! token room]
  (let [current (:meeting @state)
        info #(nav/room-info (get-in @state [:enquiries :directory]) room)]
    (cond
      (= room (:room current)) (swap! state assoc-in [:meeting :small?] false)
      (or (nil? current) (js/confirm "Leave the current call and open this room’s call?"))
      (let [key (random-uuid)]
        (swap! state assoc :meeting {:room room :ticket key})
        (request! token {:room room}
                  (fn [{:keys [src ticket]}]
                    (when (= key (get-in @state [:meeting :ticket]))
                      (if src
                        (connect! state request! token room key src ticket (info))
                        (swap! state assoc-in [:meeting :failed?] true)))))))))

(defn- who-gets [{:keys [live-speech?]} kind]
  (str (case kind
         :transcript (str (if live-speech? "Everyone in this room can read it right away, and its assistants when somebody asks them."
                              "Everyone in this room can read it after the call.")
                          " It may go to an enabled wiki model.")
         :video "Everyone who can read the room’s Memory can watch it after the call. It stays until somebody deletes it, and in the history until an admin erases it for good.")
       " Anyone in the call can turn it off."))

(def ^:private words
  {:transcript {:choice "Write down what is said" :notice "This call is written down."
                :running "Writing down · shared with room" :requesting "Waiting for the transcriber"
                :none "Not written down" :stop "Turn off for everyone" :again "Write down for everyone"}
   :video {:choice "Record video" :notice "This call is recorded, with pictures and sound."
           :running "Recording · shared with room" :requesting "Waiting for the recorder"
           :none "Not recorded" :stop "Stop recording for everyone" :again "Record for everyone"}})

(defn- choice
  "Whether the call is written down or recorded, and the way out."
  [kind info {:keys [joined? choose! turn!] :as meeting}]
  (let [{:keys [here? off busy? runs?]} (about info kind)
        {:keys [wanted? status]} (kind meeting)
        {:keys [running requesting none stop again] :as text} (words kind)]
    (when here?
      (cond
        ;; What is said is refused at once. A video goes on until Jitsi confirms its end
        (and off (= kind :video) (or runs? (= status :running)))
        (el/span {:class "call-choice"} (el/span {:role "status"} (str "Still recording · turned off by " off)))
        (or off busy?)
        (el/span {:class "call-choice"}
          (el/span {:role "status"} (str none (if off (str " · turned off by " off) " · the recorder is busy or not running")))
          (when joined? (el/button {:class "thread-action" :on-click #(turn! kind true)} (if off again "Try to record again"))))
        (not joined?)
        (el/element :label {:class "call-choice" :title (who-gets info kind)}
          (el/input {:type "checkbox" :checked (boolean wanted?) :on-change #(choose! kind (.. % -target -checked))})
          (str " " (:choice text)))
        :else
        (el/span {:class "call-choice" :title (who-gets info kind)}
          (case status
            :running (el/span {:role "status"} running)
            :requesting (el/span {:role "status"} requesting)
            nil)
          (if (= status :off)
            (el/button {:class "thread-action" :on-click #(turn! kind true)} (:choice text))
            (el/button {:class "thread-action" :on-click #(turn! kind false)} stop)))))))

(defn view [{:keys [meeting enquiries]} dispatch!]
  (when-let [{:keys [room src small? failed? joined? unconfirmed?]} meeting]
    (let [info (nav/room-info (:directory enquiries) room)]
      (when (:meeting? info)
        (el/section {:class (str "room-call" (when small? " minimized")) :aria-label "Room call"}
          (el/div {:class "call-bar"}
            (el/strong {} (:title info))
            (when unconfirmed? (el/element :small {:role "alert"} "Room history not confirmed"))
            (when src (choice :transcript info meeting))
            (when src (choice :video info meeting))
            (el/button {:class "thread-action" :on-click #(dispatch! [:toggle-call])}
              (if small? "Restore call" "Minimize call"))
            (el/button {:class "thread-action" :on-click #(dispatch! [:leave-call])} "Leave call"))
          ;; Always there. If the frame changed its place on the page, the call would start again.
          (el/div {:class "call-notices"}
            (mapv (fn [kind]
                    (when (and src (not joined?) (not small?) (or (:runs? (about info kind))
                                       (and (:wanted? (kind meeting)) (not (stopped? (about info kind))))))
                      (el/p {:key kind :class "call-notice"} (str (:notice (words kind)) " " (who-gets info kind)))))
                  kinds))
          (cond
            failed? (el/p {:role "alert"} "Could not join. Check room access and try again.")
            src (el/element :iframe {:title "Jitsi meeting" :src src :referrerpolicy "no-referrer"
                                     :allow "camera; microphone; fullscreen; display-capture; autoplay"})
            :else (el/p {:role "status"} "Joining…")))))))
