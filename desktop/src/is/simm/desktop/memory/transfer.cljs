(ns is.simm.desktop.memory.transfer
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- read-file! [input save!]
  (let [file (aget (.-files input) 0)]
    (set! (.-value input) "")
    (when file
      (if (> (.-size file) 1048576)
        (js/alert "Choose a file up to 1 MiB. Text files can be up to 32 KiB.")
        (let [reader (js/FileReader.)]
          (set! (.-onerror reader) #(js/alert "Could not read the file."))
          (set! (.-onload reader)
                #(when (.-isConnected input)
                   (save! {:op :save-file :path (.-name file) :create-only true
                           :base64 (last (str/split (.-result reader) #"," -1))})))
          (.readAsDataURL reader file))))))

(defn upload [label disabled? save!]
  (el/span {:class "file-upload"}
    (el/button {:class "thread-action" :disabled (boolean disabled?)
                :title "Up to 1 MiB per file · 32 KiB for text"
                :on-click #(.click (.querySelector (.. % -currentTarget -parentElement) "input"))}
      (icons/icon :upload) label)
    (el/element :input {:type "file" :hidden true :aria-label label
                        :disabled (boolean disabled?) :on-change #(read-file! (.-target %) save!)})))

(defn download! [{:keys [path base64]}]
  (let [a (.createElement js/document "a")]
    (set! (.-download a) (last (str/split path #"/")))
    (set! (.-href a) (str "data:application/octet-stream;base64," base64))
    (.click a)))
