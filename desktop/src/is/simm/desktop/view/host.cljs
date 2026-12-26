(ns is.simm.desktop.view.host
  "Experiment. Shows a page of a Memory as part of the desktop: a `*.view.clj`, or a
   `*.scene.js` that has no page of its own. The code of a view runs apart from the page (`sandbox.cljs`) and only describes. This side draws
   that with the parts of `kit.cljs`, brings the data that the view names, and
   does what a person asked for by using it, as that person."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.scene :as scene]
            [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.view.kit :as kit]
            [is.simm.view.entered :as entered]
            [is.simm.view.page :as page]
            [is.simm.view.parts :as parts]
            [is.simm.view.records :as records]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.browser :as browser]
            [org.replikativ.spindel.dom.elements :as el]
            [org.replikativ.spindel.dom.render :as render]
            [org.replikativ.spindel.incremental.interval :as iv]))

(defn pane
  "Where a page is shown. `document` has the text, unless the file is to be read
   from the Memory. `preview?` says that the text is not saved."
  [{:keys [path text]} preview? target from dispatch!]
  (el/div {:key path :class "view-root"
           :on-commit (fn [^js node]
                        (when (not= [text preview?] (.-simmisShown node))
                          (set! (.-simmisShown node) [text preview?])
                          (dispatch! [:show-view (assoc target :path path) node from {:text text :preview? preview?}]))
                        nil)}))

(defonce ^:private interpreter (atom nil))
(defn- program! []
  (or @interpreter (reset! interpreter (-> (js/fetch "/view/sandbox.js") (.then (fn [^js r] (if (.-ok r) (.text r) (throw (js/Error. "unavailable")))))))))

