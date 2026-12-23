(ns is.simm.desktop.memory.transfer
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn read-file! [file save! fail!]
  (if (> (.-size file) 1048576)
    (fail! :file-limit)
    (let [reader (js/FileReader.)]
      (set! (.-onerror reader) #(fail! :invalid-file))
      (set! (.-onload reader)
            #(save! {:op :save-file :path (.-name file) :create-only true
                     :base64 (last (str/split (.-result reader) #"," -1))}))
      (.readAsDataURL reader file))))

(defn batch!
  "One file in flight. Advance only from its acknowledged revision.
   Stop on any refusal or unknown outcome. File objects stay outside app state."
  [{:keys [files basis folder paths target]} read-head! save! active? progress! finish!]
  (letfn [(step [i revision]
            (let [file (get files i)]
              (cond
                (or (not file) (not (active?))) (finish! nil)
                (nil? revision) (finish! :unavailable)
                :else
                (let [path (str (when (and folder (not= folder "/")) (str folder "/")) (.-name file))
                      replace? (contains? paths path)]
                  (if (and replace? (not (js/confirm (str "Replace " path " with a new revision?"))))
                    (finish! nil)
                    (do
                      (progress! (str (inc i) " of " (count files) " · " path))
                      (read-file! file
                        (fn [cmd]
                          (if (active?)
                            (save! (cond-> (merge cmd target {:basis revision :path path})
                                     replace? (dissoc :create-only))
                                   (fn [{:keys [error receipt]}]
                                     (if error (finish! nil) (step (inc i) (:revision receipt)))))
                            (finish! nil)))
                        finish!)))))))]
    (if basis (step 0 basis)
        (read-head! (assoc target :op :files :folder "/")
                    (fn [{:keys [revision error]}] (if error (finish! error) (step 0 revision)))))))

(def ^:private reference-type "application/x-simmis-memory")
(defonce ^:private dragging (atom nil))

(defn end! [_] (reset! dragging nil))

(defn drag-start [ref]
  (fn [e]
                   (reset! dragging ref)
                   (.setData (.-dataTransfer e) reference-type "reference")
                   (set! (.. e -dataTransfer -effectAllowed) "copy")))

(defn drop-target [upload! cite!]
  (let [accept (fn [e]
                 (let [types (set (array-seq (.. e -dataTransfer -types)))]
                   (when (or (types "Files") (types reference-type))
                     (.preventDefault e)
                     (.stopPropagation e)
                     (if (types "Files") upload! (when @dragging cite!)))))]
    {:on-dragover (fn [e]
                    (when (accept e)
                      (.setAttribute (.-currentTarget e) "data-dropping" "true")
                      (set! (.. e -dataTransfer -dropEffect) "copy")))
     :on-dragleave #(.removeAttribute (.-currentTarget %) "data-dropping")
     :on-drop (fn [e]
                (.removeAttribute (.-currentTarget e) "data-dropping")
                (when-let [receive! (accept e)]
                  (let [files (vec (array-seq (.. e -dataTransfer -files)))]
                    (if (seq files) (receive! files)
                        (when (and @dragging (= receive! cite!)) (cite! @dragging)))))
                (reset! dragging nil))}))

(defn upload [label disabled? save!]
  (el/span {:class "file-upload"}
    (el/button {:class "thread-action" :disabled (boolean disabled?)
                :title "Up to 1 MiB per file · 32 KiB for text"
                :on-click #(.click (.querySelector (.. % -currentTarget -parentElement) "input"))}
      (icons/icon :upload) label)
    (el/element :input {:type "file" :hidden true :multiple true :aria-label label
                        :disabled (boolean disabled?)  :on-change (fn [e]
                          (let [input (.-target e)
                                files (vec (array-seq (.-files input)))]
                            (set! (.-value input) "")
                            (when (seq files) (save! files))))})))

(defn buffer [{:keys [base64]}]
  (.-buffer (js/Uint8Array.from (js/atob base64) #(.charCodeAt % 0))))

(defn download! [{:keys [path base64]}]
  (let [a (.createElement js/document "a")]
    (set! (.-download a) (last (str/split path #"/")))
    (set! (.-href a) (str "data:application/octet-stream;base64," base64))
    (.click a)))
