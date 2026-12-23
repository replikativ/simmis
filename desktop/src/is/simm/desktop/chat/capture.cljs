(ns is.simm.desktop.chat.capture
  "A private browser recording. Only the microphone track can reach local
   speech recognition. Sharing the resulting text is a separate room command."
  (:require [cljs.reader :as edn]
            [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn discard! [state]
  (when-let [dispose! (get-in @state [:capture :dispose!])]
    (swap! state dissoc :capture)
    (dispose!)))

(defn- record! [stream mime rate done!]
  (let [rec (js/MediaRecorder. stream (clj->js (merge {:mimeType mime} rate)))
        chunks (array)]
    (set! (.-ondataavailable rec) #(when (pos? (.. % -data -size)) (.push chunks (.-data %))))
    (set! (.-onstop rec) #(done! (js/Blob. chunks #js {:type mime})))
    (.start rec 1000)
    rec))

(defn start! [state token {:keys [id title]} voice?]
  (if (:capture @state)
    (js/alert "Save or discard the current recording first.")
    (let [ticket (str (random-uuid))
          active? #(= ticket (get-in @state [:capture :ticket]))
          patch! #(when (active?) (swap! state update :capture merge %))
          tracks (atom [])
          timer (atom nil)
          abort (js/AbortController.)
          stop! (fn []
                  (js/clearTimeout @timer)
                  (doseq [track @tracks] (.stop track))
                  (reset! tracks []))
          dispose! (fn [] (stop!) (.abort abort))
          fail! #(patch! {:notice "Narration unavailable. You can still save the video."})
          transcribe! (fn [blob]
                        (when (active?)
                          (patch! {:notice "Transcribing microphone locally…"})
                          (-> (js/fetch "/narration"
                                        #js {:method "POST" :body blob :signal (.-signal abort)
                                             :headers #js {:Authorization (str "Bearer " token) "Content-Type" "audio/webm"}})
                              (.then #(.text %))
                              (.then (fn [body]
                                       (let [text (:text (edn/read-string body))]
                                         (if (str/blank? text) (fail!)
                                             (patch! {:text text :notice nil})))))
                              (.catch fail!))))
          ready! (fn [blob]
                   (when (active?)
                     (stop!)
                     (let [url (js/URL.createObjectURL blob)]
                       (patch! {:url url :recording? false
                                :dispose! #(do (dispose!) (js/URL.revokeObjectURL url))}))))]
      (swap! state assoc :capture {:ticket ticket :room id :title title :dispose! dispose!})
      (-> (.getDisplayMedia js/navigator.mediaDevices #js {:video #js {:frameRate 12} :audio false})
          (.then (fn [screen]
                   (reset! tracks (vec (array-seq (.getTracks screen))))
                   (if-not (active?) (stop!)
                     (do
                       (set! (.-onended (first @tracks)) stop!)
                       (when voice? (.getUserMedia js/navigator.mediaDevices #js {:audio true}))))))
          (.then (fn [mic]
                   (let [display (first @tracks)]
                     (when mic (swap! tracks into (array-seq (.getAudioTracks mic))))
                     (if (and (active?) display (= "live" (.-readyState display)))
                       (do
                         (record! (js/MediaStream. (to-array @tracks)) "video/webm" {:videoBitsPerSecond 1200000} ready!)
                         (when mic (record! mic "audio/webm" {:audioBitsPerSecond 48000} transcribe!))
                         (reset! timer (js/setTimeout stop! 300000))
                         (patch! {:recording? true :stop! stop!}))
                       (do (stop!) (when (active?) (discard! state)))))))
          (.catch (fn [_]
                    (stop!)
                    (when (active?) (discard! state)
                          (js/alert "Recording did not start. Check browser permissions."))))))))

(defn view [{:keys [capture enquiries]} dispatch!]
  (when-let [{:keys [recording? title room ticket url stop! text notice shared?]} capture]
    (el/section {:class "capture-bar" :aria-label "Screen recording"}
      (el/strong {} (str title " · " (cond recording? "Recording screen" url "Recording ready" :else "Selecting screen")))
      (when recording? (el/button {:class "thread-action" :on-click stop!} "Stop recording"))
      (when url (el/a {:href url :download (str "screen-" ticket ".webm")} "Save video"))
      (when notice (el/span {:role "status"} notice))
      (when (and text url (not shared?))
        (el/details {}
          (el/summary {} "Review narration")
          (el/p {} text)
          (el/button {:class "thread-action" :disabled (boolean (:waiting enquiries))
                      :on-click #(when (js/confirm (str "Share the narration with " title "? Room agents and wiki automation may send it to a model provider."))
                                   (dispatch! [:act {:op :import-transcript :command ticket :format "narration"
                                                     :room room :title title :text text}]))}
            "Share narration")))
      (when shared? (el/span {} "Narration shared"))
      (el/button {:class "thread-action" :on-click #(dispatch! [:discard-capture])} "Discard recording"))))
