(ns is.simm.desktop.memory.media
  "Files that the browser itself can show or play: PDFs, pictures, video and
   sound. The bytes come through the signed-in session. The element gets a
   temporary address of them that only this page knows. Large video and sound
   stays on the server, which gives the player one part after another."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.transfer :as transfer]
            [org.replikativ.spindel.dom.elements :as el]))

(def ^:private types
  {"pdf" "application/pdf"
   "png" "image/png" "jpg" "image/jpeg" "jpeg" "image/jpeg" "gif" "image/gif" "webp" "image/webp" "avif" "image/avif"
   "bmp" "image/bmp" "ico" "image/x-icon" "svg" "image/svg+xml"
   ;; A .mov mostly holds what an .mp4 does, and browsers refuse its own type.
   "mp4" "video/mp4" "m4v" "video/mp4" "mov" "video/mp4" "webm" "video/webm" "ogv" "video/ogg"
   "mp3" "audio/mpeg" "m4a" "audio/mp4" "aac" "audio/aac" "ogg" "audio/ogg" "oga" "audio/ogg" "opus" "audio/ogg"
   "wav" "audio/wav" "flac" "audio/flac"})

(defn- mime [path] (types (some-> (re-find #"\.([^./]+)$" path) second str/lower-case)))
(defn kind "What a file is by its name: :pdf, :image, :video, :audio or nil." [path]
  (when-let [type (mime path)]
    (if (= "application/pdf" type) :pdf (keyword (first (str/split type #"/"))))))

;; An element reads its address again to print, save or seek, so keep it while
;; the element is on the page.
(defonce ^:private shown (atom {}))

(defn plays? [path] (contains? #{:video :audio} (kind path)))

(defn show!
  "Give the element a file, or the Blob `blob` of a large one."
  [^js node {:keys [path] :as document} & [blob]]
  (doseq [[^js old url] @shown :when (or (= old node) (not (.-isConnected old)))]
    (js/URL.revokeObjectURL url)
    (swap! shown dissoc old))
  (when (.-isConnected node)
    ;; Whatever the bytes are, the type keeps them from running as a page.
    (let [url (js/URL.createObjectURL (js/Blob. #js [(or blob (transfer/buffer document))] #js {:type (mime path)}))]
      (swap! shown assoc node url)
      (set! (.-src node) (cond-> url (= :pdf (kind path)) (str "#navpanes=0&view=FitH"))))))

(defn- request! [dispatch! target ^js node]
  (when (and node (not (.hasAttribute node "data-requested")))
    (.setAttribute node "data-requested" "true")
    (dispatch! [:show-media target node])))

(defn- failed! [^js event]
  (.setAttribute (.closest (.-currentTarget event) ".media-view") "data-failed" "true"))

(defn picture "A picture among text. `open!`, if any, shows it by itself." [{:keys [path] :as target} label k dispatch! & [open!]]
  (el/img {:key (str path k) :class "note-picture" :alt (or (not-empty label) path) :title (or (not-empty label) path)
           :on-click (when open! (fn [event] (.stopPropagation event) (open!) nil))
           :ref #(request! dispatch! target %)}))

(defn player "Sound among text." [{:keys [path] :as target} dispatch!]
  (el/element :audio {:key (str "play" path) :class "note-sound" :controls true :preload "none" :aria-label path
                      :ref #(request! dispatch! target %)}))

(defn view
  "`target` says of which revision, or of which side of a proposal. `write-down!`,
   if any, turns what is said in it into a page."
  [{:keys [path revision version side] :as target} dispatch! & [write-down!]]
  (let [k (str revision version side path) name (last (str/split path #"/")) kind (kind path)
        load! #(request! dispatch! target %)]
    (if (= :pdf kind)
      (el/element :iframe
        {:key k :class "pdf-view" :title (str "PDF · " name) :data-revision revision
         :on-load (fn [event] (request! dispatch! target (.-currentTarget event)))
         :src "about:blank"})
      (el/div {:key k :class "media-view"}
        (case kind
          :image (el/img {:alt name :title "Click for the original size" :ref load! :on-error failed!
                          :on-click (fn [event] (.toggleAttribute (.-currentTarget event) "data-original") nil)})
          :video (el/element :video {:controls true :preload "metadata" :playsinline true :aria-label name :ref load! :on-error failed!})
          :audio (el/element :audio {:controls true :preload "metadata" :aria-label name :ref load! :on-error failed!}))
        (when (and write-down! (#{:video :audio} kind))
          (el/button {:class "desk-action" :title "Make a page of the speech in this file. It is turned into text on this server."
                      :on-click (fn [_] (write-down!) nil)}
            "Write down what is said"))
        (el/p {:class "media-failed" :role "alert"} "Your browser cannot open this file. Download it to use another program.")))))

(defn review "A changed file before and after." [target {:keys [path change]} dispatch!]
  (el/div {:class "media-comparison"}
    (mapv (fn [[side label]]
            (el/div {:key side} (el/strong {} label) (view (assoc target :path path :side side) dispatch!)))
          (cond-> [] (not= :added change) (conj ["before" "Original"]) (not= :removed change) (conj ["after" "Proposed"])))))
