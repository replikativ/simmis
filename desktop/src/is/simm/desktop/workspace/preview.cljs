(ns is.simm.desktop.workspace.preview
  "Desktop-owned previews. Controls use local data. Resource links may
   request a single read through the current session after dwell."
  (:require [cljs.reader :as reader]
            [clojure.string :as str]
            [is.simm.desktop.memory.collections :as collections]
            [is.simm.desktop.ui.markdown :as markdown]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- rail [node] (.closest node "[data-preview-rail]"))

(defn- beside [column]
  ;; Keep the entire column clear, including nested rows and trailing actions.
  (let [bounds (.getBoundingClientRect column)
        right (- (.-innerWidth js/window) (.-right bounds) 16)
        left (- (.-left bounds) 16)]
    (cond
      (>= right 180) {:edge (+ (.-right bounds) 8) :space right}
      (and (= "files" (.getAttribute column "data-preview-rail")) (>= left 180))
      {:edge (- (.-left bounds) 8) :space left :flip? true})))

(defn place! [button popup]
  (let [rect (.getBoundingClientRect button)
        column (rail button)
        {:keys [edge space flip?]} (when column (beside column))]
    (if (and column (nil? space))
      (.hidePopover popup)
      (do
        (set! (.. popup -style -maxWidth) (if space (str space "px") ""))
        (let [width (.-offsetWidth popup)
              height (.-offsetHeight popup)
              left (if edge (if flip? (- edge width) edge)
                       (max 8 (min (- (.-innerWidth js/window) width 8) (- (.-right rect) width))))
              below (+ (.-bottom rect) 6)
              top (cond
                    edge (.-top rect)
                    (and (> (+ below height 8) (.-innerHeight js/window))
                         (> (.-top rect) (+ height 14))) (- (.-top rect) height 6)
                    :else below)]
          (set! (.. popup -style -left) (str left "px"))
          (set! (.. popup -style -top) (str (max 8 (min top (- (.-innerHeight js/window) height 8))) "px")))))))

(defn- mount! [host]
  (let [button (.-firstElementChild host)
        popup (.-lastElementChild host)
        menu? (= "region" (.getAttribute popup "role"))
        pinned? (volatile! false)
        timer (volatile! nil)
        cancel! #(js/clearTimeout @timer)
        open? #(.matches popup ":popover-open")
        hide! (fn []
                (cancel!)
                (vreset! pinned? false)
                (when (open?) (.hidePopover popup))
                (when menu? (.setAttribute button "aria-expanded" "false")))
        outside (fn [event]
                  (when-not (.contains popup (.-target event)) (hide!)))
        escape (fn [event]
                 (when (= "Escape" (.-key event))
                   (.stopPropagation event)
                   (when (.contains popup (.-activeElement js/document)) (.focus button))
                   (hide!)))
        track! (fn [active?]
                 (if active?
                   (do (.addEventListener js/document "keydown" escape true)
                       (.addEventListener js/document "scroll" outside true)
                       (.addEventListener js/window "resize" hide!))
                   (do (.removeEventListener js/document "keydown" escape true)
                       (.removeEventListener js/document "scroll" outside true)
                       (.removeEventListener js/window "resize" hide!))))
        toggle! (fn [_]
                  (track! (open?))
                  (when-not (open?) (hide!)))
        show! (fn []
                (cancel!)
                (when (and (.-isConnected host) (not (open?)))
                  (.showPopover popup)
                  (place! button popup)
                  (when menu? (.setAttribute button "aria-expanded" "true"))))
        enter! (fn [e]
                 (cancel!)
                 (when (and (= "mouse" (.-pointerType e)) (not (open?)))
                   (vreset! timer (js/setTimeout show! (if (rail button) 400 250)))))
        move! (fn [e] (when (and (rail button) (not (open?))) (enter! e)))
        leave! (fn [_]
                 (cancel!)
                 (when-not (or @pinned? (.matches button ":focus-visible")
                               (.contains popup (.-activeElement js/document)))
                   (vreset! timer (js/setTimeout hide! 160))))
        focus! (fn [_] (when (.matches button ":focus-visible") (show!)))
        blur! (fn [e] (when-not (.contains host (.-relatedTarget e)) (hide!)))
        click! (fn [e]
                 (cond
                   (.contains button (.-target e))
                   (if (and menu? (not @pinned?))
                     (do (show!) (vreset! pinned? true))
                     (hide!))
                   (.closest (.-target e) "a") (hide!)))]
    (.addEventListener popup "toggle" toggle!)
    (.addEventListener host "pointerenter" enter!)
    (.addEventListener host "pointermove" move!)
    (.addEventListener host "pointerleave" leave!)
    (.addEventListener button "focus" focus!)
    (.addEventListener host "focusout" blur!)
    (.addEventListener host "click" click!)
    (fn []
      (hide!)
      (track! false)
      (.removeEventListener popup "toggle" toggle!)
      (.removeEventListener host "pointerenter" enter!)
      (.removeEventListener host "pointermove" move!)
      (.removeEventListener host "pointerleave" leave!)
      (.removeEventListener button "focus" focus!)
      (.removeEventListener host "focusout" blur!)
      (.removeEventListener host "click" click!))))

(defn control [kind label description action & [badge content]]
  (el/div {:class "preview-control" :ref mount!}
    (el/button {:class (str "shell-tool shell-" (name kind))
                :aria-label label :aria-description description
                :aria-expanded (when content "false")
                :on-click (fn [_] (when action (action)))}
      (icons/icon kind)
      (when badge (el/span {:class "preview-count" :aria-hidden "true"} (str badge))))
    (el/div {:class "control-preview" :popover "auto"
             :role (if content "region" "tooltip") :aria-label label}
      (el/strong {} label)
      (el/p {} description)
      content)))

(defn tip [title detail]
  (pr-str {:title title :detail detail}))

(defn- attribute [node k]
  (some-> node (.getAttribute k) reader/read-string))

(defn- describe [node last-sync]
  (let [scope (.closest node "[data-memory-scope]")
        memory (attribute scope "data-memory-scope")
        file (.getAttribute node "data-file")
        wiki (.getAttribute node "data-wiki")
        dest (cond
               file {:path file}
               wiki (markdown/preview-address (markdown/destination (attribute scope "data-wiki-scope") wiki))
               :else (attribute node "data-peek"))]
    (cond
      (:connection dest)
      (assoc dest :detail (str (.-origin js/location)
                               (when last-sync (str "\nLast sync · " (.toLocaleTimeString last-sync)))))
      (= collections/schema-path (:path dest))
      {:title "Contacts & matters" :detail "Browse records and the properties defined in this Memory."}
      (and (:path dest) (re-matches #"Collections/[^/]+\.edn" (:path dest)))
      {:title (collections/file-label (:path dest)) :detail "Open a saved view of this Memory’s records."}
      (and (:path dest) (not (:memory dest))) (when memory (merge memory dest))
      :else dest)))

(defn surface []
  (el/div {:id "resource-preview" :class "control-preview resource-preview"
           :popover "auto" :role "tooltip"}
    (el/strong {}) (el/p {}) (el/element :small {})))

(defn install!
  "One delegated surface per desktop. Re-read attributes after dwell so a
   recycled row cannot receive another target's result. Cache only pinned
   revisions and forget the entire cache at the authorization boundary."
  [root request!]
  (let [active (volatile! nil)
        cache (volatile! {})
        last-sync (volatile! nil)
        timer (volatile! nil)
        dwelling (volatile! nil)
        cancel (volatile! nil)
        surface #(.querySelector root "#resource-preview")
        clear! (fn []
                 (js/clearTimeout @timer)
                 (when-let [abort @cancel] (abort) (vreset! cancel nil))
                 (when-let [node @active] (.removeAttribute node "aria-describedby"))
                 (vreset! dwelling nil)
                 (vreset! active nil)
                 (when-let [popup (surface)]
                   (when (.matches popup ":popover-open") (.hidePopover popup))
                   (doseq [child (array-seq (.-children popup))] (set! (.-textContent child) ""))))
        reset! (fn [] (clear!) (vreset! cache {}))
        show! (fn [node {:keys [title detail source]}]
                (when-let [popup (surface)]
                  (set! (.. popup -firstElementChild -textContent) (or title "Preview unavailable"))
                  (set! (.. popup -firstElementChild -nextElementSibling -textContent)
                        (-> (or detail "")
                            (str/replace markdown/wiki-pattern (fn [[_ target alias]] (or alias target)))
                            (str/replace #"\n{2,}" "\n")))
                  (set! (.. popup -lastElementChild -textContent) (or source ""))
                  (.setAttribute node "aria-describedby" "resource-preview")
                  (when-not (.matches popup ":popover-open") (.showPopover popup))
                  (place! node popup)))
        resolve! (fn [node]
                   (when (and (identical? node @active) (.-isConnected node) (surface))
                     (when-let [dest (describe node @last-sync)]
                       (if-let [local (or (when (:title dest) dest) (get @cache dest))]
                         (show! node local)
                         (vreset! cancel
                           (request! dest
                             (fn [info]
                               (when (and (identical? node @active) (.-isConnected node)
                                          (= dest (describe node @last-sync)))
                                 (when (and (:title info) (:revision dest))
                                   (when (>= (count @cache) 24) (vreset! cache {}))
                                   (vswap! cache assoc dest info))
                                 (show! node info)))))))))
        dwell! (fn [node]
                 (js/clearTimeout @timer)
                 (vreset! dwelling node)
                 (vreset! timer (js/setTimeout
                                  (fn []
                                    (vreset! dwelling nil)
                                    (when (and (.-isConnected node) (some-> (rail node) beside))
                                      (resolve! node))) 400)))
        move! (fn [e]
                (when (and @dwelling (= "mouse" (.-pointerType e))
                           (.contains @dwelling (.-target e)))
                  (dwell! @dwelling)))
        closest #(when (instance? js/Element %) (.closest % "[data-peek],[data-file],[data-wiki]"))
        inside? #(and (instance? js/Element %) (.closest % "#resource-preview"))
        enter! (fn [e]
                 (let [node (closest (.-target e))
                       focus? (= "focusin" (.-type e))]
                   (when (inside? (.-target e)) (js/clearTimeout @timer))
                   (when (and node (if focus? (.matches node ":focus-visible") (= "mouse" (.-pointerType e))))
                     (if (identical? node @active)
                       (when-not (identical? node (closest (.-relatedTarget e)))
                         (js/clearTimeout @timer))
                       (do (clear!)
                           (vreset! active node)
                           (if (and (not focus?) (rail node))
                             (dwell! node)
                             (vreset! timer (js/setTimeout #(resolve! node) (if focus? 80 340)))))))))
        leave! (fn [e]
                 (when (and @active
                            (or (inside? (.-target e)) (identical? @active (closest (.-target e))))
                            (not (inside? (.-relatedTarget e)))
                            (not (identical? @active (closest (.-relatedTarget e)))))
                   (js/clearTimeout @timer)
                   (if (and (= "pointerout" (.-type e)) (some-> (surface) (.matches ":popover-open")))
                     (vreset! timer (js/setTimeout clear! 160))
                     (clear!))))
        dismiss! (fn [_] (when @active (clear!)))
        escape! (fn [e] (when (and @active (= "Escape" (.-key e))) (clear!)))
        events [[root "pointermove" move!] [root "pointerover" enter!] [root "pointerout" leave!]
                [root "focusin" enter!] [root "focusout" leave!]
                [js/document "keydown" escape!] [js/document "pointerdown" dismiss!]
                [js/document "scroll" dismiss!] [js/window "resize" dismiss!]]]
    (doseq [[node event f] events] (.addEventListener node event f true))
    {:reset! reset!
     :synced! #(vreset! last-sync (js/Date.))
     :dispose! (fn []
                 (reset!)
                 (doseq [[node event f] events] (.removeEventListener node event f true)))}))
