(ns is.simm.desktop.view.host
  "Experiment. Shows a `*.view.clj` of a Memory as part of the desktop. The code
   runs apart from the page (`sandbox.cljs`) and only describes. This side draws
   that with the parts of `kit.cljs`, brings the data that the view names, and
   does what a person asked for by using it, as that person."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.scene :as scene]
            [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.view.entered :as entered]
            [is.simm.desktop.view.kit :as kit]
            [org.replikativ.spindel.core :as sp :include-macros true]
            [org.replikativ.spindel.dom.browser :as browser]
            [org.replikativ.spindel.dom.elements :as el]
            [org.replikativ.spindel.dom.render :as render]
            [org.replikativ.spindel.incremental.interval :as iv]))

(defn view? [path] (boolean (some-> path (str/ends-with? ".view.clj"))))

(defn pane "Where the view goes, in a page. It stays when other files change." [{:keys [path revision text]} target from dispatch! source!]
  (el/div {:class "view-pane"}
    (el/div {:class "view-bar"} (el/button {:class "thread-action" :on-click (fn [_] (source!))} "Source"))
    (el/div {:key (str path (hash text)) :class "view-root"
             :ref (fn [^js node]
                    (when (and node (not (.hasAttribute node "data-requested")))
                      (.setAttribute node "data-requested" "true")
                      (dispatch! [:show-view (assoc target :path path :revision revision) node from])))})))

(defonce ^:private program (atom nil))
(defn- program! []
  (or @program (reset! program (-> (js/fetch "/view/sandbox.js") (.then (fn [^js r] (if (.-ok r) (.text r) (throw (js/Error. "unavailable")))))))))

;; Records are notes with a head of `key: value` lines.

