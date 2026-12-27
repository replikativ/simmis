(ns is.simm.desktop.chat.share
  "Share a screen with one room. The browser sends a picture when something
   changed and, as chosen, the video and what is heard, to be written down."
  (:require [cljs.reader :as edn]
            [is.simm.desktop.chat.sampling :as sampling]
            [org.replikativ.spindel.dom.elements :as el]))

(def ^:private segment-ms "How much speech is turned into text at a time." 30000)
(def ^:private heartbeat-ms 30000)
(def ^:private part-ms "How long one part of the video is. A damaged one takes no other with it." 120000)
(def ^:private piece-ms "How much video at most is lost when the page dies." 5000)
(def ^:private max-waiting "How much video waits in memory while Simmis cannot be reached." 60000000)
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
  "The canvas with this frame, which has these measures."
  [frame w h]
  (let [scale (min 1 (js/Math.sqrt (/ max-pixels (* w h))))
        c (canvas (js/Math.round (* w scale)) (js/Math.round (* h scale)))]
    (.drawImage (.getContext c "2d" #js {:willReadFrequently true}) frame 0 0 (.-width c) (.-height c))
    c))

(defn- view!
  "What a screen shows now: `:draw!` answers a canvas, or nil before the first
   frame. The frames are taken from the capture itself, as the recorder of the
   video does. A video element, for browsers that cannot do that, may stay at its
   first frame when a window or a whole screen is shared."
  [screen]
  (if (exists? js/MediaStreamTrackProcessor)
    (let [reader (-> (js/MediaStreamTrackProcessor. #js {:track (first (.getVideoTracks screen))}) .-readable .getReader)
          latest (volatile! nil)
          swap-in! (fn [frame] (some-> @latest .close) (vreset! latest frame))
          read! (fn read! []
                  (-> (.read reader)
                      (.then (fn [result]
                               ;; The browser stops when frames are not given back.
                               (if (.-done result) (swap-in! nil)
                                   (do (swap-in! (.-value result)) (read!)))))
                      (.catch (fn [_] (swap-in! nil)))))]
      (read!)
      {:draw! #(when-let [frame @latest] (draw frame (.-displayWidth frame) (.-displayHeight frame)))
       :end! #(.catch (.cancel reader) (fn [_] nil))})
    (let [video (doto (js/document.createElement "video") (-> .-srcObject (set! screen)) (-> .-muted (set! true)))]
      (.play video)
      {:draw! #(when (>= (.-readyState video) 2) (draw video (.-videoWidth video) (.-videoHeight video)))
       :end! #(set! (.-srcObject video) nil)})))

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
                 (let [rec (js/MediaRecorder. stream #js {:mimeType "audio/webm" :audioBitsPerSecond 48000}) began (js/Date.now)]
                   (set! (.-ondataavailable rec) #(when (pos? (.. % -data -size)) (segment! (.-data %) began)))
                   (.start rec)
                   (vreset! current rec)))]
    (begin!)
    {:cut! (fn [] (let [old @current] (begin!) (.stop old)))
     :stop! (fn []
              (js/Promise. (fn [resolve _]
                             (let [rec @current]
                               (if (= "inactive" (.-state rec)) (resolve)
                                   (do (.addEventListener rec "stop" #(resolve) #js {:once true}) (.stop rec)))))))}))

(def ^:private film-type
  (delay (when (exists? js/MediaRecorder)
           (some #(when (.isTypeSupported js/MediaRecorder %) %)
                 ["video/webm;codecs=vp9,opus" "video/webm;codecs=vp8,opus" "video/webm"]))))

(defn- film!
  "Record `stream` in parts that each play alone, and send every part in pieces,
   in order. A piece that did not arrive is sent again by the next `tick!`. When
   a part cannot be completed, a new one starts, and `lost!` hears of the gap."
  [stream post-piece! {:keys [lost! full! refused!]}]
  (let [current (volatile! nil) number (volatile! -1) queue (volatile! []) sending (volatile! nil)
        spoiled (volatile! #{}) over? (volatile! false)
        begin! (fn []
                 (let [part (vswap! number inc) began (js/Date.now) pieces (volatile! -1)
                       rec (js/MediaRecorder. stream #js {:mimeType @film-type :videoBitsPerSecond 1200000 :audioBitsPerSecond 48000})]
                   (set! (.-ondataavailable rec)
                         (fn [event]
                           (when (and (pos? (.. event -data -size)) (not (@spoiled part)) (not= :failed @over?))
                             (vswap! queue conj {:part part :piece (vswap! pieces inc) :began began :blob (.-data event)
                                                 :length (- (js/Date.now) began)}))))
                   (.start rec piece-ms)
                   (vreset! current {:rec rec :part part :began began})))
        end! (fn [{:keys [rec]}]
               (js/Promise. (fn [resolve _]
                              (if (= "inactive" (.-state rec)) (resolve)
                                  (do (.addEventListener rec "stop" #(resolve) #js {:once true}) (.stop rec))))))
        cut! (fn [] (let [old @current] (begin!) (end! old)))
        spoil! (fn [part]
                 (vswap! spoiled conj part)
                 (vswap! queue #(filterv (fn [p] (not= part (:part p))) %))
                 (lost!)
                 (when (and (not @over?) (= part (:part @current))) (cut!)))
        give-up! (fn [] (vreset! over? :failed) (vreset! queue []) (end! @current))]
    (letfn [(send! []
              (or @sending
                  (when-let [{:keys [part piece began blob length]} (first @queue)]
                    (vreset! sending
                             (-> (post-piece! {"X-Part" (str part) "X-Piece" (str piece) "X-Age" (str (- (js/Date.now) began)) "X-Length" (str length)} blob)
                                 (.then (fn [{:keys [ok error]}]
                                          (vreset! sending nil)
                                          (cond
                                            ok (do (vswap! queue #(if (= [part piece] ((juxt :part :piece) (first %))) (vec (rest %)) %)) (send!))
                                            (= :denied error) (do (give-up!) (refused!) nil)
                                            (= :space error) (do (give-up!) (full!) nil)
                                            (= :unavailable error) nil
                                            :else (do (spoil! part) (send!))))))))))]
      (begin!)
      {:tick! (fn []
                (when-not @over?
                  (when (>= (- (js/Date.now) (:began @current)) part-ms) (cut!))
                  (when (< max-waiting (transduce (map #(.-size (:blob %))) + 0 @queue))
                    (spoil! (:part (first @queue)))))
                (send!))
       :end! (fn []
               (when-not (= :failed @over?) (vreset! over? true) (end! @current)))
       ;; What is left is tried once more, and does not hold up the end.
       :drain! (fn []
                 (-> (js/Promise.resolve @sending) (.then (fn [] (send!)))
                     (.then (fn [] (when (seq @queue) (lost!))))))})))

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
  "Send pictures, video and speech of `screen` until it ends. `close!` gives
   back all that the browser let us use, the microphone too."
  [state token id screen {:keys [sound written? film? close!]}]
  (let [current? #(= id (get-in @state [:share :id]))
        patch! (fn [m] (when (current?) (swap! state update :share merge m)))
        view (view! screen)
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
        segment! (fn [blob began]
                   (vswap! speech
                           (fn [before]
                             (.then before
                                    #(.then (post! "/screen/sound" token (assoc headers "Content-Type" "audio/webm" "X-Age" (str (- (js/Date.now) began))) blob)
                                            (fn [{:keys [error]}]
                                              (when error (patch! {:notice "Some of what was said could not be written down."}))))))))
        recorder (when (and sound written?) (listen! sound segment!))
        film (when film?
               (film! (js/MediaStream. (to-array (concat (.getVideoTracks screen) (some-> sound .getAudioTracks))))
                      (fn [place blob] (post! "/screen/video" token (merge headers place {"Content-Type" "video/webm"}) blob))
                      {:lost! #(patch! {:gap? true})
                       :full! #(patch! {:filming? false :note "The disk of the server is nearly full, so the video stopped. Pictures go on."})
                       :refused! #(refused! {:error :denied})}))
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
                  (when (sampling/due? @sampler now)
                    (when-let [frame ((:draw! view))]
                      (when (:pending (vswap! sampler sampling/request now (brightness frame))) (send! frame))))
                  (when film ((:tick! film)))
                  (when (and recorder (>= (- now @cut) segment-ms))
                    (vreset! cut now) ((:cut! recorder)))
                  (when (>= (- now @beat) heartbeat-ms)
                    (vreset! beat now)
                    (.then (control! token {:share id :event "heartbeat"}) refused!))))
        still! (ticker tick!)
        release! (fn []
                   (still!)
                   ((:end! view))
                   (when sound (doseq [track (array-seq (.getTracks sound))] (.stop track)))
                   (close!))]
    (vreset! stop!
             (fn []
               (when-not @over?
                 (vreset! over? true)
                 (patch! {:step :ending})
                 ;; The screen and microphone are given back at once. Only what was
                 ;; recorded until now is still on its way.
                 (still!)
                 (-> (js/Promise.all #js [(when recorder ((:stop! recorder))) (when film ((:end! film)))])
                     (.finally release!)
                     (.then (fn [] (js/Promise.all #js [@speech (when film ((:drain! film)))])))
                     (.then #(control! token {:share id :event "stop"}))
                     (.then (fn [_]
                              (when (current?)
                                (if (get-in @state [:share :notice])
                                  (patch! {:step :over :abandon! nil})
                                  (swap! state dissoc :share)))))))))
    (set! (.-onended (first (.getVideoTracks screen))) (fn [_] (@stop!)))
    {:stop! (fn [_] (@stop!) nil)
     :abandon! (fn []
                 (when-not @over?
                   (vreset! over? true)
                   (release!)
                   (control! token {:share id :event "stop"} true)))}))

(defn start!
  "Runs from a click, which the browser asks for before it offers screens."
  [state token {:keys [listen? film?]}]
  (let [{:keys [room step narration?]} (:share @state)
        film? (boolean (and film? @film-type))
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
      (-> (.getDisplayMedia js/navigator.mediaDevices #js {:video #js {:frameRate 10} :audio (boolean listen?)})
          (.then (fn [screen]
                   (keep! screen)
                   (-> (if listen?
                         (-> (.getUserMedia js/navigator.mediaDevices #js {:audio true})
                             (.then keep!) (.catch (fn [_] nil)))
                         (js/Promise.resolve nil))
                       (.then (fn [mic]
                                (let [heard (when listen? (filterv #(seq (.getAudioTracks %)) (remove nil? [screen mic])))
                                      written? (boolean (and narration? (seq heard)))]
                                  (-> (control! token {:event "start" :room room :sound written?})
                                      (.then (fn [{:keys [share]}]
                                               (cond
                                                 (and share (mine?))
                                                 (do (swap! state update :share
                                                            #(-> % (dissoc :waiting)
                                                                 (assoc :step :live :id share :sent 0 :listening? written? :filming? film?
                                                                        :note (cond (not listen?) nil
                                                                                      (empty? heard) "No sound is shared."
                                                                                      (nil? mic) "The microphone is off. Only the sound of the tab is used."))))
                                                     (swap! state update :share merge
                                                            (carry! state token share screen {:sound (when (seq heard) (mixed context heard))
                                                                                              :written? written? :film? film? :close! close!})))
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
  (when-let [{:keys [step room id title narration? listening? filming? gap? sent note problem notice stop!]} share]
    (el/section {:class (str "share-bar" (when (= :asking step) " asking")) :aria-label "Screen sharing"}
      (case step
        (:asking :starting)
        (el/div {:key "ask"}
          (el/strong {} (str "Share your screen with " title "?"))
          (el/p {} "Assistants of this room can look at what you show. Other people see that you are sharing, not your screen. You can look through it and delete it.")
          (when @film-type
            (el/element :label {}
              (el/input {:type "checkbox" :name "film" :checked true :disabled (= :starting step)})
              " Keep a video, so that every step can be followed. Everything on the shared screen is in it, also messages that pop up. It is deleted after 30 days, unless you keep it."))
          (el/element :label {}
            (el/input {:type "checkbox" :name "listen" :disabled (= :starting step)})
            (str " Record what is said, from your microphone and the sound of a shared tab."
                 (if narration? " It is also written down on this server and posted here when you stop."
                     " It is only heard in the video. This server has no speech recognition, so it is not written down.")))
          (el/div {:class "share-actions"}
            (el/button {:class "desk-action primary" :disabled (= :starting step)
                        :on-click #(dispatch! [:share-screen
                                               (let [bar (.closest (.-currentTarget %) ".share-bar")
                                                     on? (fn [name] (boolean (some-> (.querySelector bar (str "input[name=" name "]")) .-checked)))]
                                                 {:listen? (on? "listen") :film? (on? "film")})])}
              (if (= :starting step) "Waiting for the browser…" "Choose what to share"))
            (el/button {:class "desk-action" :on-click #(dispatch! [:unshare-screen])} "Cancel")))
        (el/div {:key "live" :class "share-actions"}
          (el/span {:role "status"}
            (el/strong {} (case step :live (str "Sharing your screen with " title)
                                :ending "Finishing" "Not sharing"))
            (when (= :live step)
              (str (when filming? " · recording the video") (when listening? " · writing down what is said")))
            (when (and (= :ending step) listening?) " · writing down the last words"))
          (when (and note (= :live step)) (el/span {} note))
          (when (and gap? (= :live step)) (el/span {} "A piece of the video is missing, because it did not reach Simmis."))
          (when-let [trouble (or notice (when (= :live step) problem))] (el/span {:role "alert"} trouble))
          (when (= :live step)
            (el/button {:class "desk-action" :title "See what was taken so far" :disabled (zero? sent)
                        :on-click #(dispatch! [:screen-pictures {:room room :share id}])}
              (str sent (if (= 1 sent) " picture" " pictures"))))
          (when (= :live step) (el/button {:class "desk-action" :on-click stop!} "Stop sharing"))
          (when (= :over step) (el/button {:class "desk-action" :on-click #(dispatch! [:unshare-screen])} "Close")))))))

;; What somebody shared earlier

(defn- minutes [ms]
  (if (< ms 60000) (str (max 1 (js/Math.round (/ ms 1000))) " s") (str (js/Math.round (/ ms 60000)) " min")))

(defn card [dispatch! room {:keys [id who start end sound? pictures video? transcript mine? cleared?]} thread!]
  (let [act (fn [label event] (el/button {:class "thread-action" :on-click #(dispatch! event)} label))
        shown {:room room :share id}]
    (el/div {:class "meeting-card"}
      (el/strong {} (if end (str who " shared their screen · " (minutes (- end start)))
                        (str who " is sharing their screen")))
      (el/span {} (cond (and (not end) sound?) " · What is said is written down"
                        cleared? (if video? " · Video and pictures deleted" " · Pictures deleted")
                        end (str (when video? " · Video") " · " pictures (if (= 1 pictures) " picture" " pictures"))
                        :else ""))
      (when transcript (el/button {:class "thread-action" :on-click thread!} "View transcript"))
      (when (and mine? video? (not cleared?))
        (el/button {:class "share-film" :aria-label "Watch the video" :on-click #(dispatch! [:screen-pictures shown true])}
          (el/img {:alt "" :hidden true
                   :ref (fn [^js img]
                          ;; It is nil when the card goes away.
                          (when img
                            (dispatch! [:screen-cover shown #(do (set! (.-src img) %) (set! (.-hidden img) false))]))
                          nil)})
          (el/span {:class "share-film-play" :aria-hidden "true"} "▶")
          (el/span {:class "share-film-length" :aria-hidden "true"} (minutes (- end start)))))
      (when (and mine? (not video?) (not cleared?))
        (el/button {:class "desk-action" :on-click #(dispatch! [:screen-pictures shown])} "See pictures"))
      (when (and mine? end (not cleared?))
        (act (if video? "Delete video and pictures" "Delete pictures") [:clear-screen shown])))))

(defn- clock [at] (.toLocaleTimeString (js/Date. at)))

(defn- covering
  "The part of the video that shows this moment."
  [videos at]
  (last (filter #(<= (:start %) at (+ 1000 (:end %))) videos)))

(defn- as-image [base64] (str "data:image/jpeg;base64," base64))

(defn- release-video! [state]
  (when-let [src (get-in @state [:pictures :video :src])] (js/URL.revokeObjectURL src)))

(defn close! [state] (release-video! state) (swap! state dissoc :pictures))

(defn- show!
  "Show what the screen looked like at `at`: the video if there is one of that
   moment, else the last picture before it."
  [state token send! {:keys [room share videos times] :as shown} at & [play?]]
  (let [current? #(= share (get-in @state [:pictures :share]))
        {:keys [start] :as part} (when at (covering videos at))
        same? (and start (= start (get-in shown [:video :start])))
        at (if part at (or (last (take-while #(<= % at) times)) (first times)))]
    (cond
      same? (swap! state assoc :pictures (assoc shown :at at :seek (random-uuid) :play? play?))
      part (do (release-video! state)
               (swap! state assoc :pictures (assoc (dissoc shown :src) :at at :play? play? :video {:start start}))
               (-> (js/fetch "/screen/watch" #js {:method "POST" :body (pr-str {:room room :share share :start start})
                                                  :headers #js {"Authorization" (str "Bearer " token) "Content-Type" "application/edn"}})
                   (.then #(if (.-ok %) (.blob %) (throw (js/Error. "missing"))))
                   (.then (fn [blob]
                            (when (and (current?) (= start (get-in @state [:pictures :video :start])))
                              (swap! state update :pictures assoc :seek (random-uuid) :video {:start start :src (js/URL.createObjectURL blob)}))))
                   (.catch (fn [_] (when (current?) (swap! state assoc-in [:pictures :video :missing?] true))))))
      :else (do (release-video! state)
                (swap! state assoc :pictures (assoc (dissoc shown :src :video) :at at :play? false))
                (when at
                  (send! {:op :screen-pictures :room room :share share :at at}
                         (fn [{:keys [base64]}]
                           (swap! state update :pictures
                                  #(cond-> % (= [share at] ((juxt :share :at) %)) (assoc :src (some-> base64 as-image)))))))))))

(defn cover!
  "Give the first picture of a share to `show!`, if there is one."
  [send! shown show!]
  (send! (assoc shown :op :screen-pictures)
         (fn [{:keys [times]}]
           (when-let [at (first times)]
             (send! (assoc shown :op :screen-pictures :at at)
                    (fn [{:keys [base64]}] (when base64 (show! (as-image base64)))))))))

(defn look! [state token send! {:keys [room share] :as shown} play?]
  (send! (assoc shown :op :screen-pictures)
         (fn [{:keys [times videos kept? said error]}]
           (if error (js/alert "This is not available.")
               (show! state token send! {:room room :share share :times times :videos videos :kept? kept? :said said}
                      ;; A process is followed from its beginning, a single picture is wanted for what is there now.
                      (or (:start (first videos)) (peek times)) play?)))))

(defn step! [state token send! at play?]
  (when-let [shown (:pictures @state)] (show! state token send! shown at play?)))

(defn speed! [state value] (swap! state update :pictures #(when % (assoc % :speed value))))

(defn keep! [state send! keep?]
  (let [{:keys [room share]} (:pictures @state)]
    (send! {:op :keep-screen :room room :share share :keep keep?}
           (fn [{:keys [error]}]
             (when (and (not error) (= share (get-in @state [:pictures :share])))
               (swap! state assoc-in [:pictures :kept?] keep?))))))

(defn clear! [state send! shown]
  (when (js/confirm "Delete the video and pictures of this share, and the recording of what was said? What was posted in the room stays.")
    (send! (assoc shown :op :clear-screen)
           (fn [{:keys [error]}]
             (if error (js/alert "This could not be deleted.") (close! state))))))

(defn- player
  "One part of the video. The slider and the clock beside it follow without a
   new view for every moment."
  [{:keys [video at seek play? videos speed]} dispatch!]
  (let [{:keys [start src]} video
        parts-after (filter #(< start (:start %)) videos)
        near #(.closest (.-currentTarget %) ".picture-viewer")
        now #(js/Math.round (+ start (* 1000 (.-currentTime (.-currentTarget %)))))]
    (el/element :video
      {:key start :src src :data-seek (str seek) :playsInline true
       :on-commit (fn [^js element]
                    ;; `seek` changes when somebody chose another moment.
                    (when (and seek (not= (.-simmisSeek element) seek))
                      (set! (.-simmisSeek element) seek)
                      (set! (.-currentTime element) (max 0 (/ (- at start) 1000)))
                      ;; The next part goes on at the speed that was chosen.
                      (set! (.-playbackRate element) (js/parseFloat (or speed "1")))
                      (when play? (.catch (.play element) (fn [_] nil))))
                    nil)
       :on-click (fn [event] (let [v (.-currentTarget event)] (if (.-paused v) (.play v) (.pause v))) nil)
       :on-timeupdate (fn [event]
                        (when-not (.-paused (.-currentTarget event))
                          (let [at (now event) box (near event)]
                            (set! (.-value (.querySelector box "input[type=range]")) at)
                            (set! (.-textContent (.querySelector box ".watch-clock")) (clock at))))
                        nil)
       :on-play (fn [event] (set! (.-textContent (.querySelector (near event) ".watch-play")) "Pause") nil)
       :on-pause (fn [event] (set! (.-textContent (.querySelector (near event) ".watch-play")) "Play") nil)
       :on-ended (fn [_] (when-let [{:keys [start]} (first parts-after)] (dispatch! [:screen-picture start true])) nil)})))

(defn viewer [{:keys [pictures]} dispatch!]
  (when-let [{:keys [times at src videos video kept? said speed]} pictures]
    (let [element #(.querySelector (.closest (.-currentTarget %) ".picture-viewer") "video")
          ;; The video has moved on since this was drawn.
          now #(if-let [v (when video (element %))] (+ (:start video) (* 1000 (.-currentTime v))) at)
          move (fn [label pick] (el/button {:class "desk-action" :disabled (and (nil? video) (nil? (pick at))) :title (str label " change on the screen")
                                            :on-click #(when-let [at (pick (now %))] (dispatch! [:screen-picture at false]) nil)} label))
          from (apply min at (concat (take 1 times) (map :start (take 1 videos))))
          until (apply max at (concat (take-last 1 times) (map :end videos)))]
      (el/section {:class "picture-viewer" :aria-label "Your shared screen"}
        (el/div {:class "share-actions"}
          (el/strong {:class "watch-clock"} (if at (clock at) "Nothing was kept"))
          (when (:src video)
            (el/button {:class "desk-action watch-play"
                        :on-click #(let [v (element %)] (if (.-paused v) (.play v) (.pause v)) nil)} "Play"))
          (when video
            (el/element :select {:aria-label "Speed"
                                 :on-commit (fn [^js e] (set! (.-value e) (or speed "1")) nil)
                                 :on-change (fn [e] (let [value (.. e -target -value)]
                                                      (when-let [v (element e)] (set! (.-playbackRate v) (js/parseFloat value)))
                                                      (dispatch! [:screen-speed value])) nil)}
              (mapv (fn [[value label]] (el/option {:key value :value value} label)) [["1" "1×"] ["1.5" "1.5×"] ["2" "2×"] ["4" "4×"]])))
          (move "Previous" (fn [at] (last (take-while #(< % (- at 200)) times))))
          (move "Next" (fn [at] (first (drop-while #(<= % (+ at 200)) times))))
          (when (seq videos)
            (el/element :label {}
              (el/input {:type "checkbox" :checked (boolean kept?)
                         :on-change (fn [e] (let [on? (.. e -target -checked)] (set! (.. e -target -checked) (boolean kept?)) (dispatch! [:keep-screen on?])) nil)})
              " Keep the video longer than 30 days"))
          (el/button {:class "desk-action" :on-click #(dispatch! [:close-pictures])} "Close"))
        (when (and at (< from until))
          (el/input {:type "range" :aria-label "Moment" :min from :max until :step 100 :value at
                     :on-input (fn [e] (set! (.-textContent (.querySelector (.closest (.-currentTarget e) ".picture-viewer") ".watch-clock"))
                                             (clock (js/parseInt (.. e -target -value) 10))) nil)
                     :on-change #(do (dispatch! [:screen-picture (js/parseInt (.. % -target -value) 10) false]) nil)}))
        (cond
          (:missing? video) (el/p {:role "status"} "This part of the video is gone.")
          (:src video) (player pictures dispatch!)
          src (el/img {:src src :alt "Your screen"})
          at (el/p {:role "status"} "Loading…"))
        (when (seq said)
          (el/div {:class "watch-said" :aria-label "What was said"}
            (mapv (fn [[from text]]
                    (el/button {:key from :on-click #(dispatch! [:screen-picture (max from (or (:start (first videos)) from)) false])}
                      (el/span {} (clock from)) text))
                  said)))))))
