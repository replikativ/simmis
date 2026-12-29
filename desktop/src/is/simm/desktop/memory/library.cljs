(ns is.simm.desktop.memory.library
  "A file editor belongs to one pane and one admitted Memory path."
  (:require [is.simm.desktop.memory.actions :as page-actions]
            [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.ui.controls :refer [jump]]
            [is.simm.desktop.ui.icons :as icons]
            [clojure.string :as str]
            [is.simm.desktop.memory.office :as office]
            [is.simm.desktop.memory.media :as media]
            [is.simm.desktop.memory.scene :as scene]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.workspace.preview :as preview]
            [is.simm.desktop.review.reviews :as reviews]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.memory.source-editor :as source]
            [is.simm.desktop.memory.forms :as forms]
            [is.simm.desktop.memory.collections :as collections]
            [is.simm.desktop.ui.markdown :as markdown]
            [is.simm.desktop.memory.notebook :as notebook]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- filename [path] (last (str/split path #"/")))

(defn- into-folder [folder path] (str (when-not (contains? #{"/" ""} folder) (str folder "/")) (filename path)))

(defn- bundle
  "Files and folders to act on together, without what a chosen folder already
   holds. `copies` names every file below them as it is called elsewhere."
  [all paths]
  (let [below? (fn [folder path] (str/starts-with? path (str folder "/")))
        tops (vec (sort (remove (fn [p] (some #(below? % p) paths)) paths)))]
    {:paths tops
     :copies (vec (for [top tops, path (sort all) :when (or (= top path) (below? top path))]
                    [(str (filename top) (subs path (count top))) path]))}))

(defn- listing-drop
  "Files from outside are uploaded and those of another Memory copied.
   Within one Memory files and folders move."
  [folder {:keys [memory]} {:keys [upload! copy! move!]}]
  (let [moves (fn [{:keys [paths]}]
                (let [pairs (for [p paths :let [to (into-folder folder p)] :when (not= p to)] [p to])]
                  (when-not (some (fn [[p to]] (str/starts-with? to (str p "/"))) pairs) (seq pairs))))]
    (transfer/drop-target (when upload! #(upload! folder %))
                          (when upload! #(if (= memory (:memory %)) (move! (moves %)) (copy! folder %)))
                          #(if (= memory (:memory %)) (when (moves %) "move") "copy"))))

(defn- ask-destination [path move!]
  (let [to (some-> (js/prompt "New name, or a path to move it:" path) str/trim (str/replace #"^/+|/+$" ""))]
    (when-not (or (str/blank? to) (= to path)) (move! [[path to]]))))

(defn- arrange-tools [path {:keys [upload! move! delete!]}]
  (when upload!
    (el/span {:class "file-tools"}
      (icons/tool :rename (str "Rename or move " path) #(ask-destination path move!))
      (icons/tool :delete (str "Delete " path) #(delete! [path])))))

(defn- ask-hide [paths hide!]
  (when (js/confirm (str "Delete " (if (next paths) (str (count paths) " files or folders") (first paths)) " and hide every version?"
                         "\n\nNobody can open it any more, also not from the history, in proposals or through assistants. "
                         "You can show it again. Until then, this Memory can't be cloned with Git."
                         "\n\nThis does not erase it: the server, backups and existing Git clones still have it."))
    (hide! paths)))

(defn- megabytes [size] (str (.toLocaleString (max 1 (js/Math.round (/ size 1048576)))) " MB"))

(defn- erasure
  "What an owner sees below a large file: ask an admin to erase it, or what became of that."
  [{:keys [path revision size large]} scope asked waiting dispatch!]
  (let [{:keys [id status]} asked
        ask! (fn [_]
               (when (js/confirm (str "Ask an admin to erase " path " for good?"
                                      "\n\nIts contents (" (megabytes size) ") are then gone from every version, and from other files with the same content in this Memory. "
                                      "This cannot be undone. The history still says that there was a file with this name."
                                      "\n\nThe admin sees your name, the name and size of the file and the name of the Memory."
                                      "\n\nBackups and what people already downloaded are not reached."))
                 (dispatch! [:act (assoc (select-keys scope [:room :memory :generation]) :op :ask-erasure :path path :revision revision)]))
               nil)]
    (when-not (:state large)
      (el/div {:class "file-toolbar file-erasure" :role "group" :aria-label "Erase for good"}
        (when (= :refused status) (el/span {:role "status"} "An admin decided to keep this file."))
        (if (#{:asked :approved} status)
          (el/span {:role "status"} (if (= :asked status) "An admin was asked to erase this file for good." "This file is being erased."))
          (el/button {:class "desk-action" :disabled (boolean waiting) :on-click ask!} "Erase for good…"))
        (when (= :asked status)
          (el/button {:class "desk-action" :disabled (boolean waiting)
                      :on-click #(dispatch! [:act {:op :decide-erasure :erasure id :decision "withdrawn"}])} "Withdraw"))))))

(defn- hidden-files [hidden locked? show!]
  (when (seq hidden)
    (el/details {:class "hidden-files document-history"}
      (el/summary {} (str "Hidden files (" (count hidden) ")"))
      (el/ul {}
        (mapv (fn [{:keys [path versions by at]}]
                (el/li {:key path}
                  (el/span {} (el/strong {} path)
                    (el/small {} (str versions (if (= 1 versions) " version" " versions") " · hidden" (when by (str " by " by))
                                      " on " (.toLocaleDateString (js/Date. at)))))
                  (el/button {:disabled locked? :class "desk-action" :aria-label (str "Show " path " again") :on-click #(show! path)} "Show again")))
              hidden)))))

(def ^:private empty-document "A Word document with nothing in it, as base64."
  "UEsDBBQAAAAIAAAAIVx5bjPX6AAAAK0BAAATAAAAW0NvbnRlbnRfVHlwZXNdLnhtbH1QyU7DMBD9FWuuKHHggBCK0wPLETiUDxjZk8SqN3nc0v49Tlt6QIXjzFv1+tXeO7GjzDYGBbdtB4KCjsaGScHn+rV5AMEFg0EXAyk4EMNq6NeHRCyqNrCCuZT0KCXrmTxyGxOFiowxeyz1zJNMqDc4kbzrunupYygUSlMWDxj6Zxpx64p42df3qUcmxyCeTsQlSwGm5KzGUnG5C+ZXSnNOaKvyyOHZJr6pBJBXExbk74Cz7r0Ok60h8YG5vKGvLPkVs5Em6q2vyvZ/mys94zhaTRf94pZy1MRcF/euvSAebfjpL49zD99QSwMEFAAAAAgAAAAhXJv9N+qtAAAAKQEAAAsAAABfcmVscy8ucmVsc43POw7CMAwG4KtE3mlaBoRQ0y4IqSsqB7ASN61oHkrCo7cnAwNFDIy2f3+W6/ZpZnanECdnBVRFCYysdGqyWsClP232wGJCq3B2lgQsFKFt6jPNmPJKHCcfWTZsFDCm5A+cRzmSwVg4TzZPBhcMplwGzT3KK2ri27Lc8fBpwNpknRIQOlUB6xdP/9huGCZJRydvhmz6ceIrkWUMmpKAhwuKq3e7yCzwpuarF5sXUEsDBBQAAAAIAAAAIVygX7hr2QAAAFMBAAARAAAAd29yZC9kb2N1bWVudC54bWxNkMFqwzAMhl/F+L4qDd1WQt3eehsMtj2AaytxILaMrc7rnn5Oykgvkj5J/PrR4fTjJ/GNKY8UlNxuGikwGLJjGJT8+jw/7aXIrIPVEwVU8oZZno6H0lkyV4+BRRUIuStKOubYAWTj0Ou8oYihznpKXnPFNEChZGMigzlXfT9B2zQv4PUY5Cx5IXubc4Q5ZjT8nhYePn5FmU9s23ZXHZbO1fp5X2u4L7zpVLtMsfZ395U0Do5XvBAz+ZUn7B+mDrXFpORru2BPxA84XHnB5Rys1uDfM6z/OP4BUEsBAhQDFAAAAAgAAAAhXHluM9foAAAArQEAABMAAAAAAAAAAAAAAIABAAAAAFtDb250ZW50X1R5cGVzXS54bWxQSwECFAMUAAAACAAAACFcm/036q0AAAApAQAACwAAAAAAAAAAAAAAgAEZAQAAX3JlbHMvLnJlbHNQSwECFAMUAAAACAAAACFcoF+4a9kAAABTAQAAEQAAAAAAAAAAAAAAgAHvAQAAd29yZC9kb2N1bWVudC54bWxQSwUGAAAAAAMAAwC5AAAA9wIAAAAA")

(defn- new-file
  "One button for everything that can be written here. A note, text or code gets
   its name while it is written, an Office file is there at once."
  [locked? write! create!]
  (let [choice (fn [label icon make!]
                 (el/button {:role "menuitem" :on-click #(do (.hidePopover (.closest (.-currentTarget %) "[popover]")) (make!) nil)}
                   (icons/icon icon) (el/span {} label)))]
    (el/span {:class "new-file"}
      (el/button {:disabled locked? :aria-haspopup "menu"
                  :on-click (fn [^js e]
                              (let [button (.-currentTarget e) menu (.-nextElementSibling button) at (.getBoundingClientRect button)]
                                (.showPopover menu)
                                (set! (.. menu -style -top) (str (+ 4 (.-bottom at)) "px"))
                                (set! (.. menu -style -left) (str (min (.-left at) (- js/innerWidth (.-offsetWidth menu) 8)) "px")))
                              nil)}
        "New file")
      (el/div {:class "file-kinds" :popover "auto" :role "menu"}
        (choice "Note, text or code" :note write!)
        (choice "Word document" :word #(create! "Document" ".docx" {:base64 empty-document}))
        ;; The first command keeps Sheet1 where it is, so the workbook starts empty.
        (choice "Excel workbook" :sheet #(create! "Workbook" ".xlsx" {:edits [{:sheet "Sheet1" :position 0}]}))))))

(defn- marked-bar [{:keys [paths copies]} scope {:keys [upload! move! delete! hide! mark!]} dispatch!]
  (el/div {:class "file-toolbar marked-files" :role "group" :aria-label "Selected files"}
    (el/span {:role "status"} (str (count paths) " selected"))
    (when upload!
      (el/button {:on-click #(when-let [folder (some-> (js/prompt "Move to which folder? Use / for the top level." "") str/trim
                                                       (str/replace #"(?<=.)/+$" "") not-empty)]
                               (move! (for [p paths :let [to (into-folder (str/replace folder #"^/(?=.)" "") p)] :when (not= p to)] [p to])))}
        "Move"))
    (el/button {:on-click #(doseq [[_ path] copies] (dispatch! [:download (assoc scope :path path)]))} "Download")
    (when upload! (el/button {:on-click #(delete! paths)} "Delete"))
    (when hide! (el/button {:on-click #(ask-hide paths hide!)} "Delete and hide"))
    (el/button {:on-click #(mark! #{} nil)} "Clear")))

(defn- between
  "The files listed from one row to another, as they are shown."
  [^js row anchor]
  (let [shown (into [] (comp (filter #(.-offsetParent %)) (map #(.getAttribute % "data-file")))
                    (array-seq (.querySelectorAll (.closest row "[data-preview-rail]") "[data-file]")))
        [a b] (sort [(.indexOf shown anchor) (.indexOf shown (.getAttribute row "data-file"))])]
    (when-not (neg? a) (subvec shown a (inc b)))))

(defn- file-tree [entries open! selected disabled? scope {:keys [marked anchor mark!] :as changes} dispatch!]
  (letfn [(dragged [path]
            (merge scope {:path path} (bundle (map :path entries) (if (contains? marked path) marked #{path}))))
          (toggle! [path] (mark! ((if (contains? marked path) disj (fnil conj #{})) marked path) path))
          (render [nodes folder]
            (mapv (fn [[label xs]]
                    (let [leaf (some #(when (empty? (next (:parts %))) (:path %)) xs)
                          children (keep #(when (next (:parts %)) (update % :parts next)) xs)]
                      (if leaf
                        (let [ref (assoc scope :path leaf) title (:title (first xs))]
                          (el/div {:key leaf :class "file-row"}
                            (el/button {:draggable "true" :on-dragstart (transfer/drag-start (dragged leaf) #(dispatch! [:ticket %1 %2]))
                                        :on-dragend transfer/end! :data-file leaf :title (if title leaf label) :class (cond (contains? marked leaf) "marked" (= selected leaf) "selected" :else "")
                                        :aria-pressed (when (seq marked) (contains? marked leaf))
                                          :disabled disabled?
                                        :on-click #(cond (or (.-ctrlKey %) (.-metaKey %)) (toggle! leaf)
                                                         (and (.-shiftKey %) anchor)
                                                         (mark! (into (or marked #{}) (between (.-currentTarget %) anchor)) anchor)
                                                         :else (open! leaf))}
                              (icons/file leaf) (el/span {} (or title label)))
                            (el/span {:class "file-tools"}
                              (arrange-tools leaf changes)
                              (icons/tool :download (str "Download " leaf) #(dispatch! [:download ref])))))
                        (let [dir (str folder label)
                              drop (listing-drop dir scope changes)]
                          (el/details {:key label :open true :on-dragover (:on-dragover drop)
                                       :on-dragleave (:on-dragleave drop) :on-drop (:on-drop drop)}
                            (el/summary {:draggable "true" :title dir
                                         :class (when (contains? marked dir) "marked")
                                         :on-click #(when (or (.-ctrlKey %) (.-metaKey %)) (.preventDefault %) (toggle! dir))
                                         :on-dragstart (transfer/drag-start (assoc (dragged dir) :folder? true) nil)
                                         :on-dragend transfer/end!}
                              (el/span {} label) (arrange-tools dir changes))
                            (el/div {:class "file-tree"} (render children (str dir "/"))))))))
                  ;; Folders first, then names regardless of case.
                  (sort-by (fn [[label xs]] [(boolean (some #(empty? (next (:parts %))) xs)) (str/lower-case label) label])
                           (group-by (comp first :parts) nodes))))]
    (el/div {:class "file-tree" :data-preview-rail "files"
             :on-keydown #(when (seq marked)
                            (case (.-key %) "Escape" (mark! #{} nil) "Delete" ((:delete! changes) (:paths (bundle nil marked))) nil))}
      (render (mapv #(assoc % :parts (str/split (:path %) #"/")) entries) "")
      ;; Below the list, so that no row moves away under the pointer.
      (when (seq marked) (marked-bar (bundle (map :path entries) marked) scope changes dispatch!)))))

(defn- record-preview [{:keys [editor pane files]} dispatch! target reference message]
  (let [selection (assoc reference :message message)
        selected? (= selection (:record-preview editor))
        show! #(dispatch! [:editor pane (assoc editor :picker nil :record-preview (when-not selected? selection))])
        domain (get-in files [:document :domain])
        visit! #(dispatch! [:follow target {:path % :revision (:revision reference)}])]
    (el/div {:class "inline-record"}
      (el/button {:class "thread-action" :data-peek (pr-str (assoc reference :room (layout/room target))) :aria-expanded (boolean selected?) :on-click show!}
        (if selected? "Hide record" "Preview record"))
      (when selected?
        (cond
          (nil? files) (el/span {:role "status"} "Loading revision…")
          (:record domain)
          (el/div {:class "collection"}
            (el/div {:class "file-toolbar"}
              (el/strong {} (get-in domain [:record :title]))
              (el/button {:on-click #(visit! (:path reference))} "Open revision"))
            (collections/summary-card domain visit!))
          :else (el/span {:role "status"} "Record unavailable"))))))

(def ^:private memory-link #"simmis:memory/([a-z0-9-]{1,64})/([0-9]+)/([0-9a-f-]{36})/([^\s]+)")

(defn- admitted [room id gen]
  (some #(when (and (= id (:id %)) (= gen (str (:generation %)))) %) (:memories room)))

(defn message-body [room text]
  ;; An attachment on a line of its own has a corresponding card.
  (if (str/includes? text "simmis:memory/")
    (->> (str/split-lines text)
         (remove (fn [line]
                       (when-let [[_ id gen _ path] (re-matches memory-link line)]
                         (and (admitted room id gen)
                              (try (js/decodeURIComponent path) (catch :default _ nil))))))
         (str/join "\n"))
    text))

(defn citation [state room message text dispatch!]
  ;; Resolve each reference only through an admitted attachment.
  (into []
        (keep (fn [[token id gen revision encoded]]
                (let [attachment (admitted room id gen)
                      path (try (js/decodeURIComponent encoded) (catch :default _ nil))]
                  (when (and attachment path)
                    (if (re-matches #"Entities/[0-9a-f-]{36}\.md" path)
                      (el/div {:key token}
                        (record-preview state dispatch! (layout/attachment (:id room) attachment)
                                        {:memory id :generation (:generation attachment)
                                         :path path :revision revision} message))
                      (let [ref {:room (:id room) :memory id :generation (:generation attachment)
                                 :revision revision :path path}]
                        (el/span {:key token :class "file-attachment"}
                          (icons/icon :attach)
                          (el/button {:class "thread-action"
                                :data-peek (pr-str ref)
                                :on-pointerenter #(dispatch! [:related :hover [id path]])
                                :on-pointerleave #(dispatch! [:related :hover nil])
                                :on-focus #(dispatch! [:related :focus [id path]])
                                :on-blur #(dispatch! [:related :focus nil])
                                :on-click #(dispatch! [:follow (layout/attachment (:id room) attachment)
                                                       {:path path :revision revision}])}
                          (str "Open revision · " path))
                          (icons/tool :download (str "Download " path) #(dispatch! [:download ref]))
                          (when (= :audio (media/kind path)) (media/player ref dispatch!))
                          (when (= :image (media/kind path))
                            (media/picture ref nil token dispatch! #(dispatch! [:follow (layout/attachment (:id room) attachment) {:path path :revision revision}]))))))))))
        (distinct (re-seq memory-link text))))

(defn references [{:keys [pane files editor directory]} dispatch!]
  (when-let [document (:document files)]
    (el/div {:class "memory-links" :data-memory-scope (pr-str (merge (session/file-request directory pane) (select-keys editor [:revision])))}
      (el/strong {} "Backlinks")
      (if (seq (:backlinks files))
        (mapv (fn [path]
                (el/button {:key path :data-file path
                            :on-click #(dispatch! [:follow pane (assoc (select-keys editor [:revision]) :path path)])}
                  path)) (:backlinks files))
        (el/span {} "No indexed backlinks"))
      (when (seq (:incoming document))
        (el/strong {} "Related through properties"))
      (mapv (fn [{:keys [field path]}]
              (el/button {:key (str field "/" path) :data-file path
                          :on-click #(dispatch! [:follow pane (assoc (select-keys editor [:revision]) :path path)])}
                (str field " · " path))) (:incoming document))
      (el/strong {} "Revision")
      (el/code {} (:revision document)))))

(defn- revision-history [history locked? visit!]
  (when (seq history)
    (el/details {:class "document-history"}
      (el/summary {} "Revision history")
      (el/div {:class "file-tree"}
        (mapv (fn [{:keys [revision message]}]
                (el/button {:key revision :disabled locked? :title revision
                            :on-click (fn [e]
                                        (set! (.-open (.closest (.-currentTarget e) "details")) false)
                                        (visit! revision))}
                  (str (subs revision 0 7) " · " message))) history)))))

(defn- title-line [document]
  (when (and (:text document)
             (= "markdown" (source/language (:path document))))
    (re-find #"^# [^\r\n]+(?:\r?\n|$)" (subs (:text document) (or (:body-from document) 0)))))

(defn- named-files [paths]
  (let [n (count paths)]
    (str (str/join ", " (take 3 paths)) (when (< 3 n) (str " and " (- n 3) " more")))))

(defn- draft-band
  "Says that a page is in a draft or an open proposal, and what follows from that."
  [{:keys [pane files waiting]} row dispatch! {:keys [keep! take-out!]}]
  (let [id (layout/draft pane)
        path (:path (layout/resource pane))
        {:keys [title status mine? decide?]} row
        draft? (= :draft status)
        kind (if draft? "draft" "proposal")
        {:keys [conflicts steps error]} files
        here (cond-> {:proposal nil} path (assoc :path path))]
    (el/div {:class "draft-band" :role "note" :aria-label (if (= "new" id) "New draft" (str "In a " kind))}
      (el/div {:class "file-toolbar"}
        (cond
          (= "new" id) (el/span {} (el/strong {} "New draft") " It begins with the first thing that you save. The Memory stays as it is.")
          (nil? row) (el/span {} (el/strong {} "This proposal is not available any more."))
          (not (session/pending? row)) (el/span {} (el/strong {} title) (str " This was " (name status) ". Its files cannot be changed here any more."))
          :else
          (el/span {} (el/strong {} (str (if draft? "Draft" "Proposal") " · " title))
            (if (or mine? decide?)
              " You see the files as they are with it. What you save goes into it, and the Memory stays as it is."
              " You see the files as they are with it. What you save becomes a draft of your own that builds on it.")))
        (when row
          (jump dispatch! (reviews/destination row) (cond (and draft? (or mine? decide?)) "Compare or propose" (= :open status) "Review" :else "Compare")))
        (el/button {:on-click #(dispatch! [:layout :open (layout/address pane here)])} "Back to the Memory"))
      (when (and error (not= :preparing error))
        (el/p {:role "alert"} (str "It does not fit the Memory as it is now" (when-let [at (:problem files)] (str ", because of " at))
                                   ". Its own page says what is wrong.")))
      (when (seq conflicts)
        (el/div {:class "file-toolbar draft-conflicts" :role "alert"}
          (el/span {} (str "The Memory changed the same " (if (next conflicts) "places in " "place in ") (named-files conflicts)
                           ". You see what this " kind " says. Change it here if both should count, and then keep it."))
          (mapv (fn [path]
                  (el/button {:key path :on-click #(dispatch! [:layout :alongside (layout/address pane {:proposal nil :path path})])}
                    (str "Show the Memory's " (filename path))))
                (take 3 conflicts))
          (when keep!
            (el/button {:disabled (boolean waiting) :on-click keep!} (str "Keep what the " kind " says")))))
      (mapv (fn [{:keys [says problem revision]}]
              (el/div {:key revision :class "file-toolbar draft-conflicts" :role "alert"}
                (el/span {} (str "“" says "” does not fit the Memory any more. " problem))
                (when take-out!
                  (el/button {:disabled (boolean waiting) :on-click #(take-out! revision)} "Take it out"))))
            steps))))

(defn view [{:keys [pane directory files editor waiting actions] :as state} dispatch!]
  (let [{:keys [path] editing :draft} editor
        {:keys [revision document history error]} files
        location (select-keys (layout/resource pane) [:block :fragment])
        anchor (:block location)
        offset (get-in document [:fragments (:fragment location)])
        path (if anchor (or (:path document) path) path)
        paths (set (map :path (:files files)))
        selected (:revision editor)
        memory (:memory (session/file-request directory pane))
        proposals (filterv #(= memory (:memory %)) (:proposals state))
        in-draft (layout/draft pane)
        drafting? (session/drafting? state pane)
        shown-in (session/draft-row state pane)
        readonly? (or selected (not (session/writable? state pane))
                      (not (some #{"simmis_save-file"} actions)))
        executable? (and (not readonly?) (not drafting?) (not (layout/document pane))
                         (some #{"simmis_evaluate"} actions) (not (scene/part? path)))
        select! #(dispatch! [:editor pane %])
        addressed? (:path (layout/resource pane))
        visit! #(dispatch! [:follow pane %])
        latest! #(cond addressed? (visit! (assoc location :path path))
                       (layout/resource pane) (dispatch! [:layout :open (layout/listing pane)])
                       :else (select! {}))
        open! #(if (:room %)
                 (dispatch! [:follow (layout/pane :room (:room %)) (:resource %)])
                 (visit! (merge (select-keys editor [:revision]) (if (map? %) % {:path %}))))
        wiki {:paths paths :destinations (:destinations document) :rooms (set (map :id directory)) :open! open!
              :picture (fn [dest label k]
                         (when-let [path (let [path (if (string? dest) dest (:path dest))] (when (and path (= :image (media/kind path))) path))]
                           (media/picture (assoc (session/file-request directory pane) :path path :revision revision) label k dispatch! #(open! path))))}
        edit! #(select! (assoc editor :draft %))
        save! (fn [data]
                (dispatch! [:act (merge (session/file-request directory pane)
                                       (select-keys data [:path :text :basis])
                                       (cond-> {:op :save-file} (:region data) (assoc :inline true))) pane]))
        write! #(dispatch! [:act (merge (session/file-request directory pane) %) pane])
        md? (= "markdown" (source/language path))
        ;; The text of a page can also go to a draft that there is already.
        draftable? (and (not selected) (not in-draft) path (some #{"simmis_save-draft"} actions)
                        (not (or (:domain document) (re-find #"^(Entities|Collections|Schema)/" path))))
        ;; Who may not change this Memory chooses the draft for a text.
        suggest? (and draftable? drafting?)
        direct? (not (or readonly? suggest?))
        state (cond-> state
                draftable?
                (assoc :save-in-draft
                       (fn [draft]
                         (reviews/save-in-draft (filter #(and (:mine? %) (= :draft (:status %))) proposals) waiting
                                                #(dispatch! [:act (cond-> (merge (dissoc (session/file-request directory pane) :proposal)
                                                                                  (select-keys draft [:path :basis :text]) {:op :save-draft})
                                                                    % (assoc :proposal %)) pane])))))
        ;; Other text files need no editing mode. Only unsaved text is a draft.
        code (when (and addressed? path (not (or md? readonly?)))
               (if document
                 (when (and (:text document) (not (some document [:binary :office :domain])))
                   (session/code-draft editor document revision))
                 (when (:code? editing) editing)))
        ;; A note is read and edited in the same place.
        note? (and md? path (not readonly?) (not (:new? editing))
                   (if document
                     (and (:text document) (not (some document [:binary :office :domain])))
                     (:note? editing)))
        note (when note? (session/note-draft editor document revision))
        draft (cond code (when (session/changed? code) code)
                    note? (when (session/changed? note) note)
                    :else editing)
        stale? (and draft (not= revision (:basis draft)))
        locked? (boolean (or draft waiting (:action editor) (:refreshing? files) (:entity editor) (:sheet editor)))
        ;; Unsaved text is shown as it would be, so that one can try it first.
        scene? (and (scene/scene? path) (:text document) (not (:source? editor)))
        displayed (or (:preview (or note draft)) document)
        heading (when addressed? (title-line displayed))
        body-start (+ (or (:body-from displayed) 0) (count heading))
        state (assoc state :jump (cond anchor {:id anchor :token anchor} offset {:offset offset :token (:fragment location)})
                     :selection (:block editor)
                     :select-block! (when (and (not locked?) (not readonly?) (session/block-selection-ready? note revision))
                                      (fn [section]
                                        ;; Sections belong to the text the edit began with.
                                        (let [{:keys [end original]} (:region note)
                                              shift #(cond-> % (and end (>= % end))
                                                       (+ (- (count (:text note)) (count (:text original)))))]
                                          (select! (assoc editor :block (-> section (update :from shift) (update :to shift)
                                                                            (assoc :basis revision)))))
                                        (when-not (:context? state) (dispatch! [:layout :context pane])))))
        begin! (fn [inline? & [offset region]]
                 (edit! {:id (random-uuid) :path path :text (:text document) :saved (:text document)
                         :basis revision :inline? inline? :region region :note? (boolean note?)
                         :selection (when offset {:anchor offset :head offset})}))
        keep! (when (and in-draft (not readonly?) (not (session/changed? draft)))
                #(dispatch! [:arrange (assoc (session/file-request directory pane) :op :arrange-files :kind "keep" :basis revision)
                             pane (when addressed? {:path path})]))
        take-out! (when (and in-draft (not readonly?) (not (session/changed? draft)))
                    #(dispatch! [:arrange (assoc (session/file-request directory pane) :op :arrange-files :kind "undo" :revision % :basis revision)
                                 pane (when addressed? {:path path})]))
        ready? (and revision (or (not path) (= path (:path document)))
                    (or (not selected) (= selected revision)))]
    (let [edit-body
          (fn [{:keys [id inline? new? text region preview selection] :as draft} store!]
            (let [cell (:cell region)
                  state (assoc-in state [:editor :draft] draft)
                  props {:id [(layout/route pane) id (:start region)]
                         :path (if cell "cell.clj" (:path draft))
                         :inline? (and (not cell) (= "markdown" (source/language (:path draft))) inline?) :selection selection
                         :wiki wiki :links (or (:completions files) (mapv :path (:files files)))
                         :read-only? (or readonly? (and new? waiting))
                         :label (if cell "Edit Clojure cell" "Markdown source") :auto-focus? (not new?)}
                  render! (fn [prefix suffix evaluate!]
                            (let [whole #(str prefix % suffix)]
                              (source/view
                               (assoc props
                                      :on-evaluate evaluate!
                                      :on-save (when store! (comp store! whole))
                                      :value (subs text (count prefix) (- (count text) (count suffix)))
                                      :on-change (fn [v selection]
                                                   (edit! (assoc draft :selection selection :preview-error false
                                                                 :text (whole v))))))))]
              (cond
                preview
                (notebook/page state dispatch! wiki body-start
                               (cond-> preview (not executable?) (dissoc :units))
                               (when-not readonly?
                                 (fn [inline? caret & [region]]
                                   (edit! (-> draft (dissoc :preview)
                                              (assoc :inline? inline? :region region
                                                     :selection {:anchor caret :head caret})))))
                               {:executable? executable?})
                region
                (let [{:keys [original start end body-start]} region]
                  (notebook/page state dispatch! wiki body-start original
                                 (when-not readonly?
                                   (fn [inline? caret & [next-region]]
                                     (edit! (-> (notebook/switch-region draft inline? caret next-region)
                                                (notebook/rebase-region document)))))
                                 {:at start :cell cell :executable? executable?
                                  :editor (fn [evaluate!]
                                            (render! (subs (:text original) 0 start)
                                                     (subs (:text original) end) evaluate!))}))
                :else (render! "" "" nil))))
          properties
          (fn []
            (el/div {:class "document-properties"}
              (collections/page-types document editor select! open! write! (boolean (or readonly? (not md?)))
                                      (boolean (or waiting (session/changed? (:draft editor)))) (:refreshing? files))
              (when-not (or readonly? (:entity editor))
                (page-actions/bar document editor select! open! write! (boolean (or waiting (:refreshing? files) (session/changed? (:draft editor))))))))
          store-note! (fn [text]
                        (when-not (or waiting (session/moved? note document) (= text (:saved note)))
                          (let [next (assoc note :text text :was (:text document))]
                            (edit! next)
                            (save! next))))
          source? (and note (not (:inline? note)))
          scope (session/file-request directory pane)
          arrangeable? (and (some #{"simmis_arrange-files"} actions) (not (:domain document))
                            ;; Unsaved text belongs to the file it was typed in.
                            (not (session/changed? note)))
          batch (fn [folder] {:basis revision :folder folder :paths paths :target scope})
          upload! (when (and ready? (not readonly?) (not addressed?) (not locked?))
                    (fn [folder local] (dispatch! [:upload pane (assoc (batch folder) :files local)])))
          copy! (fn [folder ref] (dispatch! [:copy pane ref (batch folder)]))
          arrange! (fn [then kind files]
                     (dispatch! [:arrange (assoc scope :op :arrange-files :kind kind :basis revision :files files) pane then]))
          ;; Only an owner is told what is hidden. An earlier version can be hidden too.
          hide! (when (and arrangeable? (:hidden files) (not locked?))
                  (fn [then paths] (dispatch! [:arrange (assoc scope :op :arrange-files :kind "hide" :basis (or (:head files) revision)
                                                               :files (mapv #(hash-map :path %) paths)) pane then])))
          show! (fn [path] (dispatch! [:arrange (assoc scope :op :arrange-files :kind "show" :basis (or (:head files) revision) :files [{:path path}]) pane nil]))
          changes {:hide! (when hide! #(hide! nil %)) :upload! upload! :copy! copy!
                   :move! (fn [pairs] (when (seq pairs) (arrange! nil "move" (mapv (fn [[from to]] {:path from :destination to}) pairs))))
                   :delete! (fn [paths] (when upload! (arrange! nil "delete" (mapv #(hash-map :path %) paths))))
                   ;; What was selected may be gone by now.
                   :marked (into #{} (filter (fn [p] (some #(or (= p %) (str/starts-with? % (str p "/"))) paths))) (:marked editor))
                   :anchor (:mark-anchor editor)
                   :mark! #(select! (assoc editor :marked %1 :mark-anchor %2))}
          drop (listing-drop "/" scope changes)]
    (el/div {:on-dragover (:on-dragover drop) :on-dragleave (:on-dragleave drop) :on-drop (:on-drop drop)
             :class (str "file-browser" (when addressed? " open-document") (when in-draft " in-draft"))
             :data-memory-scope (pr-str (merge (session/file-request directory pane) (select-keys editor [:revision])))
             :data-wiki-scope (when (:inline? (or note draft)) (pr-str (dissoc wiki :open! :picture)))}
      (when in-draft (draft-band state shown-in dispatch! {:keep! keep! :take-out! take-out!}))
      (el/div {:class (if addressed? "file-toolbar document-heading" "file-toolbar")}
        (when addressed?
          (el/div {:class "document-title" :title path}
            (if heading (markdown/view heading wiki)
                (el/h1 {} (or (get-in document [:domain :record :title])
                              (collections/file-label path))))))
        (when (and (scene/scene? path) (:text document))
          (let [mode (fn [source? label] (el/button {:key label :aria-pressed (str (= source? (boolean (:source? editor))))
                                                     :on-click #(select! (if source? (assoc editor :source? true) (dissoc editor :source?)))} label))]
            (el/div {:class "page-mode" :role "group" :aria-label "Show"} (mode false "Scene") (mode true "Source"))))
        (if addressed?
          (el/button {:on-click #(dispatch! [:layout :open (layout/listing pane)])} "All files")
          (el/strong {} "Files"))
        (when addressed?
          (preview/control :settings "Memory settings" "See which rooms use this Memory and manage its attachments." #(dispatch! [:layout :open (layout/settings-tab pane)])))
        (when addressed? (el/span {:class "branch-divider"} "/"))
        (when revision
          (el/details {:class "proposal-menu"}
            (el/summary {:title revision} (cond selected "Historical revision"
                                                in-draft (if (contains? #{nil :draft} (:status shown-in)) "Draft" "Proposal")
                                                :else "Branch · main"))
            (el/div {:class "proposal-popover"}
              (el/strong {} "Branches & proposals")
              (el/span {} (str "main · " (if selected "latest" (subs revision 0 (min 7 (count revision))))))
              (when-not in-draft (reviews/ancestry-link dispatch! (session/file-request directory pane)))
              (when selected
                (el/button {:disabled locked? :on-click latest!}
                  "Open main"))
              (when in-draft
                (el/button {:disabled locked? :on-click #(dispatch! [:layout :open (layout/address pane (cond-> {:proposal nil} addressed? (assoc :path path)))])}
                  "Open main"))
              (when (and (not selected) (not= "new" in-draft) (contains? #{"write" "propose"} (session/permission directory pane)))
                (el/button {:disabled locked? :on-click #(dispatch! [:layout :open (layout/address pane (cond-> {:proposal "new"} addressed? (assoc :path path)))])}
                  "Start a draft"))
              (reviews/listing proposals dispatch! false pane))))
        (when (and addressed? document (not draft))
          (icons/tool :download "Download file"
                      #(dispatch! [:download (assoc (session/file-request directory pane)
                                                    :path path :revision revision)])))
        (when-not in-draft
          (revision-history history locked? (if addressed?
                                              #(visit! (assoc location :revision % :path path))
                                              #(visit! {:revision %}))))
        (when (and (:source? editor) (not draft) (not (scene/scene? path)))
          (el/button {:on-click #(select! (dissoc editor :source?))} "Back to note"))
        (when (and (:record-source document) (not (:source? editor)) (not (:entity editor)))
          (el/button {:on-click #(select! (assoc editor :source? true))} "View source"))
        (when (and addressed? document (not draft) (not (:domain document)))
          (el/details {:class "document-actions"}
            (el/summary {:aria-label "Document actions" :title "Document actions"} "•••")
            (el/div {:class "file-tree"
                     :on-click #(set! (.-open (.closest (.-currentTarget %) "details")) false)}
              (when-not (or readonly? code note? (:binary document))
                (el/button {:disabled locked? :on-click #(begin! false)} "Edit file"))
              (when (and md? (not note?) (not (:source? editor)))
                (el/button {:disabled locked? :on-click #(select! (assoc editor :source? true))} "View source"))
              (when (and arrangeable? (not readonly?))
                (el/button {:disabled locked?
                            :on-click #(ask-destination path (fn [[[from to]]] (arrange! {:path to} "move" [{:path from :destination to}])))}
                  "Rename or move"))
              (when (and arrangeable? (not readonly?))
                (el/button {:disabled locked? :on-click #(dispatch! [:arrange (assoc scope :op :arrange-files :kind "delete" :basis revision
                                                                                      :files [{:path path}]) pane :listing])}
                  "Delete file"))
              (when hide!
                (el/button {:on-click #(ask-hide [path] (partial hide! :listing))}
                  (if (and selected (not (paths path))) "Hide all versions" "Delete and hide")))
              (when-not (or in-draft (= "owned" (layout/room pane)))
                (el/button {:disabled locked?
                            :on-click #(dispatch! [:cite (layout/pane :room (layout/room pane))
                                                   (session/reference directory pane path revision)])}
                  "Discuss revision")))))
        (when (and (not addressed?) ready?)
          (when (paths collections/schema-path)
            (el/button {:disabled locked? :on-click #(open! collections/schema-path)} "Types")))
        (when (and ready? (not readonly?) (not addressed?) (not locked?))
          (el/details {:class "property-designer"}
            (el/summary {} "Schemas")
            (when-not (paths collections/schema-path)
              (el/button {:on-click #(write! {:op :install-crm :basis revision :path collections/schema-path})} "Set up CRM"))
            (collections/new-type revision "New type" (fn [_ cmd] (write! cmd)))))
        (when (and (not addressed?) ready? (not readonly?))
          (new-file locked? #(edit! {:path "" :text "" :basis revision :new? true})
                    (fn [title extension content]
                      (let [path (first (remove paths (cons (str title extension) (map #(str title " " % extension) (iterate inc 2)))))]
                        (dispatch! [:act (merge (session/file-request directory pane) content
                                                {:op :save-file :path path :basis revision :create-only true})
                                    ;; A new draft is opened by itself.
                                    pane #(when-not (or (:error %) (not= in-draft (get-in % [:receipt :proposal]))) (visit! {:path path}))])))))
        (when (and (not addressed?) ready? (not readonly?))
          (transfer/upload "Upload file" locked? #(upload! "/" %)))
        (when (or selected error)
          (el/button {:disabled locked? :on-click latest!} "Return to latest"))
        (when (and selected addressed? document (not (:domain document)) (not drafting?) (session/writable? state pane)
                   (some #{"simmis_arrange-files"} actions))
          (el/button {:disabled locked?
                      :on-click #(dispatch! [:arrange (assoc scope :op :arrange-files :kind "restore" :path path :revision selected
                                                             :basis (:head files)) pane {:path path}])}
            "Restore this version")))
      (when (and error (some editor [:as-type :property :after-path]))
        (el/button {:on-click #(select! {})} "Reset property view"))
      (when (and drafting? (not in-draft) (not selected))
        (el/p {:class "team-note"} "You can propose changes to this Memory. What you save begins a draft, and the Memory stays as it is."))
      (when (and error (or (not in-draft) (#{:missing :denied} error))) (el/p {:role "alert"} (str "File unavailable · " (name error))))
      (when (and (not ready?) (contains? #{nil :preparing} error)) (el/p {} "Loading files…"))
      (when (or ready? draft)
        (el/div {:class (cond addressed? "document-pane"
                              (or code note? draft document) "file-panes"
                              :else "file-panes file-listing")}
          (when-not addressed?
            (hidden-files (:hidden files) locked? show!))
          (when-not addressed?
            (file-tree (:files files) open! path locked?
                       (assoc scope :revision revision) changes dispatch!))
          (cond
            ;; In a proposal it runs by itself, as it was saved last.
            (and scene? in-draft)
            (if (and (session/pending? shown-in) (:room scope))
              (scene/view {:path path} (reviews/playtest-target scope in-draft (:version shown-in) (:tip shown-in)) dispatch!)
              (el/p {} "It runs once this draft has begun, in a room with this Memory."))
            scene?
            (let [shown (scene/view (cond-> document code (assoc :text (:text code)))
                                    (assoc (dissoc scope :proposal) :copy (scene/copy-of (:fragment location))) dispatch!)]
              (if code (el/div {:class "file-editor scene-page"} (notebook/code-file state dispatch! code false (when direct? save!) shown)) shown))
            code
            (el/div {:class "file-editor"}
              (when (and document (= :image (media/kind path)))
                (media/view (merge (session/file-request directory pane) (select-keys document [:path :revision])) dispatch!))
              (when document (page-actions/about (:action document)))
              (notebook/code-file state dispatch! code executable? (when direct? save!)))
            note?
            (el/div {:class "file-editor"}
              (notebook/edit-bar
               {:draft note :document document :waiting waiting :save-in-draft (:save-in-draft state)
                :store! (when direct? #(store-note! (:text note)))
                :discard! #(if source?
                             (edit! (assoc note :id (random-uuid) :text (:text document) :saved (:text document) :basis revision))
                             (select! (dissoc editor :draft)))
                :keep! #(edit! (assoc note :saved (:text document) :basis revision))}
               (el/button {:disabled (boolean (and waiting (not note)))
                           :on-click #(cond
                                        (nil? note) (begin! false)
                                        (not source?) (edit! (-> note (assoc :inline? false)
                                                                 (dissoc :region :preview :selection :preview-error)))
                                        draft (dispatch! [:preview-markdown pane note])
                                        :else (select! (dissoc editor :draft)))}
                 (if source? "Back to note" "Markdown")))
              (when (:preview-error note)
                (el/p {:role "alert"} "Unable to render this text. Check the frontmatter and block markers. Your text is still here."))
              (when-not source? (properties))
              (if note
                (edit-body note (when direct? store-note!))
                (when document
                  (notebook/page state dispatch! wiki body-start
                                 (if executable? document (dissoc document :units)) begin!))))
            draft
            (el/div {:class "file-editor"}
              (when (:new? draft)
                (el/input {:value (:path draft) :aria-label "File path" :placeholder "Procedures/Welcome.md"
                           :maxlength 512 :disabled (boolean waiting)
                           :on-input #(edit! (assoc draft :path (.. % -target -value)))}))
              (let [{:keys [inline? text new? saved]} draft
                    markdown? (= "markdown" (source/language (:path draft)))
                    dirty? (not= saved text)
                    invalid? (or stale? waiting readonly? (str/blank? (:path draft))
                                 (and new? (paths (:path draft))))]
                (el/div {:class "document-editor"}
                  (el/div {:class "file-toolbar edit-actions"}
                    (when markdown?
                      (el/button {:on-click #(cond
                                               (or inline? new?)
                                               (edit! (-> draft (update :inline? not)
                                                          (dissoc :region :preview :selection :preview-error)))
                                               (and (not dirty?) (= text (:text document)))
                                               (select! (dissoc editor :draft :source?))
                                               :else (dispatch! [:preview-markdown pane draft]))}
                        (cond inline? "Markdown" new? "Inline" :else "Back to note")))
                    (el/button {:class "draft-save" :disabled (boolean (or invalid? (not dirty?)))
                                :on-click #(save! draft)}
                      (if (or dirty? new?) "Save file" "Saved"))
                    (el/button {:class "draft-end" :disabled (boolean waiting) :on-click #(select! (dissoc editor :draft :source?))}
                      (if dirty? "Discard draft" "Done")))
                  (when (:preview-error draft)
                    (el/p {:role "alert"} "Unable to render this draft. Check the frontmatter and block markers. Your text is still here."))
                  (when stale?
                    (el/p {:role "alert"} "Memory changed. Your draft is preserved."
                      (when (and (not new?) (= (:path draft) (:path document)) (= saved (:text document)))
                        (el/button {:on-click #(edit! (assoc draft :basis revision))} "Continue on latest"))))
                  (when (and new? (paths (:path draft))) (el/p {:role "alert"} "A file already exists at this path."))
                  (edit-body draft (when-not new? #(when-not invalid? (save! (assoc draft :text %))))))))
            (:office document)
            (office/preview document (session/file-request directory pane) pane dispatch!
                            (when-not readonly? write!) locked? (boolean (or waiting (:refreshing? files))) editor select!)

            (get-in document [:large :state])
            (el/p {:role "status"}
              (if (= :erased (get-in document [:large :state]))
                (str "This file was erased for good on " (.toLocaleDateString (js/Date. (get-in document [:large :at]))) ".")
                "Only a pointer to this file is here. Whoever pushed it with Git did not upload the file itself with Git LFS."))
            (and (:large document) (:hidden files))
            (el/div {}
              (if (media/kind path)
                (media/view (merge scope (select-keys document [:path :revision])) dispatch!)
                (el/p {} (str (megabytes (:size document)) " · Download to open this file.")))
              (erasure document scope (some #(when (and (= (:memory scope) (:memory %)) (= (get-in document [:large :oid]) (:oid %))) %) (:erasures state))
                       waiting dispatch!))
            (and (:binary document) (media/kind path))
            (media/view (merge (session/file-request directory pane) (select-keys document [:path :revision])) dispatch!
                        (when (and (not readonly?) (not drafting?) (not locked?) (not (:large document)) (some :narration? directory))
                          #(dispatch! [:write-down pane (assoc (session/file-request directory pane) :path path)])))
            (:legacy document)
            (el/div {:class "file-editor"}
              (el/p {} (str "Read as " (get-in document [:legacy :encoding]) ". Save it as UTF-8 to edit and search it here."))
              (source/view {:id (layout/route pane) :path path :value (get-in document [:legacy :text]) :label "File text" :read-only? true}))
            (:binary document)
            (el/p {} (str (:size document) " bytes · Download to open this file."))
            (:domain document)
            (el/div {:class "file-editor"}
              (if (and (:source? editor) (:record-source document))
                (source/view {:id (layout/route pane) :path path :value (:record-source document)
                              :label "Record Markdown" :read-only? true})
                (el/div {}
                  (when-not (or readonly? (:entity editor))
                    (page-actions/bar document editor select! open! write! (boolean (or waiting (:refreshing? files)))))
                  (collections/view document editor select! open! write! readonly? waiting wiki))))
            document
            (el/div {:class "file-editor"}
              (page-actions/about (:action document))
              (properties)
              (if (:source? editor)
                (source/view {:id (layout/route pane) :path path :value (:text document)
                              :label "Markdown preview" :read-only? true})
                (if md?
                  (notebook/page state dispatch! wiki body-start
                                 (if executable? document (dissoc document :units))
                                 (when-not (or readonly? locked?) begin!))
                  (source/view {:id (layout/route pane) :path path :value (:text document)
                                :label "Source preview" :read-only? true}))))
            (empty? paths) (el/p {} "This Memory has no files yet."))))))))