(defn- parse [path text]
  (let [[_ head body] (re-matches #"(?s)---\r?\n(.*?)\r?\n---\r?\n?(.*)" text)]
    (into {:file path :body (str/trim (or body text))}
          (for [line (str/split-lines (or head "")) :let [[_ k v] (re-matches #"([\w-]+):\s*(.*)" line)] :when k]
            [(keyword k) (cond (re-matches #"-?\d+(\.\d+)?" v) (js/parseFloat v) (= v "true") true (= v "false") false
                               (str/starts-with? v "\"") (try (js/JSON.parse v) (catch :default _ v))
                               :else v)]))))
(defn- write [record]
  (str "---\n"
       (str/join (for [[k v] (sort-by (comp name key) (dissoc record :file :body)) :when (and (some? v) (re-matches #"[\w-]+" (name k)))]
                   (str (name k) ": " (if (or (number? v) (boolean? v)) v (js/JSON.stringify (str v))) "\n")))
       "---\n\n" (:body record) "\n"))
(defn- file-name [record]
  (let [name (or (:title record) (:name record) "Record")]
    (str (subs (str/trim (.replace (str name) (js/RegExp. "[^\\p{L}\\p{N} _-]+" "gu") " ")) 0 60) " " (subs (str (random-uuid)) 0 4) ".md")))

(def ^:private plain-tags #{"div" "span" "p" "h2" "h3" "h4" "ul" "ol" "li" "strong" "em" "small" "code" "pre" "table" "thead" "tbody" "tr" "th" "td"})

(defn- draw
  "An element for what the view describes. Only known tags, and of those only
   a title: neither styles nor addresses come from a view."
  [[tag attrs children :as x] {:keys [event! scene! entries] :as host}]
  (if (string? x) x
    (let [kids (mapv #(draw % host) children)
          entry (get entries (get-in attrs [:on-change :handler]))
          props (cond-> (update-vals attrs #(if (and (map? %) (:handler %)) (partial event! (:handler %)) %))
                  entry (assoc :value (:entered entry)))]
      (case tag
        "ui/row" (kit/row props kids) "ui/column" (kit/column props kids) "ui/card" (kit/card props kids) "ui/note" (kit/note props kids)
        "ui/figures" (kit/figures props) "ui/stepper" (kit/stepper props) "ui/slider" (kit/slider props) "ui/choice" (kit/choice props)
        "ui/field" (kit/field props) "ui/button" (kit/button props kids) "ui/chart" (kit/chart props) "ui/records" (kit/records props)
        "ui/scene" (el/element :iframe {:key (:key props) :sandbox "allow-scripts" :class "scene-frame" :src "/scene.html" :title "Scene"
                                        :on-load (fn [^js e] (scene! (.-currentTarget e) (:file props)))})
        (if (plain-tags tag)
          (el/element (keyword tag) {:key (:key props) :title (:title props)} kids)
          (el/p {:key (:key attrs) :class "kit-note warning"} (str "There is no part " tag)))))))

(defn show!
  "Run the view in `node` until that leaves the page. `ask!` sends a command
   and gives its answer, `act!` one that changes something, `open!` a tab."
  [^js node token {:keys [path] :as target} code me {:keys [ask! act! open!]}]
  (let [viewer (str (random-uuid))
        folder (str/replace path #"[^/]*$" "")
        memory (dissoc target :revision :path)
        ended (atom false) sources (atom {}) links (atom []) scenes (atom {}) last-frame (atom nil) round (atom 0)
        ;; What a person did, to tell from what the code does by itself.
        touched (atom 0) heads (atom {}) past (atom []) sent (atom 0) saves (atom 0) queue (atom #queue []) texts (atom {})
        channel (js/MessageChannel.) port (.-port1 channel)
        world (sp/world) state (atom {}) shown (sp/signal world {})
        show! (fn [k v] (when-not (or @ended (= v (get @state k))) (sp/write! shown (swap! state assoc k v))))
        ;; The tree that the view describes and what people entered change together.
        answer! (fn [seen tree] (when-not @ended
                                  (let [{:keys [entries] :as now} (cond-> (assoc @state :seen seen) tree (assoc :tree tree))]
                                    (sp/write! shown (reset! state (assoc now :entries (entered/settle entries (:tree now) seen (js/Date.now))))))))
        input! (fn [input] (.postMessage port #js {:type "show" :input (clj->js input)}))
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
                                   (read! p (fn [text _] (swap! texts assoc p text) (swap! found assoc p (parse p (or text ""))) (when (= (count @found) (count paths)) (finish!)))))))))))
        receive! (fn [k ^js f]
                   (when (.-tick f) (show! :problem (when (.-failure f) (str "The rules stopped: " (.-failure f)))))
                   (when (.-state f)
                     (reset! last-frame f)
                     (doseq [s (vals @scenes)] ((:frame! s) f))
                     (let [second (quot (.-tick f) (.-hz f))]
                       (when (not= second (:second (peek @past)))
                         (swap! past #(vec (take-last 300 (conj (if (> (or (:second (peek %)) 0) second) [] %) {:second second :metrics (js->clj (.. f -state -metrics))}))))))
                     (input! {k (.-state f) :past @past})))
        start! (fn [found]
                 (reset! sources found)
                 (doseq [[k v] found]
                   (if (str/ends-with? v ".world.clj")
                     (swap! links conj (scene/link! token (assoc memory :path (str folder v)) viewer {:receive! (partial receive! k) :problem! #(show! :problem %)}))
                     (records! k (str folder v))))
                 (input! {}))
        gesture? #(< (- (js/performance.now) @touched) 1500)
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
                                        (if problem (show! :problem problem) (do (swap! texts assoc path text) (show! :problem nil) (show! :said (str "Saved " path))))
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
                (let [dir (some-> (get @sources (keyword k)) (#(str folder %))) path (or file (str dir "/" (file-name record)))]
                  (cond
                    (not (gesture?)) (show! :problem "The view tried to save without being asked. Nothing was saved.")
                    (> (swap! saves inc) 20) (show! :problem "The view may save 20 notes at a time. The rest was not saved.")
                    (or (nil? dir) (not (str/starts-with? path (str dir "/"))) (str/includes? path "..")) (show! :problem (str "The view may only save in the folders it names in sources."))
                    :else (do (swap! queue conj {:k (keyword k) :dir dir :path path :new? (nil? file) :text (write record)})
                              (when (= 1 (count @queue)) (write-next! 0))))))
        scene! (fn [^js frame file]
                 (when-not (.hasAttribute frame "data-requested")
                   (.setAttribute frame "data-requested" "true")
                   (read! (str folder file)
                          (fn [code]
                            (if-not code (show! :problem (str "There is no scene " file))
                              (let [s (scene/play! frame code {:id viewer :name me}
                                                   {:input! (fn [v n] (doseq [l @links] ((:act! l) "input" v n))) :presence! (fn [v] (doseq [l @links] ((:act! l) "presence" v)))
                                                    :fault! #(show! :problem %)})]
                                (swap! scenes assoc file s)
                                (when-let [f @last-frame] ((:frame! s) f))))))))
        root (sp/with-world world
               (sp/spin
                 (let [{:keys [tree problem said entries]} (iv/get-new (sp/track shown))]
                   (el/div {:class "view-shown"}
                     (when problem (el/p {:key "problem" :role "alert" :class "scene-issue"} problem))
                     (if tree (draw tree {:event! event! :scene! scene! :entries entries}) (when-not problem (el/p {:key "wait" :class "kit-note"} "Starting…")))
                     (when said (el/p {:key "said" :role "status" :class "kit-note"} said))))))
        mount (render/render! node root (browser/make-dom-discharge js/document) {:world world})
        clock (js/setInterval #(doseq [[k v] @sources :when (not (str/ends-with? v ".world.clj"))] (records! k (str folder v))) 10000)]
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
                "failed" (show! :problem (.-message m))
                "ask" (case (.-op m)
                        "send!" (doseq [l @links] ((:act! l) "input" (.-value m) (js/Date.now)))
                        "save!" (save! (.-source m) (js->clj (.-record m) :keywordize-keys true))
                        "open!" (when (gesture?) (open! (.-path m))))
                nil))))
    (.appendChild (.-parentElement node) frame)
    (set! (.-onload frame)
          (fn [_] (-> (program!)
                      (.then (fn [text] (.postMessage (.-contentWindow frame) #js {:type "simmis:view" :program text :code code :me me} "*" #js [(.-port2 channel)])))
                      (.catch (fn [_] (reset! program nil) (show! :problem "The interpreter could not be loaded."))))))
    (scene/while-shown! node
      (fn []
        (reset! ended true) (js/clearInterval clock) (.close port) (.remove frame)
        (doseq [l @links] ((:close! l))) (doseq [s (vals @scenes)] ((:close! s)))
        (render/unmount! mount) (sp/release-world! world)))))
