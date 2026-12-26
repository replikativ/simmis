(ns is.simm.desktop.chat.share
  "Share a screen with one room. The browser keeps the video. It sends a picture
   when something changed and, if asked to, what is heard, to be written down."
  (:require [cljs.reader :as edn]
            [clojure.string :as str]
            [is.simm.desktop.chat.sampling :as sampling]
            [org.replikativ.spindel.dom.elements :as el]))

(def ^:private segment-ms "How much speech is turned into text at a time." 30000)
(def ^:private heartbeat-ms 30000)
(def ^:private max-pixels "Text stays readable, and a picture small." 3200000)

(defn supported? [] (boolean (some-> js/navigator.mediaDevices .-getDisplayMedia)))

(defn- post! [path token headers body & [closing?]]
  (-> (js/fetch path #js {:method "POST" :body body :keepalive (boolean closing?)
                          :headers (clj->js (assoc headers "Authorization" (str "Bearer " token)))})
      (.then #(.text %))
      (.then edn/read-string)
      (.catch (fn [_] {:error :unavailable}))))

(defn- control! [token data & [closing?]]
  (post! "/screen" token {"Content-Type" "application/edn"} (pr-str data) closing?))

(defn- ticker
  "Call f every two seconds. A page in the background, which is where a page is
   while its owner shows something else, slows its own timers down but not those
   of a worker."
  [f]
  (let [url (js/URL.createObjectURL (js/Blob. #js ["setInterval(() => postMessage(0), 2000)"] #js {:type "text/javascript"}))
        worker (js/Worker. url)]
    (set! (.-onmessage worker) f)
    #(do (.terminate worker) (js/URL.revokeObjectURL url))))

(defn- canvas [w h] (doto (js/document.createElement "canvas") (-> .-width (set! w)) (-> .-height (set! h))))

(defn- draw
  "The canvas with what the video shows now."
  [video]
  (let [w (.-videoWidth video) h (.-videoHeight video)
        scale (min 1 (js/Math.sqrt (/ max-pixels (* w h))))
        c (canvas (js/Math.round (* w scale)) (js/Math.round (* h scale)))]
    (.drawImage (.getContext c "2d" #js {:willReadFrequently true}) video 0 0 (.-width c) (.-height c))
    c))

(defn- brightness
  "Green alone stands for it, and is quick to take."
  [c]
  (let [pixels (.-data (.getImageData (.getContext c "2d") 0 0 (.-width c) (.-height c)))
        n (quot (.-length pixels) 4)
        out (js/Uint8Array. n)]
    (dotimes [i n] (aset out i (aget pixels (+ 1 (* 4 i)))))
    out))

(defn- picture [c] (js/Promise. (fn [resolve _] (.toBlob c resolve "image/jpeg" 0.82))))

(defn- mixed
  "One audio track of everything that can be heard: the microphone and the
   sound of a shared tab."
  [context streams]
  (let [out (.createMediaStreamDestination context)]
    (doseq [stream streams :when (seq (.getAudioTracks stream))]
      (.connect (.createMediaStreamSource context (js/MediaStream. (.getAudioTracks stream))) out))
    (.-stream out)))

(defn- listen!
  "Record in stretches that each stand alone. The next one starts before the
   last one ends, so no word is lost between them."
  [stream segment!]
  (let [current (volatile! nil)
        begin! (fn []
                 (let [rec (js/MediaRecorder. stream #js {:mimeType "audio/webm" :audioBitsPerSecond 48000})]
                   (set! (.-ondataavailable rec) #(when (pos? (.. % -data -size)) (segment! (.-data %))))
                   (.start rec)
                   (vreset! current rec)))]
    (begin!)
    {:cut! (fn [] (let [old @current] (begin!) (.stop old)))
     :stop! (fn []
              (js/Promise. (fn [resolve _]
                             (let [rec @current]
                               (if (= "inactive" (.-state rec)) (resolve)
                                   (do (.addEventListener rec "stop" #(resolve) #js {:once true}) (.stop rec)))))))}))

(defn ask! [state {:keys [id title narration?]}]
  (if (#{:starting :live :ending} (get-in @state [:share :step]))
    (js/alert "You are already sharing your screen. Stop that first.")
    (swap! state assoc :share {:room id :title title :narration? narration? :step :asking})))

(defn discard!
  "Stop at once, without waiting for what is still on its way."
  [state]
  (when-let [{:keys [abandon!]} (:share @state)]
    (swap! state dissoc :share)
    (when abandon! (abandon!))))

(defn- carry!
  "Send pictures and speech of `screen` until it ends."
  [state token id screen sound]
  (let [current? #(= id (get-in @state [:share :id]))
        patch! (fn [m] (when (current?) (swap! state update :share merge m)))
        video (doto (js/document.createElement "video") (-> .-srcObject (set! screen)) (-> .-muted (set! true)))
        headers {"X-Share" id}
        sampler (volatile! {})
        beat (volatile! (js/Date.now))
        cut (volatile! (js/Date.now))
        speech (volatile! (js/Promise.resolve))
        over? (volatile! false)
        stop! (volatile! nil)
        refused! #(when (= :denied (:error %))
                    (@stop!)
                    (patch! {:notice "Sharing ended. The room no longer accepts your screen."}))
        segment! (fn [blob]
                   (vswap! speech
                           (fn [before]
                             (.then before
                                    #(.then (post! "/screen/sound" token (assoc headers "Content-Type" "audio/webm") blob)
                                            (fn [{:keys [error]}]
                                              (when error (patch! {:notice "Some of what was said could not be written down."}))))))))
        recorder (when sound (listen! sound segment!))
        send! (fn [frame]
                (-> (picture frame)
                    (.then #(post! "/screen/picture" token (assoc headers "Content-Type" "image/jpeg") %))
                    (.then (fn [{:keys [ok] :as reply}]
                             (vswap! sampler sampling/answer (boolean ok))
                             (if ok
                               (when (current?)
                                 (swap! state update :share #(-> % (dissoc :problem) (update :sent inc))))
                               (do (refused! reply)
                                   (patch! {:problem "Pictures do not reach Simmis. Trying again."})))))))
        tick! (fn []
                (let [now (js/Date.now)]
                  (when (and (>= (.-readyState video) 2) (sampling/due? @sampler now))
                    (let [frame (draw video)]
                      (when (:pending (vswap! sampler sampling/request now (brightness frame))) (send! frame))))
                  (when (and recorder (>= (- now @cut) segment-ms))
                    (vreset! cut now) ((:cut! recorder)))
                  (when (>= (- now @beat) heartbeat-ms)
                    (vreset! beat now)
                    (.then (control! token {:share id :event "heartbeat"}) refused!))))
        still! (ticker tick!)
        release! (fn []
                   (still!)
                   (doseq [stream (remove nil? [screen sound]) track (array-seq (.getTracks stream))] (.stop track)))]
    (vreset! stop!
             (fn []
               (when-not @over?
                 (vreset! over? true)
                 (patch! {:step :ending})
                 (-> (if recorder ((:stop! recorder)) (js/Promise.resolve))
                     (.then (fn [] (release!) @speech))
                     (.then #(control! token {:share id :event "stop"}))
                     (.then (fn [_]
                              (when (current?)
                                (if (get-in @state [:share :notice])
                                  (patch! {:step :over :abandon! nil})
                                  (swap! state dissoc :share)))))))))
    (set! (.-onended (first (.getVideoTracks screen))) (fn [_] (@stop!)))
    (.play video)
    {:stop! (fn [_] (@stop!) nil)
     :abandon! (fn []
                 (when-not @over?
                   (vreset! over? true)
                   (release!)
                   (control! token {:share id :event "stop"} true)))}))

(defn start!
  "Runs from a click, which the browser asks for before it offers screens."
  [state token listen?]
  (let [{:keys [room step]} (:share @state)
        waiting (js-obj)
        mine? #(identical? waiting (get-in @state [:share :waiting]))
        context (when listen? (js/AudioContext.))
        opened (volatile! [])
        keep! (fn [stream] (vswap! opened conj stream) stream)
        close! (fn []
                 (doseq [stream @opened track (array-seq (.getTracks stream))] (.stop track))
                 (when context (.close context)))]
    (when (= :asking step)
      (swap! state update :share assoc :step :starting :waiting waiting)
      (-> (.getDisplayMedia js/navigator.mediaDevices #js {:video #js {:frameRate 5} :audio (boolean listen?)})
          (.then (fn [screen]
                   (keep! screen)
                   (-> (if listen?
                         (-> (.getUserMedia js/navigator.mediaDevices #js {:audio true})
                             (.then keep!) (.catch (fn [_] nil)))
                         (js/Promise.resolve nil))
                       (.then (fn [mic]
                                (let [heard (when listen? (filterv #(seq (.getAudioTracks %)) (remove nil? [screen mic])))]
                                  (-> (control! token {:event "start" :room room :sound (boolean (seq heard))})
                                      (.then (fn [{:keys [share]}]
                                               (cond
                                                 (and share (mine?))
                                                 (do (swap! state update :share
                                                            #(-> % (dissoc :waiting)
                                                                 (assoc :step :live :id share :sent 0 :listening? (boolean (seq heard))
                                                                        :note (cond (not listen?) nil
                                                                                      (empty? heard) "No sound is shared, so nothing is written down."
                                                                                      (nil? mic) "The microphone is off. Only the sound of the tab is written down."))))
                                                     (let [{:keys [abandon!] :as running} (carry! state token share screen (when (seq heard) (mixed context heard)))]
                                                       (swap! state update :share merge running
                                                              {:abandon! (fn [] (abandon!) (close!))})))
                                                 share (do (close!) (control! token {:share share :event "stop"}))
                                                 :else (do (close!)
                                                           (when (mine?)
                                                             (swap! state update :share assoc :step :over
                                                                    :notice "This room does not accept your screen."))))))))))))) 
          (.catch (fn [_]
                    ;; Choosing nothing in the browser's own window is a way to say no.
                    (close!)
                    (when (mine?) (swap! state dissoc :share))))))))

(defn bar [{:keys [share]} dispatch!]
  (when-let [{:keys [step room id title narration? listening? sent note problem notice stop!]} share]
    (el/section {:class (str "share-bar" (when (= :asking step) " asking")) :aria-label "Screen sharing"}
      (case step
        (:asking :starting)
        (el/div {:key "ask"}
          (el/strong {} (str "Share your screen with " title "?"))
          (el/p {} "Assistants of this room can look at pictures of what changes on your screen, at most every 20 seconds. Other people see that you are sharing, not the pictures. You can look through them and delete them.")
          (when narration?
            (el/element :label {}
              (el/input {:type "checkbox" :name "listen" :disabled (= :starting step)})
              " Write down what is said, from your microphone and the sound of a shared tab, and post it here when you stop. Speech becomes text on this server."))
          (el/div {:class "share-actions"}
            (el/button {:class "desk-action primary" :disabled (= :starting step)
                        :on-click #(dispatch! [:share-screen
                                               (boolean (some-> (.closest (.-currentTarget %) ".share-bar")
                                                                (.querySelector "input") .-checked))])}
              (if (= :starting step) "Waiting for the browser…" "Choose what to share"))
            (el/button {:class "desk-action" :on-click #(dispatch! [:unshare-screen])} "Cancel")))
        (el/div {:key "live" :class "share-actions"}
          (el/span {:role "status"}
            (el/strong {} (case step :live (str "Sharing your screen with " title)
                                :ending "Finishing" "Not sharing"))
            (when (= :live step)
              (when listening? " · writing down what is said"))
            (when (and (= :ending step) listening?) " · writing down the last words"))
          (when (and note (= :live step)) (el/span {} note))
          (when-let [trouble (or notice (when (= :live step) problem))] (el/span {:role "alert"} trouble))
          (when (= :live step)
            (el/button {:class "desk-action" :title "See the pictures taken so far" :disabled (zero? sent)
                        :on-click #(dispatch! [:screen-pictures {:room room :share id}])}
              (str sent (if (= 1 sent) " picture" " pictures"))))
          (when (= :live step) (el/button {:class "desk-action" :on-click stop!} "Stop sharing"))
          (when (= :over step) (el/button {:class "desk-action" :on-click #(dispatch! [:unshare-screen])} "Close")))))))

;; What somebody shared earlier

(defn card [dispatch! room {:keys [id who start end sound? pictures transcript mine? cleared?]} thread!]
  (let [act (fn [label event] (el/button {:class "thread-action" :on-click #(dispatch! event)} label))]
    (el/div {:class "meeting-card"}
      (el/strong {} (if end (str who " shared their screen · " (max 1 (js/Math.round (/ (- end start) 60000))) " min")
                        (str who " is sharing their screen")))
      (el/span {} (cond (and (not end) sound?) " · What is said is written down"
                        cleared? " · Pictures deleted"
                        end (str " · " pictures (if (= 1 pictures) " picture" " pictures"))
                        :else ""))
      (when transcript (el/button {:class "thread-action" :on-click thread!} "View transcript"))
      (when (and mine? (not cleared?))
        (el/button {:class "desk-action" :on-click #(dispatch! [:screen-pictures {:room room :share id}])} "See pictures"))
      (when (and mine? end (not cleared?))
        (act "Delete pictures" [:clear-screen {:room room :share id}])))))

(defn- show! [state send! {:keys [room share] :as shown} at]
  (swap! state assoc :pictures (assoc shown :at at))
  (when at
    (send! {:op :screen-pictures :room room :share share :at at}
           (fn [{:keys [base64]}]
             (swap! state update :pictures
                    #(cond-> % (= [share at] ((juxt :share :at) %)) (assoc :src (when base64 (str "data:image/jpeg;base64," base64)))))))))

(defn look! [state send! {:keys [room share] :as shown}]
  (send! (assoc shown :op :screen-pictures)
         (fn [{:keys [times error]}]
           (if error (js/alert "These pictures are not available.")
               (show! state send! {:room room :share share :times times} (peek times))))))

(defn step! [state send! at]
  (when-let [shown (:pictures @state)] (show! state send! (dissoc shown :src) at)))

(defn clear! [state send! shown]
  (when (js/confirm "Delete the pictures of this share, and the recording of what was said? What was posted in the room stays.")
    (send! (assoc shown :op :clear-screen)
           (fn [{:keys [error]}]
             (if error (js/alert "The pictures could not be deleted.") (swap! state dissoc :pictures))))))

(defn viewer [{:keys [pictures]} dispatch!]
  (when-let [{:keys [times at src]} pictures]
    (let [n (count (take-while #(not= at %) times))
          move (fn [label at] (el/button {:class "desk-action" :disabled (nil? at) :on-click #(dispatch! [:screen-picture at])} label))]
      (el/section {:class "picture-viewer" :aria-label "Pictures of your screen"}
        (el/div {:class "share-actions"}
          (el/strong {} (if at (str (.toLocaleTimeString (js/Date. at)) " · " (inc n) " of " (count times)) "No pictures"))
          (move "Earlier" (get times (dec n)))
          (move "Later" (get times (inc n)))
          (el/button {:class "desk-action" :on-click #(dispatch! [:close-pictures])} "Close"))
        (if src (el/img {:src src :alt "Your screen"})
            (when at (el/p {:role "status"} "Loading…")))))))
