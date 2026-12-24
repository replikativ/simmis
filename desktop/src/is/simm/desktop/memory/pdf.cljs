(ns is.simm.desktop.memory.pdf
  "PDFs in the browser's own viewer, which brings scrolling, zoom, search and
   printing. The bytes come through the signed-in session. The viewer gets a
   temporary address of them that only this page knows."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.transfer :as transfer]
            [org.replikativ.spindel.dom.elements :as el]))

(defn pdf? [path] (str/ends-with? (str/lower-case path) ".pdf"))

;; The viewer reads the address again to save or print, so keep it while the
;; frame is on the page.
(defonce ^:private shown (atom {}))

(defn show! [^js frame document]
  (doseq [[^js old url] @shown :when (or (= old frame) (not (.-isConnected old)))]
    (js/URL.revokeObjectURL url)
    (swap! shown dissoc old))
  (when (.-isConnected frame)
    ;; Whatever the bytes are, the type keeps them from running as a page.
    (let [url (js/URL.createObjectURL (js/Blob. #js [(transfer/buffer document)] #js {:type "application/pdf"}))]
      (swap! shown assoc frame url)
      (set! (.-src frame) (str url "#navpanes=0&view=FitH")))))

(defn view [{:keys [path revision]} target dispatch!]
  (el/element :iframe
    {:key (str revision path) :class "pdf-view" :title (str "PDF · " (last (str/split path #"/")))
     :data-revision revision
     :on-load (fn [event]
                (let [frame (.-currentTarget event)]
                  (when-not (.hasAttribute frame "data-requested")
                    (.setAttribute frame "data-requested" "true")
                    (dispatch! [:show-pdf (assoc target :path path :revision revision) frame]))))
     :src "about:blank"}))
