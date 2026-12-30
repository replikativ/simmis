(ns is.simm.desktop.memory.scene
  "Experiment. A `*.scene.js` file runs beside its `*.model.clj` in a frame
   without an origin. This side owns the connection, so the scene never sees a
   token, and speaks for the person who is signed in. The bar changes with
   every tick and belongs to one frame, so it lives outside the page's state."
  (:require [cljs.reader :as edn]
            [clojure.core.async :refer [<! go]]
            [clojure.string :as str]
            [is.simm.desktop.memory.inputs :as inputs]
            [is.simm.desktop.memory.results :as results]
            [kabel.middleware.cbor :refer [cbor]]
            [kabel.peer :as peer]
            [kabel.pubsub :as pubsub]
            [kabel.pubsub.protocol :as proto]
            [org.replikativ.spindel.dom.elements :as el]
            [superv.async :refer [S]]))

(defn scene? [path] (boolean (some-> path (str/ends-with? ".scene.js"))))
(defn part? "A file of a world. Only the world runs it." [path] (or (scene? path) (boolean (some-> path (str/ends-with? ".model.clj")))))
(defn- rules-of [path] (str/replace path #"\.scene\.js$" ".model.clj"))

(defn copy-of "The copy of the simulation that the fragment of a link names." [fragment] (some->> fragment (re-matches #"copy-(\d{1,4})") second parse-long))

(defn view
  "The scene that `text` describes, saved or not. `target` can name the `:copy` to begin with."
  [{:keys [path text revision]} {:keys [copy] :as target} dispatch!]
  (el/div {:class "scene-view"}
    (el/div {:class "scene-bar"})
    (el/element :iframe
      {:key (str path (hash text) copy (when (and text (str/includes? text "// @asset")) revision)
                 (select-keys target [:room :memory :generation :playtest])) :sandbox "allow-scripts" :class "scene-frame" :src "/scene.html"
       :title (str "Scene · " (last (str/split path #"/")))
       :on-load (fn [event]
                  (let [frame (.-currentTarget event)]
                    (when-not (.hasAttribute frame "data-requested")
                      (.setAttribute frame "data-requested" "true")
                      (dispatch! [:show-scene (assoc target :path path :revision revision) frame text]))))})))

(defn- tag [name text & [class]]
  (let [e (.createElement js/document name)]
    (when text (set! (.-textContent e) text))
    (when class (set! (.-className e) class))
    e))

(defn- screen-controls
  "Change only the viewer's layout. Keep the same sandbox, port and copy."
  [^js frame ^js bar]
  (let [view (.-parentElement frame)
        buttons (tag "span" nil "scene-screen")
        screen (tag "button" "Full screen")
        controls (tag "button" "Controls")
        full? #(= view (.-fullscreenElement js/document))
        expand! (fn [open?]
                  (.toggle (.-classList bar) "expanded" open?)
                  (.setAttribute controls "aria-expanded" (str open?))
                  (set! (.-textContent controls) (if open? "Hide controls" "Controls")))
        refresh! (fn []
                   (expand! false)
                   (set! (.-textContent screen) (if (full?) "Exit full screen" "Full screen")))]
    (set! (.-hidden buttons) (not (.-fullscreenEnabled js/document)))
    (set! (.-type controls) "button")
    (set! (.-type screen) "button")
    (set! (.-onclick controls) #(expand! (not (.contains (.-classList bar) "expanded"))))
    (set! (.-onfullscreenchange view)
          (fn []
            (refresh!)
            (when (full?) (.focus frame))))
    (set! (.-onclick screen)
          #(-> (if (full?) (.exitFullscreen js/document) (.requestFullscreen view))
               (.catch (fn [_]
                         (set! (.-textContent screen) "Full screen unavailable")
                         (js/setTimeout refresh! 2500)))))
    (refresh!)
    (.append buttons controls screen)
    buttons))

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

(defn show!
  "Start the scene and keep it connected to its world until the frame goes."
  [^js frame token {:keys [path copy] :as target} code me]
  (let [channel (js/MessageChannel.)
        port (.-port1 channel)
        viewer (str (random-uuid))
        file (-> target (dissoc :copy :revision) (assoc :path (rules-of path)))
        declarations (when code (filter #(str/starts-with? (str/trim %) "// @asset") (str/split-lines code)))
        preview (when (and (not (:playtest file)) (seq declarations))
                  {:revision (:revision target) :declarations (str/join "\n" declarations)})
        bar (.querySelector (.-parentElement frame) ".scene-bar")
        link (atom nil) ended (atom false)
        answered (atom (js/performance.now))
        started (atom false)
        start! (fn [source assets]
                 (when (and source (compare-and-set! started false true))
                   (reset! answered (js/performance.now))
                   (.postMessage (.-contentWindow frame) #js {:type "simmis:scene" :code source :assets (clj->js assets)
                                                              :me #js {:id viewer :name me}} "*" #js [(.-port2 channel)])))
        ;; Each try to connect has a number, so that nothing late from an earlier one counts.
        tries (atom 0) heard (atom 0) now (atom nil) beat (atom nil)
        ;; The slider follows the pointer, not the answers to it.
        looking (atom nil)
        ;; A slow viewer may miss the frame in which an input was discarded.
        ignored (atom 0) warn-until (atom 0)
        people (tag "span" nil "scene-people")
        ;; The simulation and the copies in which somebody tried something.
        which (tag "select" nil) shown (atom nil)
        ;; What one can do with the copy one looks at.
        own (tag "span" nil "scene-copy") title (tag "input" nil) keep (tag "input" nil) fate (tag "span" nil "scene-fate") delete (tag "button" "Delete")
        ;; The branch that was meant, until a frame shows it.
        meant (atom (or copy 0))
        run (tag "button" "Pause") slider (tag "input" nil) fork (tag "button" "Try something from here")
        time (tag "span" nil "scene-time") live (tag "button" "Live")
        history (tag "span" nil "scene-history")
        diagnostics (tag "details" nil "scene-diagnostics")
        status (tag "p" nil) logs (tag "pre" nil)
        received (atom nil) sent (atom nil)
        controls (tag "details" nil "scene-inputs")
        fields (tag "div" nil)
        pending (atom nil) applied (atom nil)
        numbers (tag "div" nil "scene-results") show-results! (results/mount! numbers)
        issue (tag "p" nil "scene-issue")
        ;; What is wrong with the scene stays until it is replaced. The rules report with every tick.
        fault (atom nil)
        problem! (fn [text] (set! (.-textContent issue) (or text "")) (set! (.-hidden issue) (not text)))
        act! (fn [op & [value n target]]
               (let [text (js/JSON.stringify #js {:op op :value value :n n :target (clj->js target)})]
                 (if (> (count text) 4000)
                   (problem! (reset! fault "The scene sent more than 4000 characters at once."))
                   (when-let [{:keys [send!]} @link] (send! text)))))
        panel (inputs/mount! fields
                (fn [target value]
                  (when (and @link (not @looking) (not @pending))
                    (let [id (str (random-uuid))]
                      (reset! pending {:id id :target target :value value :connection @tries
                                       :until (+ (js/performance.now) 2000)})
                      (.postMessage port #js {:type "number" :request id})))))
        clock #(let [s (quot % 10)] (str (quot s 60) ":" (.padStart (str (mod s 60)) 2 "0")))]
    (letfn
      [(show-inputs! [^js f]
         (let [{:keys [target n message]} @applied
               here? (and f (.-live f) (= target [(.-branch f) (.-modelId f)]))
               ;; The frame has only the most recent number for each outcome.
               ;; Keep an observed receipt, never infer one across a gap.
               receipt (when (and here? n (not message))
                         (cond
                           (= n (some-> f .-ignored (aget viewer))) (str "Input " n " skipped")
                           (= n (some-> f .-seen (aget viewer))) (str "Input " n " recorded")))]
           (when receipt (swap! applied assoc :message receipt))
           ((:show! panel) f (some? @pending)
            (cond
              @pending "Preparing input…"
              here? (or message receipt (str "Input " n " unconfirmed · check the current value"))))))
       (number! [^js m]
         ;; The scene frame owns the viewer sequence. A reply is useful only
         ;; for this one local edit, while still viewing the same live copy.
         (let [{:keys [id value target connection until]} @pending
               ^js f @now n (.-n m)]
           (when (and id (= id (.-request m)))
             (reset! pending nil)
             (if (and f (.-live f) (= target [(.-branch f) (.-modelId f)])
                      @link (= connection @tries) (not @looking) (int? n)
                      (< (js/performance.now) until))
               (do (act! "input" (clj->js value) n target)
                   (reset! sent [(.-branch f) n])
                   (reset! applied {:target target :n n})
                   ((:submitted! panel) target (:type value)))
               (reset! applied {:target target :message "Input not sent. Check the selected copy and connection."}))
             (show-inputs! f))))
       (inspect! []
         (when (.-open diagnostics)
           (let [^js f @now
                 age (when @received (js/Math.round (- (js/performance.now) @received)))]
             (set! (.-textContent status)
                   (if-not f "No frame received"
                     (str "Copy " (.-branch f) " · "
                          (if (.-live f) "Live" "History") " · tick " (.-tick f) " of " (.-last f)
                          " · " (if (.-running f) "running" "paused")
                          " · last frame " age " ms ago"
                          (when-let [[branch n] @sent]
                            (when (and (.-live f) (= branch (.-branch f)))
                              (str " · input " n
                                   (cond (>= (or (some-> (.-ignored f) (aget viewer)) 0) n) " skipped"
                                         (>= (or (some-> (.-seen f) (aget viewer)) 0) n) " recorded"
                                         :else " unconfirmed"))))))))))
       (draw! [^js f]
         (let [skipped (or (some-> (.-ignored f) (aget viewer)) 0)
               exists? (or (pos? (.-branch f)) (some #(= @meant (.-id %)) (.-branches f)))]
           (when exists? (reset! meant (.-branch f)))
           (when (> skipped @ignored)
             (reset! ignored skipped)
             (reset! warn-until (+ (js/performance.now) 6000)))
           (problem! (or @fault (.-failure f)
                         (when-not exists? "This copy was deleted. You see the original.")
                         (when (< (js/performance.now) @warn-until)
                           "Some of your actions were skipped. Check the scene before trying again."))))
         (set! (.-textContent people)
               (let [names (distinct (map #(.-name %) (.-viewers f)))]
                 (str (count (.-viewers f)) " here · " (str/join ", " (take 4 names)))))
         ;; An open menu would close if its entries were replaced with every tick.
         (let [entries (mapv (fn [^js b] [(str (.-id b)) (if-let [^js from (.-from b)]
                                                           (str (.-name b) (when (.-by b) (str " by " (.-by b))) ", from " (clock (.-tick from)) (when (.-kept b) ", kept"))
                                                           (.-name b))])
                             (.-branches f))]
           (when (not= entries @shown)
             (reset! shown entries)
             (apply js-invoke which "replaceChildren"
                    (for [[id text] entries] (let [o (tag "option" text)] (set! (.-value o) id) o))))
           (set! (.-hidden which) (< (count entries) 2))
           (when-not (= which (.-activeElement js/document)) (set! (.-value which) (str (.-branch f)))))
         (let [^js b (some #(when (= (.-branch f) (.-id %)) %) (.-branches f))]
           (set! (.-hidden own) (not (.-from b)))
           (when (.-from b)
             (when-not (= title (.-activeElement js/document)) (set! (.-value title) (.-name b)))
             (set! (.-checked keep) (.-kept b))
             (set! (.-textContent fate) (if (.-kept b) "Stays until somebody deletes it." "Goes after 30 days without a visit."))))
         (set! (.-disabled fork) (.-full f))
         (set! (.-title fork) (if (.-full f) "There are 50 copies. Delete one to make another." "Go on in a copy. The others stay where they are."))
         (set! (.-textContent run) (if (.-running f) "Pause" "Continue"))
         (set! (.-min slider) (.-first f))
         (set! (.-max slider) (.-last f))
         (when-not @looking (set! (.-value slider) (.-tick f)))
         (set! (.-textContent time) (clock (js/parseInt (.-value slider))))
         (set! (.-hidden history) (.-live f))
         (set! (.-disabled run) (not (.-live f)))
         (inspect!)
         (show-inputs! f)
         (show-results! f))
       (receive! [text]
         (reset! heard @tries)
         (let [^js f (js/JSON.parse text)]
           (cond
             (nil? (.-tick f)) (do (reset! now nil) (show-inputs! nil) (problem! (.-failure f)))
             (nil? (.-state f)) (do (reset! now nil) (draw! f))
             :else (do (reset! now f)
                       (reset! received (js/performance.now))
                       (draw! f)
                       (.postMessage port #js {:type "frame" :frame f})))))
       (again! []
         (when-not @ended
           (show-inputs! nil)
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
             (-> (js/fetch "/world" #js {:method "POST" :body (pr-str {:file file :viewer viewer :preview preview})
                                         :headers #js {"Content-Type" "application/edn" "Authorization" (str "Bearer " token)}})
                 (.then (fn [^js r]
                          (if (.-ok r)
                            (.then (.text r)
                                   (fn [text]
                                     (let [{:keys [ticket address assets problem] source :code} (edn/read-string text) ^js before @now]
                                       (when (current?)
                                         (when-not problem (start! (or source code) assets))
                                         (if-not ticket
                                           (do (reset! heard this)
                                               (problem! (or problem "The scene runs without a world.")))
                                           (reset! link (connect! address ticket #(when (current?) (receive! %))
                                                                #(when (current?)
                                                                   (problem! @fault)
                                                                   (when-let [branch (if before (.-branch before) copy)] (act! "show" branch)))
                                                                #(when (current?) (reset! link nil) (again!)))))))))
                            (when (current?)
                              (reset! heard this)
                              (problem! (if (= 404 (.-status r))
                                          (if (:playtest file)
                                            "Playtest unavailable. Check access, the proposal version and both files."
                                            (str "No rules at " (:path file) ". The scene runs without a world."))
                                          "This world is unavailable."))))))
                 (.catch (fn [_] (when (current?) (again!))))))))
       (dispose! []
         (reset! ended true)
         ((:stop! panel))
         (js/clearInterval @beat)
         (when-let [{:keys [close!]} @link] (close!))
         (.close port))
       (pulse! []
         (cond
           (not (.-isConnected frame)) (dispose!)
           (not @started) nil
           :else (do (inspect!)
                     (when-let [{:keys [id until]} @pending]
                       (when (>= (js/performance.now) until)
                         (number! #js {:request id})))
                     (when (and (nil? @fault) (> (- (js/performance.now) @answered) 6000))
                       (problem! (reset! fault "The scene does not respond.")))
                     (.postMessage port #js {:type "ping" :diagnostics (.-open diagnostics)}))))]
      (.append history "Viewing history · read only " live)
      (.append controls (tag "summary" "Inputs") fields)
      (set! (.-hidden controls) true)
      (set! (.-hidden history) true)
      (.append diagnostics (tag "summary" "Diagnostics") status logs)
      (set! (.-ontoggle diagnostics) #(when (.-open diagnostics) (pulse!)))
      (set! (.-type slider) "range")
      (.setAttribute slider "aria-label" "Look back")
      (.setAttribute which "aria-label" "Copy")
      (set! (.-hidden which) true)
      (set! (.-hidden issue) true)
      (set! (.-onclick run) #(act! "run" (not (some-> @now .-running))))
      (set! (.-oninput slider) #(do (reset! looking true) (act! "look" (js/parseInt (.-value slider)))))
      (set! (.-onchange slider) #(reset! looking nil))
      (set! (.-onclick live) #(do (reset! looking nil) (act! "look" nil)))
      (set! (.-onclick fork) #(do (reset! looking nil) (act! "fork")))
      (set! (.-onchange which) #(do (reset! looking nil) (reset! meant 0) (act! "show" (js/parseInt (.-value which))) (.blur which)))
      (set! (.-maxLength title) 60)
      (.setAttribute title "aria-label" "Name of the copy")
      (set! (.-onkeydown title) #(when (= "Enter" (.-key %)) (.blur title)))
      (set! (.-onchange title) #(when-let [text (not-empty (str/trim (.-value title)))] (act! "rename" text)))
      (set! (.-type keep) "checkbox")
      (set! (.-onchange keep) #(act! "keep" (.-checked keep)))
      (set! (.-onclick delete)
            #(when-let [^js f @now]
               (when (js/confirm (str "Delete “" (.-value title) "” for everybody? This cannot be undone.")) (act! "delete" (.-branch f)))))
      (.replaceChildren own title (doto (tag "label" nil) (.append keep " Keep")) fate delete)
      (set! (.-hidden own) true)
      (set! (.-onmessage port)
            (fn [e]
              (let [^js m (.-data e)]
                (case (.-type m)
                  "number" (number! m)
                  "pong" (do (reset! answered (js/performance.now))
                             (when (and (.-open diagnostics) (js/Array.isArray (.-lines m)))
                               (let [text (str/join "\n" (for [s (take 16 (.-lines m)) :when (string? s)]
                                                           (subs s 0 (min 256 (count s)))))]
                                 (when-not (= text (.-textContent logs)) (set! (.-textContent logs) text))))
                             (when (= @fault "The scene does not respond.") (reset! fault nil)))
                  "input" (let [^js f @now]
                            (when (and (or (nil? f) (.-live f)) (not @looking) (int? (.-n m)))
                              (when f (reset! sent [(.-branch f) (.-n m)]))
                              (act! "input" (.-value m) (.-n m))))
                  "presence" (act! "presence" (.-value m))
                  "failed" (problem! (reset! fault (str "The scene failed: " (.-message m))))
                  nil))))
      (.replaceChildren bar people which run slider time history fork
                        (screen-controls frame bar) own controls numbers issue diagnostics)
      (reset! beat (js/setInterval pulse! 2000))
      ;; A playtest waits for the server to return the scene from its pinned version.
      (when-not (or preview (:playtest target)) (start! code nil))
      (open!))))
