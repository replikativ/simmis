(ns is.simm.desktop.memory.transfer
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.icons :as icons]
            [org.replikativ.spindel.dom.elements :as el]))

(defn read-file!
  "The command that saves a file. One that is too large to be sent with it goes along
   in its metadata, for `upload!` of the transport."
  [file save! fail!]
  (if (> (.-size file) 16777216)
    (save! (with-meta {:op :save-file :path (.-name file) :create-only true :size (.-size file)} {:file file}))
    (let [reader (js/FileReader.)]
      (set! (.-onerror reader) #(fail! :invalid-file))
      (set! (.-onload reader)
            #(save! {:op :save-file :path (.-name file) :create-only true
                     :base64 (last (str/split (.-result reader) #"," -1))}))
      (.readAsDataURL reader file))))

(defn batch!
  "One file in flight. Advance only from its acknowledged revision. Files are
   pairs of a name, which may include folders, and a File object, which stays
   outside app state. Stop on an unknown outcome. A refused file is the end of
   a single upload. Among several it is skipped and named at the end."
  [{:keys [files basis folder paths target]} read-head! save! active? progress! finish!]
  (letfn [(place [name] (str (when (and folder (not= folder "/")) (str folder "/")) name))
          (done [skipped issue]
            (when (seq skipped)
              (js/alert (str "Not uploaded, because of their content, name or size, or because they already exist:\n\n"
                             (str/join "\n" (take 20 skipped))
                             (when (> (count skipped) 20) (str "\n… and " (- (count skipped) 20) " more")))))
            (finish! issue))
          ;; A new large file goes onto what others saved meanwhile, which nobody here has
          ;; seen. So files that replace others come before it.
          (order [files] (vec (sort-by #(not (contains? paths (place (first %)))) files)))
          (step [ordered i revision proposal skipped]
            (let [[name file] (get ordered i)]
              (cond
                (or (not file) (not (active?))) (done skipped nil)
                (nil? revision) (done skipped :unavailable)
                :else
                (let [path (place name)
                      replace? (contains? paths path)
                      skip! (fn [issue]
                              (if (next files)
                                (step ordered (inc i) revision proposal (conj skipped path))
                                (finish! issue)))]
                  (if (and replace? (not (js/confirm (str "Replace " path " with a new revision?"))))
                    (done skipped nil)
                    (do
                      (progress! (str (inc i) " of " (count files) " · " path))
                      (read-file! file
                        (fn [cmd]
                          (if (active?)
                            (save! (cond-> (merge cmd target {:basis revision :path path})
                                     proposal (assoc :proposal proposal)
                                     replace? (dissoc :create-only))
                                   (fn [{:keys [error receipt]}]
                                     (cond
                                       ;; The first file can begin a draft, which gets the others too.
                                       (nil? error) (step ordered (inc i) (:revision receipt) (:proposal receipt) skipped)
                                       (#{:invalid :limit :conflict} error) (skip! nil)
                                       :else (done skipped nil))))
                            (done skipped nil)))
                        skip!)))))))]
    (if basis (step (order files) 0 basis nil [])
        (read-head! (assoc target :op :files :folder "/")
                    (fn [{:keys [revision error]}] (if error (finish! error) (step (order files) 0 revision nil [])))))))

(defn pasted
  "Files on the clipboard as [path file] pairs, such as a screenshot, or nil.
   Text wins: an office program adds a picture of what was copied."
  [^js event]
  (let [data (.-clipboardData event) files (vec (array-seq (.-files data)))]
    (when (and (seq files) (not (.includes (.-types data) "text/plain")))
      (let [now (js/Date.) two #(.padStart (str %) 2 "0")
            stamp (str (.getFullYear now) "-" (two (inc (.getMonth now))) "-" (two (.getDate now)) " "
                       (two (.getHours now)) "." (two (.getMinutes now)) "." (two (.getSeconds now)))]
        (into [] (map-indexed (fn [i ^js file]
                                ;; Browsers call every pasted picture image.png.
                                (if-let [[_ extension] (re-matches #"image\.(\w+)" (.-name file))]
                                  [(str "Pictures/" stamp (when (pos? i) (str " " (inc i))) "." extension) file]
                                  [(.-name file) file]))) files)))))

(defn- named [files] (mapv (juxt #(.-name %) identity) files))

(defn- entries!
  "Everything below dropped entries as [path file], without hidden files."
  [entries prefix]
  (-> (js/Promise.all
        (into-array
          (for [^js entry entries :when (not (str/starts-with? (.-name entry) "."))
                :let [path (str prefix (.-name entry))]]
            (if (.-isFile entry)
              (js/Promise. (fn [ok fail] (.file entry #(ok [[path %]]) fail)))
              (let [reader (.createReader entry)]
                ;; A reader hands out a folder in parts and ends with an empty one.
                (letfn [(more [seen]
                          (-> (js/Promise. (fn [ok fail] (.readEntries reader ok fail)))
                              (.then (fn [part]
                                       (if (zero? (.-length part))
                                         (entries! seen (str path "/"))
                                         (more (into seen (array-seq part))))))))]
                  (more [])))))))
      (.then #(into [] cat (array-seq %)))))

(def ^:private max-files 500)

(defn- dropped!
  "Hand the dropped files to receive!, with those inside dropped folders."
  [^js data receive!]
  ;; Entries can only be taken while the drop is being handled.
  (let [entries (into [] (keep #(when (= "file" (.-kind %)) (.webkitGetAsEntry %))) (array-seq (.-items data)))
        folders (filter #(.-isDirectory %) entries)]
    (if (empty? folders)
      (receive! (named (array-seq (.-files data))))
      (-> (entries! entries "")
          (.then (fn [files]
                   (let [files (vec (sort-by first files)) n (count files)
                         names (str/join ", " (map #(.-name %) folders))]
                     (cond
                       (zero? n) (js/alert (str "No files in " names "."))
                       (> n max-files) (js/alert (str names " has " n " files. Drop at most " max-files " at once."))
                       (js/confirm (str "Upload " n (if (= 1 n) " file" " files") " from " names "?")) (receive! files)))))
          (.catch #(js/alert "This folder could not be read."))))))

(def ^:private reference-type "application/x-simmis-memory")
(defonce ^:private dragging (atom nil))

(defn end! [_] (reset! dragging nil))

(defn- source "The request for one file, without what else is dragged." [ref]
  (dissoc ref :paths :copies :folder?))

(defn drag-start
  "Drag a file or folder inside Simmis. With `ticket!`, Chromium browsers also save
   the file where it is dropped outside. Others ignore that,
   and so do file managers on Linux. Offering them the address as well only
   makes them save a note with the address in it."
  [ref ticket!]
  (fn [e]
    (let [data (.-dataTransfer e) ticket (str (random-uuid))
          ref (merge {:paths [(:path ref)] :copies [[(last (str/split (:path ref) #"/")) (:path ref)]]} ref)
          single? (and (not (:folder? ref)) (= 1 (count (:paths ref))))]
      (reset! dragging ref)
      (.setData data reference-type "reference")
      (set! (.-effectAllowed data) "copyMove")
      (.stopPropagation e)
      (when single?
        (.setData data "DownloadURL" (str "application/octet-stream:" (last (str/split (:path ref) #"/")) ":"
                                          (.-origin js/location) "/file/" ticket))
        (ticket! ticket (source ref))))))

(defn drop-target
  "Take files from outside with `upload!` and what is dragged within Simmis
   with `cite!`. `effect` tells if that is a \"copy\", a \"move\" or neither."
  [upload! cite! & [effect]]
  (let [effect (or effect #(when-not (or (:folder? %) (next (:paths %))) "copy"))
        accept (fn [e]
                 (let [types (set (array-seq (.. e -dataTransfer -types)))]
                   (when (or (types "Files") (types reference-type))
                     (.preventDefault e)
                     (.stopPropagation e)
                     (if (types reference-type)
                       (when (and @dragging (effect @dragging)) cite!)
                       upload!))))]
    {:on-dragover (fn [e]
                    (let [ok? (accept e)]
                      (when ok? (.setAttribute (.-currentTarget e) "data-dropping" "true"))
                      (when (.-defaultPrevented e)
                        (set! (.. e -dataTransfer -dropEffect) (cond (not ok?) "none" (= ok? cite!) (effect @dragging) :else "copy")))))
     :on-dragleave #(.removeAttribute (.-currentTarget %) "data-dropping")
     :on-drop (fn [e]
                (.removeAttribute (.-currentTarget e) "data-dropping")
                (when-let [receive! (accept e)]
                  (let [data (.-dataTransfer e)]
                    (if (and (= receive! upload!) (pos? (.. data -files -length))) (dropped! data receive!)
                        (when (and @dragging (= receive! cite!)) (cite! @dragging)))))
                (reset! dragging nil))}))

(defn upload [label disabled? save!]
  (el/span {:class "file-upload"}
    (el/button {:class "thread-action" :disabled (boolean disabled?)
                :title "Up to 2 GiB per file · Word and Excel 4 MiB"
                :on-click #(.click (.querySelector (.. % -currentTarget -parentElement) "input"))}
      (icons/icon :upload) label)
    (el/element :input {:type "file" :hidden true :multiple true :aria-label label
                        :disabled (boolean disabled?)  :on-change (fn [e]
                          (let [input (.-target e)
                                files (vec (array-seq (.-files input)))]
                            (set! (.-value input) "")
                            (when (seq files) (save! (named files)))))})))

(defn buffer [{:keys [base64]}]
  (.-buffer (js/Uint8Array.from (js/atob base64) #(.charCodeAt % 0))))

(defn copies!
  "Read files of one Memory as [name file] pairs, ready to upload to another. `blob!`
   gets a large one."
  [{:keys [copies] :as ref} read! blob! done!]
  (if (> (count copies) 200)
    (js/alert (str "These are " (count copies) " files. Copy at most 200 at once."))
    (let [source (source ref)]
      ((fn step [i files]
         (if-let [[label path] (get copies i)]
           (let [target (assoc source :path path)
                 add! #(step (inc i) (conj files [label (js/File. #js [%] label)]))]
             (read! target #(cond (:large %) (blob! target add!) % (add! (buffer %)))))
           (done! files)))
       0 []))))

(defn download!
  "Have the browser save a file, or what is at `address`."
  [{:keys [path base64]} & [address]]
  (let [a (.createElement js/document "a")]
    (set! (.-download a) (last (str/split path #"/")))
    (set! (.-href a) (or address (str "data:application/octet-stream;base64," base64)))
    (.click a)))