(defn- today "Where the viewer is, as date fields write it." []
  (let [d (js/Date.) two #(.padStart (str %) 2 "0")] (str (.getFullYear d) "-" (two (inc (.getMonth d))) "-" (two (.getDate d)))))

(defn- draw
  "An element for what the view describes. Only known tags, and of those only
   a title: neither styles nor addresses come from a view."
  [[tag attrs children :as x] {:keys [event! scene! entries time] :as host}]
  (if (string? x) x
    (let [kids (mapv #(draw % host) children)
          entry (get entries (get-in attrs [:on-change :handler]))
          props (cond-> (update-vals attrs #(if (and (map? %) (:handler %)) (partial event! (:handler %)) %))
                  entry (assoc :value (:entered entry)))]
      (case tag
        "ui/row" (kit/row props kids) "ui/column" (kit/column props kids) "ui/card" (kit/card props kids) "ui/note" (kit/note props kids)
        "ui/figures" (kit/figures props) "ui/stepper" (kit/stepper props) "ui/slider" (kit/slider props) "ui/choice" (kit/choice props)
        "ui/field" (kit/field props) "ui/button" (kit/button props kids) "ui/chart" (kit/chart props) "ui/records" (kit/records props)
        "ui/timeline" (kit/timeline (merge props time))
        "ui/scene" (el/element :iframe {:key (:key props) :sandbox "allow-scripts" :class "scene-frame" :src "/scene.html" :title "Scene"
                                        :on-load (fn [^js e] (scene! (.-currentTarget e) (:file props)))})
        (if (contains? parts/tags (symbol tag))
          (el/element (keyword tag) {:key (:key props) :title (:title props)} kids)
          (el/p {:key (:key attrs) :class "kit-note warning"} (str "There is no part " tag)))))))

(defn- scene-page
  "What a scene without a page of its own is shown in."
  [path]
  (let [file (last (str/split path #"/"))]
    {:sources {:world (str/replace file #"\.scene\.js$" ".world.clj")}
     :tree ["ui/column" {:key "page"} [["ui/timeline" {:key "time" :numbers true} []] ["ui/scene" {:key "scene" :file file} []]]]}))

(defn- show!
  "Run the page in `node` until that leaves the document. `ask!` sends a command
   and gives its answer, `act!` one that changes something, `open!` a tab.
   `ready!` is called once, with true when there is something to see and false
   when there is only a problem."
  [^js node token {:keys [path] :as target} code me {:keys [ask! act! open! ready! preview?]}]
  (let [viewer (str (random-uuid))
        folder (str/replace path #"[^/]*$" "")
        memory (dissoc target :path)
        scene (when (= :scene (page/kind path)) (scene-page path))
        ready! (let [told (atom false)] (fn [ok?] (when-not @told (reset! told true) (ready! ok?))))
        ended (atom false) sources (atom {}) links (atom []) scenes (atom {}) last-frame (atom nil) round (atom 0)
        ;; What a person did, to tell from what the code does by itself.
        touched (atom 0) heads (atom {}) past (atom []) sent (atom 0) saves (atom 0) day (atom (today)) queue (atom #queue []) texts (atom {})
        coming (atom {}) went (atom 0) timer (atom nil) ; what a world sent and the page has not got yet
        channel (js/MessageChannel.) port (.-port1 channel)
        world (sp/world) state (atom {}) shown (sp/signal world {})
        show! (fn [k v] (when-not (or @ended (= v (get @state k))) (sp/write! shown (swap! state assoc k v))))
        fail! (fn [text] (show! :problem text) (ready! false))
        ;; The tree that the view describes and what people entered change together.
        answer! (fn [seen tree] (when-not @ended
                                  (let [{:keys [entries] :as now} (cond-> (assoc @state :seen seen) tree (assoc :tree tree))]
                                    (sp/write! shown (reset! state (assoc now :entries (entered/settle entries (:tree now) seen (js/Date.now)))))
                                    (when tree (ready! true)))))
        input! (fn [input] (.postMessage port #js {:type "show" :input (clj->js input)}))
        gesture? #(< (- (js/performance.now) @touched) 1500)
        ;; Nobody reads figures ten times a second, and to draw a page takes longer
        ;; than a scene has. At once only after somebody did something.
        soon! (fn [input]
                (swap! coming merge input)
                (let [send! (fn [] (when-let [input (and (not @ended) (not-empty @coming))]
                                     (reset! coming {}) (reset! went (js/performance.now)) (input! input)))
                      wait (- (if (gesture?) 0 250) (- (js/performance.now) @went))]
                  (cond (<= wait 0) (send!)
                        (not @timer) (reset! timer (js/setTimeout #(do (reset! timer nil) (send!)) wait)))))
        time! (fn [op & [value]] (doseq [l @links] ((:act! l) op value)))
        ;; The slider follows the pointer until the world has answered.
        look! (fn [v] (show! :time (assoc (:time @state) :looking v)) (time! "look" v))
        frame (doto (.createElement js/document "iframe") (.setAttribute "sandbox" "allow-scripts") (.setAttribute "aria-hidden" "true") (set! -tabIndex -1) (set! -className "view-code") (set! -src "/view.html"))
        read! (fn [path done!] (ask! (assoc memory :op :files :download true :path path)
                                     (fn [{:keys [document]}] (done! (some->> document (#(when (:base64 %) (.decode (js/TextDecoder.) (transfer/buffer %))))) (:revision document)))))
        records! (fn records! [k dir]
                   (ask! (cond-> (assoc memory :op :files :folder dir) (get @heads k) (assoc :if-head (get @heads k)))
                         (fn [{:keys [files head unchanged? error]}]
                           (cond
                             (= error :missing) (input! {k []}) ; a folder comes to be with its first note
                             error (show! :problem (str "Cannot read " dir "."))
                             unchanged? nil
                             :else
                             (let [paths (vec (take 100 (keep #(when (and (not (:folder? %)) (str/ends-with? (:path %) ".md")) (:path %)) files)))
                                   found (atom {}) finish! (fn [] (swap! heads assoc k head) (input! {k (mapv @found paths)}))]
                               (if (empty? paths) (finish!)
                                 (doseq [p paths]
                                   (read! p (fn [text _] (swap! texts assoc p text) (swap! found assoc p (records/parse p text)) (when (= (count @found) (count paths)) (finish!)))))))))))
        receive! (fn [k ^js f]
                   (when (.-tick f) (show! :problem (when (.-failure f) (str "The rules stopped: " (.-failure f)))))
                   (when (.-state f)
                     (reset! last-frame f)
                     (doseq [s (vals @scenes)] ((:frame! s) f))
                     (let [{:keys [tick live running looking]} (:time @state)]
                       (when (or (not= [live running] [(.-live f) (.-running f)]) (not= (quot (or tick -9) 5) (quot (.-tick f) 5)) (= looking (.-tick f)))
                         (show! :time {:tick (.-tick f) :first (.-first f) :last (.-last f) :hz (.-hz f) :live (.-live f) :running (.-running f)
                                       :looking (when-not (= looking (.-tick f)) looking)
                                       :people (mapv #(.-name %) (.-viewers f)) :metrics (js->clj (.. f -state -metrics))
                                       :on-run (partial time! "run") :on-look look!})))
                     (let [second (quot (.-tick f) (.-hz f))]
                       (when (not= second (:second (peek @past)))
                         (swap! past #(vec (take-last 300 (conj (if (> (or (:second (peek %)) 0) second) [] %) {:second second :metrics (js->clj (.. f -state -metrics))}))))))
                     (soon! {k (.-state f) :past @past})))
        start! (fn [found]
                 (reset! sources found)
                 (doseq [[k v] found]
                   (if (str/ends-with? v ".world.clj")
                     (swap! links conj (scene/link! token (assoc memory :path (str folder v)) viewer {:receive! (partial receive! k) :problem! #(show! :problem %)}))
                     (records! k (str folder v))))
                 (input! {:today (today)}))
        event! (fn [handler & [value entered]]
                 (swap! sent inc) (reset! saves 0)
                 (when (some? entered)
                   (show! :entries (assoc (:entries @state) handler {:entered entered :value value :n @sent :at (js/Date.now)}))
                   (js/setTimeout #(answer! (:seen @state 0) nil) (+ 20 entered/patience)))
                 (.postMessage port #js {:type "event" :round @round :handler handler :value (clj->js value) :n @sent}))
        ;; One after another. A note that somebody else has changed since it was
        ;; read here is left alone. Other changes in the Memory do not matter:
        ;; the server takes a save only on the newest revision, so look first.
        write-next! (fn write-next! [tries]
                      (when-let [{:keys [k dir path new? text]} (peek @queue)]
                        (let [finish! (fn [problem]
                                        (swap! queue pop)
                                        (if problem (show! :problem problem) (do (swap! texts assoc path text)
                                              ;; That some were not saved stays until the next thing somebody does.
                                              (when (<= @saves 20) (show! :problem nil))
                                              (show! :said (str "Saved " path))))
                                        (if (seq @queue) (write-next! 0) (records! k dir)))
                              save! (fn [head]
                                      (act! (assoc memory :op :save-file :path path :text text :basis head)
                                            (fn [{:keys [error]}]
                                              (cond (nil? error) (finish! nil)
                                                    (and (#{:busy :stale} error) (< tries 20) (not @ended)) (js/setTimeout #(write-next! (inc tries)) (if (= error :stale) (rand-int 200) 250))
                                                    :else (finish! (str "Not saved: " (name error)))))))]
                          (if new? ; a search that finds nothing is the shortest answer with the revision
                            (ask! (assoc memory :op :files :search (str (random-uuid))) (fn [{:keys [head]}] (save! head)))
                            (read! path (fn [now head]
                                          (if (= now (get @texts path)) (save! head)
                                            (finish! "Not saved, because somebody else has changed this meanwhile. Here is the newest state."))))))))
        save! (fn [k {:keys [file] :as record}]
                (let [dir (some-> (get @sources (keyword k)) (#(str folder %))) path (or file (str dir "/" (records/file-name record)))]
                  (cond
                    preview? (show! :said "This is a preview of unsaved text, so nothing was saved.")
                    (not (gesture?)) (show! :problem "The view tried to save without being asked. Nothing was saved.")
                    (> (swap! saves inc) 20) (show! :problem "The view may save 20 notes at a time. The rest was not saved.")
                    (or (nil? dir) (not (str/starts-with? path (str dir "/"))) (str/includes? path "..")) (show! :problem (str "The view may only save in the folders it names in sources."))
                    :else (do (swap! queue conj {:k (keyword k) :dir dir :path path :new? (nil? file) :text (records/write record)})
                              (when (= 1 (count @queue)) (write-next! 0))))))
        scene! (fn [^js frame file]
                 (when-not (.hasAttribute frame "data-requested")
                   (.setAttribute frame "data-requested" "true")
                   ((if (and scene (= path (str folder file))) (fn [_ done!] (done! code)) read!) (str folder file)
                          (fn [code]
                            (if-not code (show! :problem (str "There is no scene " file))
                              (let [s (scene/play! frame code {:id viewer :name me}
                                                   {:input! (fn [v n] (doseq [l @links] ((:act! l) "input" v n))) :presence! (fn [v] (doseq [l @links] ((:act! l) "presence" v)))
                                                    :fault! #(show! :problem %)})]
                                (swap! scenes assoc file s)
                                (when-let [f @last-frame] ((:frame! s) f))))))))
        root (sp/with-world world
               (sp/spin
                 (let [{:keys [tree problem said entries time]} (iv/get-new (sp/track shown))]
                   (el/div {:class "view-shown"}
                     (when problem (el/p {:key "problem" :role "alert" :class "scene-issue"} problem))
                     (if tree (draw tree {:event! event! :scene! scene! :entries entries :time time}) (when-not problem (el/p {:key "wait" :class "kit-note"} "Starting…")))
                     (when said (el/p {:key "said" :role "status" :class "kit-note"} said))))))
        mount (render/render! node root (browser/make-dom-discharge js/document) {:world world})
        clock (js/setInterval #(do (when (not= @day (today)) (input! {:today (reset! day (today))}))
                                    (doseq [[k v] @sources :when (not (str/ends-with? v ".world.clj"))] (records! k (str folder v)))) 10000)]
    (doseq [kind ["pointerdown" "keydown" "input" "change"]]
      (.addEventListener node kind (fn [^js e] (when (.-isTrusted e) (reset! touched (js/performance.now)))) true))
    (set! (.-onmessage port)
          (fn [e]
            (let [^js m (.-data e)]
              (case (.-type m)
                "view" (if (> (count (.-tree m)) 2000000) (show! :problem "The view shows too much at once.")
                         (do (reset! round (.-round m))
                           (answer! (.-seen m) (js->clj (js/JSON.parse (.-tree m)) :keywordize-keys true))))
                "seen" (answer! (.-seen m) nil)
                "loaded" (start! (js->clj (.-sources m) :keywordize-keys true))
                "failed" (fail! (.-message m))
                "ask" (case (.-op m)
                        "send!" (doseq [l @links] ((:act! l) "input" (.-value m) (js/Date.now)))
                        "save!" (save! (.-source m) (js->clj (.-record m) :keywordize-keys true))
                        "open!" (when (gesture?) (open! (.-path m))))
                nil))))
    (if scene
      (do (start! (:sources scene)) (answer! 0 (:tree scene)))
      (.appendChild (.-parentElement node) frame))
    (set! (.-onload frame)
          (fn [_] (-> (program!)
                      (.then (fn [text] (.postMessage (.-contentWindow frame) #js {:type "simmis:view" :program text :code code :me me} "*" #js [(.-port2 channel)])))
                      (.catch (fn [_] (reset! interpreter nil) (fail! "The interpreter could not be loaded."))))))
    (scene/while-shown! node
      (fn []
        (reset! ended true) (js/clearInterval clock) (.close port) (.remove frame)
        (doseq [l @links] ((:close! l))) (doseq [s (vals @scenes)] ((:close! s)))
        (render/unmount! mount) (sp/release-world! world)))))

(defn present!
  "Show a page in `node`, again whenever its text changes. While somebody types,
   the last version that ran stays until the next one has something to show, with
   what is wrong with the text above it."
  [^js node token {:keys [path] :as target} {:keys [text preview?]} me {:keys [ask!] :as host}]
  (let [again? (some? (.-firstChild node)) wanted (.-simmisShown node)
        run! (fn [text]
               (when (and (.-isConnected node) (= wanted (.-simmisShown node)))
                 (let [old (array-seq (js/Array.from (.-children node)))
                       box (doto (.createElement js/document "div") (set! -className "view-run"))]
                   (set! (.-hidden box) (some? (seq old)))
                   (.prepend node box)
                   (show! box token target text me
                          (assoc host :preview? preview?
                                 :ready! (fn [ok?]
                                           (set! (.-hidden box) false)
                                           (.toggleAttribute box "data-failed" (not ok?))
                                           (doseq [^js o old :when (or ok? (.hasAttribute o "data-failed"))] (.remove o))))))))]
    (js/clearTimeout (.-simmisTimer node))
    (if (nil? text)
      (ask! (assoc target :op :files :download true)
            (fn [{:keys [document]}] (when (:base64 document) (run! (.decode (js/TextDecoder.) (transfer/buffer document))))))
      (set! (.-simmisTimer node) (js/setTimeout #(run! text) (if again? 700 0))))))
