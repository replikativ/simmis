(ns is.simm.desktop.memory.scene
  "Experiment. A `*.scene.js` file runs beside its `*.world.clj` in a frame
   without an origin. This side owns the connection, so the scene never sees a
   token, and speaks for the person who is signed in. The bar changes with
   every tick and belongs to one frame, so it lives outside the page's state."
  (:require [cljs.reader :as edn]
            [clojure.core.async :refer [<! go]]
            [clojure.string :as str]
            [kabel.middleware.cbor :refer [cbor]]
            [kabel.peer :as peer]
            [kabel.pubsub :as pubsub]
            [kabel.pubsub.protocol :as proto]
            [org.replikativ.spindel.dom.elements :as el]
            [superv.async :refer [S]]))

(defn scene? [path] (boolean (some-> path (str/ends-with? ".scene.js"))))
(defn- rules-of [path] (str/replace path #"\.scene\.js$" ".world.clj"))

(defn view [{:keys [path revision text]} target dispatch! source!]
  (el/div {:class "scene-view"}
    (el/div {:class "scene-bar"})
    (el/element :iframe
      {:key (str path (hash text)) :sandbox "allow-scripts" :class "scene-frame" :src "/scene.html"
       :title (str "Scene · " (last (str/split path #"/")))
       :on-load (fn [event]
                  (let [frame (.-currentTarget event)]
                    (when-not (.hasAttribute frame "data-requested")
                      (.setAttribute frame "data-requested" "true")
                      (dispatch! [:show-scene (assoc target :path path :revision revision) frame source!]))))})))

(defn- tag [name text & [class]]
  (let [e (.createElement js/document name)]
    (when text (set! (.-textContent e) text))
    (when class (set! (.-className e) class))
    e))

(defn- connect!
  "Follow a world over one ordered topic. `receive!` gets the text of each
   frame, `closed!` is called once when the connection ends. Gives `:send!`
   and `:close!`."
  [address ticket receive! ready! closed!]
  (let [url (if (string? address) address
                (str (if (= "https:" (.-protocol js/location)) "wss://" "ws://") (.-hostname js/location) ":" address "/"))
        client (peer/client-peer S (random-uuid) (pubsub/make-pubsub-peer-middleware {}) cbor)
        error? #(instance? js/Error %)]
    (go (let [connection (<! (peer/connect S client url))]
          (when-not (error? connection)
            (<! (pubsub/subscribe! client #{ticket}
                                   {:strategies {ticket (proto/pub-sub-only-strategy receive!)}
                                    :on-handshake-complete (fn [_] (ready!))}))
            (<! connection))
          (peer/unregister-peer! (:id @client))
          (closed!)))
    {:send! #(pubsub/publish! client ticket %)
     :close! #(peer/disconnect! client)}))

(defn link!
  "Join the world whose rules are `file` and stay joined until `:close!`.
   `receive!` gets each frame, `problem!` a sentence, or nil when it is over.
   Gives `:act!`, which does nothing while there is no connection."
  [token file viewer {:keys [receive! problem!]}]
  (let [link (atom nil) ended (atom false) branch (atom nil)
        ;; Each try to connect has a number, so that nothing late from an earlier one counts.
        tries (atom 0) heard (atom 0)
        act! (fn [op & [value n]]
               (let [text (js/JSON.stringify #js {:op op :value value :n n})]
                 (if (> (count text) 4000)
                   (problem! "More than 4000 characters were sent at once.")
                   (when-let [{:keys [send!]} @link] (send! text)))))]
    (letfn
      [(again! []
         (when-not @ended
           (swap! tries inc)
           (problem! "Disconnected. Trying again …")
           (js/setTimeout open! 2000)))
       (open! []
         (when-not @ended
           (let [this (swap! tries inc) current? #(and (not @ended) (= this @tries))]
             (js/setTimeout #(when (and (current?) (not= this @heard))
                               (problem! "The world does not answer. Trying again …")
                               (when-let [{:keys [close!]} @link] (reset! link nil) (close!))
                               (open!))
                            15000)
             (-> (js/fetch "/world" #js {:method "POST" :body (pr-str {:file file :viewer viewer})
                                         :headers #js {"Content-Type" "application/edn" "Authorization" (str "Bearer " token)}})
                 (.then (fn [^js r]
                          (if (.-ok r)
                            (.then (.text r)
                                   (fn [text]
                                     (let [{:keys [ticket address]} (edn/read-string text) before @branch]
                                       (when (current?)
                                         (reset! link (connect! address ticket
                                                                (fn [text]
                                                                  (when (current?)
                                                                    (reset! heard this)
                                                                    (let [^js f (js/JSON.parse text)]
                                                                      (when (.-tick f) (reset! branch (.-branch f)))
                                                                      (receive! f))))
                                                                #(when (current?)
                                                                   (problem! nil)
                                                                   (when before (act! "show" before)))
                                                                #(when (current?) (reset! link nil) (again!))))))))
                            (when (current?)
                              (reset! heard this)
                              (problem! (if (= 404 (.-status r))
                                          (str "No rules at " (:path file) ". The scene runs without a world.")
                                          "This world is unavailable."))))))
                 (.catch (fn [_] (when (current?) (again!))))))))]
      (open!)
      {:act! act!
       :close! (fn []
                 (reset! ended true)
                 (when-let [{:keys [close!]} @link] (close!)))})))

(defn while-shown! "Calls `gone!` once `node` has left the page." [^js node gone!]
  (let [watch (atom nil)]
    (reset! watch (js/setInterval #(when-not (.-isConnected node) (js/clearInterval @watch) (gone!)) 1000))))

(defn play!
  "Start scene `code` in a loaded frame. Gives `:frame!` to show the scene a
   frame of its world, and `:close!`. `fault!` gets what is wrong with the
   scene, or nil when it answers again."
  [^js frame code me {:keys [input! presence! fault!]}]
  (let [channel (js/MessageChannel.) port (.-port1 channel)
        answered (atom (js/performance.now)) silent? (atom false)
        beat (js/setInterval
              #(if (> (- (js/performance.now) @answered) 6000)
                 (do (reset! silent? true) (fault! "The scene does not respond."))
                 (.postMessage port #js {:type "ping"}))
              2000)]
    (set! (.-onmessage port)
          (fn [e]
            (let [^js m (.-data e)]
              (case (.-type m)
                "pong" (do (reset! answered (js/performance.now))
                           (when @silent? (reset! silent? false) (fault! nil)))
                "input" (input! (.-value m) (.-n m))
                "presence" (presence! (.-value m))
                "failed" (fault! (str "The scene failed: " (.-message m)))
                nil))))
    ;; The frame announced itself before its load event, so start at once.
    (.postMessage (.-contentWindow frame) #js {:type "simmis:scene" :code code :me (clj->js me)} "*" #js [(.-port2 channel)])
    {:frame! (fn [f] (.postMessage port #js {:type "frame" :frame f}))
     :close! (fn [] (js/clearInterval beat) (.close port))}))

(defn show!
  "Start the scene and keep it connected to its world until the frame goes."
  [^js frame token {:keys [path] :as target} code me source!]
  (let [viewer (str (random-uuid))
        file (assoc (dissoc target :revision) :path (rules-of path))
        bar (.querySelector (.-parentElement frame) ".scene-bar")
        now (atom nil) link (atom nil)
        ;; The slider follows the pointer, not the answers to it.
        looking (atom nil)
        title (tag "strong" nil) people (tag "span" nil "scene-people")
        run (tag "button" "Pause") fork (tag "button" "Branch here") slider (tag "input" nil)
        time (tag "span" nil "scene-time") live (tag "button" "Live")
        branches (tag "div" nil "scene-branches") issue (tag "p" nil "scene-issue") source (tag "button" "Source")
        ;; What is wrong with the scene stays until it is replaced. The rules report with every tick.
        fault (atom nil)
        problem! (fn [text] (let [text (or text @fault)] (set! (.-textContent issue) (or text "")) (set! (.-hidden issue) (not text))))
        act! (fn [& args] (when-let [{:keys [act!]} @link] (apply act! args)))
        clock #(let [s (quot % 10)] (str (quot s 60) ":" (.padStart (str (mod s 60)) 2 "0")))
        scene (play! frame code {:id viewer :name me}
                     {:input! #(act! "input" %1 %2) :presence! #(act! "presence" %)
                      :fault! #(do (reset! fault %) (problem! nil))})]
    (letfn
      [(draw! [^js f]
         (problem! (when-not @fault (when (.-failure f) (str "The rules stopped: " (.-failure f)))))
         (set! (.-textContent people)
               (let [names (distinct (map #(.-name %) (.-viewers f)))]
                 (str (count (.-viewers f)) " here · " (str/join ", " (take 4 names)))))
         (set! (.-textContent run) (if (.-running f) "Pause" "Run"))
         (set! (.-min slider) (.-first f))
         (set! (.-max slider) (.-last f))
         (when-not @looking (set! (.-value slider) (.-tick f)))
         (set! (.-textContent time) (clock (js/parseInt (.-value slider))))
         (set! (.-hidden live) (.-live f))
         (set! (.-disabled fork) (.-full f))
         (set! (.-title fork) (if (.-full f) "No more branches here." ""))
         (set! (.-textContent fork) (if (.-live f) "Branch here" (str "Branch from " (clock (.-tick f)))))
         (let [rows (array-seq (.-branches f))]
           (when (not= (.-length (.-children branches)) (count rows))
             (.replaceChildren branches)
             (doseq [^js b rows]
               (let [button (tag "button" nil) numbers (tag "span" nil)]
                 (.append button (tag "strong" (.-name b)) numbers)
                 (set! (.-onclick button) #(do (reset! looking nil) (act! "show" (.-id b))))
                 (.append branches button))))
           (doseq [[i ^js b] (map-indexed vector rows)
                   :let [button (aget (.-children branches) i)]]
             (.setAttribute button "aria-pressed" (= (.-branch f) (.-id b)))
             (set! (.-textContent (.-lastChild button))
                   (str/join " · " (for [k (when (.-metrics b) (js-keys (.-metrics b)))] (str k " " (aget (.-metrics b) k))))))))
       (receive! [^js f]
         (cond
           (nil? (.-tick f)) (problem! (.-failure f))
           (nil? (.-state f)) (draw! f)
           :else (do (reset! now f)
                     (draw! f)
                     ((:frame! scene) f))))]
      (set! (.-textContent title) (str/replace (last (str/split path #"/")) ".scene.js" ""))
      (set! (.-type slider) "range")
      (.setAttribute slider "aria-label" "Look back")
      (set! (.-hidden issue) true)
      (set! (.-onclick source) source!)
      (set! (.-onclick run) #(act! "run" (not (some-> @now .-running))))
      (set! (.-oninput slider) #(do (reset! looking true) (act! "look" (js/parseInt (.-value slider)))))
      (set! (.-onchange slider) #(reset! looking nil))
      (set! (.-onclick live) #(do (reset! looking nil) (act! "look" nil)))
      (set! (.-onclick fork) #(do (reset! looking nil) (act! "fork")))
      (.replaceChildren bar title people run slider time live fork source branches issue)
      (reset! link (link! token file viewer {:receive! receive! :problem! problem!}))
      (while-shown! frame #(do ((:close! @link)) ((:close! scene)))))))
