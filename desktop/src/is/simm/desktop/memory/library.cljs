(ns is.simm.desktop.memory.library
  "A file editor belongs to one pane and one admitted Memory path."
  (:require [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.ui.controls :refer [jump]]
            [is.simm.desktop.ui.icons :as icons]
            [clojure.string :as str]
            [is.simm.desktop.memory.office :as office]
            [is.simm.desktop.memory.media :as media]
            [is.simm.desktop.view.host :as view]
            [is.simm.view.page :as page]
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

(defn- marked-bar [{:keys [paths copies]} scope {:keys [upload! move! delete! mark!]} dispatch!]
  (el/div {:class "file-toolbar marked-files" :role "group" :aria-label "Selected files"}
    (el/span {:role "status"} (str (count paths) " selected"))
    (when upload!
      (el/button {:on-click #(when-let [folder (some-> (js/prompt "Move to which folder? Use / for the top level." "") str/trim
                                                       (str/replace #"(?<=.)/+$" "") not-empty)]
                               (move! (for [p paths :let [to (into-folder (str/replace folder #"^/(?=.)" "") p)] :when (not= p to)] [p to])))}
        "Move"))
    (el/button {:on-click #(doseq [[_ path] copies] (dispatch! [:download (assoc scope :path path)]))} "Download")
    (when upload! (el/button {:on-click #(delete! paths)} "Delete"))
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
                        (let [ref (assoc scope :path leaf)]
                          (el/div {:key leaf :class "file-row"}
                            (el/button {:draggable "true" :on-dragstart (transfer/drag-start (dragged leaf) #(dispatch! [:ticket %1 %2]))
                                        :on-dragend transfer/end! :data-file leaf :title label :class (cond (contains? marked leaf) "marked" (= selected leaf) "selected" :else "")
                                        :aria-pressed (when (seq marked) (contains? marked leaf))
                                          :disabled disabled?
                                        :on-click #(cond (or (.-ctrlKey %) (.-metaKey %)) (toggle! leaf)
                                                         (and (.-shiftKey %) anchor)
                                                         (mark! (into (or marked #{}) (between (.-currentTarget %) anchor)) anchor)
                                                         :else (open! leaf))}
                              (icons/file leaf) (el/span {} label))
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
  (when (and (:text document) (not (:form document))
             (= "markdown" (source/language (:path document))))
    (re-find #"^# [^\r\n]+(?:\r?\n|$)" (subs (:text document) (or (:body-from document) 0)))))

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
        readonly? (or selected (not (session/writable? directory pane))
                      (not (some #{"simmis_save-file"} actions)))
        executable? (and (not readonly?) (not (layout/document pane))
                         (some #{"simmis_evaluate"} actions) (not (:form document)) (not (page/kind path)))
        select! #(dispatch! [:editor pane %])
        addressed? (:path (layout/resource pane))
        visit! #(dispatch! [:follow pane %])
        latest! #(cond addressed? (visit! (assoc location :path path))
                       (layout/resource pane) (dispatch! [:layout :open (layout/base pane)])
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
        suggest-page? (and (page/kind path) (not selected) (= "propose" (session/permission directory pane))
                           (some #{"simmis_propose-file"} actions)
                           (not (some #(and (= (:id %) (layout/room pane)) (:personal? %)) directory)))
        ;; Other text files need no editing mode. Only unsaved text is a draft.
        code (when (and addressed? path (not (or md? (and readonly? (not suggest-page?)))))
               (if document
                 (when (and (:text document) (not (some document [:binary :office :domain :form :table])))
                   (session/code-draft editor document revision))
                 (when (:code? editing) editing)))
        ;; A note is read and edited in the same place.
        note? (and md? path (not readonly?) (not (:new? editing))
                   (if document
                     (and (:text document) (not (some document [:binary :office :domain :form :table])))
                     (:note? editing)))
        note (when note? (session/note-draft editor document revision))
        draft (cond code (when (session/changed? code) code)
                    note? (when (session/changed? note) note)
                    :else editing)
        stale? (and draft (not= revision (:basis draft)))
        locked? (boolean (or draft waiting (:refreshing? files) (:form-draft editor) (:entity editor) (:sheet editor)))
        suggest? (and md? (not selected)
                      (not (some #(and (= (:id %) (layout/room pane)) (:personal? %)) directory)) (= "propose" (session/permission directory pane))
                      (some #{"simmis_propose-file"} actions)
                      (not (or (:form document) (:domain document)
                               (re-find #"^(Entities|Collections|Schema|Types|Records)/" path))))
        ;; A page and what belongs to it. Unsaved text is shown as it would be.
        kind (when addressed? (page/kind path))
        page? (boolean (and kind (:text document)))
        parts (:parts document)
        front (or (page/front parts) path)
        source? (or (= :rules kind) (boolean (:source? editor)))
        plain? (and page? (not source?) (not selected))
        turn! (fn [to source?]
                (let [at (assoc (select-keys editor [:revision]) :path to)]
                  (dispatch! [:page-source (if (= to path) pane (layout/address pane at)) source?])
                  ;; Unsaved text keeps its tab.
                  (when (not= to path) (if draft (visit! at) (dispatch! [:layout :turn pane (layout/address pane at)])))))
        displayed (or (:preview (or note draft)) document)
        heading (when addressed? (title-line displayed))
        body-start (+ (or (:body-from displayed) 0) (count heading))
        state (assoc state :jump (cond anchor {:id anchor :token anchor} offset {:offset offset :token (:fragment location)})
                     :selection (:block editor)
                     :select-block! (when-not locked?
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
                         :read-only? (or (and readonly? (not suggest?)) (and new? waiting))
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
              (when (and (not readonly?) (seq (:types document)))
                (el/details {:class "property-designer"}
                  (el/summary {} "Assign properties")
                  (el/element :select {:aria-label "Page type" :disabled locked?
                                       :on-input (fn [e] (let [v (.. e -target -value)]
                                                            (select! (if (seq v) (assoc editor :as-type v)
                                                                         (dissoc editor :as-type)))))}
                    (el/element :option {:value "" :selected (nil? (:as-type editor))} "Assign a type…")
                    (mapv #(el/element :option {:key % :value % :selected (= % (:as-type editor))} %) (:types document)))))
              (when (and (:table document) (not readonly?) (not locked?))
                (forms/add-property document save!))
              (forms/table document editor select! open! locked?)
              (forms/view document readonly? (boolean waiting) save! (:form-draft editor)
                          #(select! (assoc editor :form-draft %)) open! (layout/route pane))))
          store-note! (fn [text]
                        (when-not (or waiting (session/moved? note document) (= text (:saved note)))
                          (let [next (assoc note :text text :was (:text document))]
                            (edit! next)
                            (save! next))))
          markdown? (and note (not (:inline? note)))
          store-code! (if suggest-page? #(write! (assoc (select-keys % [:path :basis :text]) :op :propose-file)) save!)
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
          changes {:upload! upload! :copy! copy!
                   :move! (fn [pairs] (when (seq pairs) (arrange! nil "move" (mapv (fn [[from to]] {:path from :destination to}) pairs))))
                   :delete! (fn [paths] (when upload! (arrange! nil "delete" (mapv #(hash-map :path %) paths))))
                   ;; What was selected may be gone by now.
                   :marked (into #{} (filter (fn [p] (some #(or (= p %) (str/starts-with? % (str p "/"))) paths))) (:marked editor))
                   :anchor (:mark-anchor editor)
                   :mark! #(select! (assoc editor :marked %1 :mark-anchor %2))}
          drop (listing-drop "/" scope changes)]
    (el/div {:on-dragover (:on-dragover drop) :on-dragleave (:on-dragleave drop) :on-drop (:on-drop drop)
             :class (if addressed? "file-browser open-document" "file-browser")
             :data-memory-scope (pr-str (merge (session/file-request directory pane) (select-keys editor [:revision])))
             :data-wiki-scope (when (:inline? (or note draft)) (pr-str (dissoc wiki :open! :picture)))}
      (el/div {:class (if addressed? "file-toolbar document-heading" "file-toolbar")}
        (when addressed?
          (el/div {:class "document-title" :title path}
            (if heading (markdown/view heading wiki)
                (el/h1 {} (or (get-in document [:domain :record :title])
                              (when page? (page/title front (when (= path front) (or (:text code) (:text document)))))
                              (collections/file-label path))))))
        (when page?
          (let [mode (fn [on? label go!] (el/button {:key label :aria-pressed (str on?) :on-click go!} label))]
            (el/div {:class "page-mode" :role "group" :aria-label "Show"}
              (mode (not source?) "Page" #(turn! front false))
              (mode source? "Source" #(turn! path true)))))
        (when (and page? (not source?) (not selected) (not= "owned" (layout/room pane)))
          (el/button {:title "Tell an agent of the room what should be different"
                      :on-click #(dispatch! [:cite (layout/pane :room (layout/room pane)) (str (session/reference directory pane path revision) "\nWhat should be different: ")])}
            "Ask for a change"))
        (cond
          (not addressed?) (el/strong {} "Files")
          (not plain?) (el/button {:on-click #(dispatch! [:layout :open (layout/base pane)])} "All files"))
        (when (and addressed? (not plain?))
          (preview/control :settings "Memory settings" "See which rooms use this Memory and manage its attachments." #(dispatch! [:layout :open (layout/settings-tab pane)])))
        (when (and addressed? (not plain?)) (el/span {:class "branch-divider"} "/"))
        (when (and revision (not plain?))
          (el/details {:class "proposal-menu"}
            (el/summary {:title revision} (if selected "Historical revision" "Branch · main"))
            (el/div {:class "proposal-popover"}
              (el/strong {} "Branches & proposals")
              (el/span {} (str "main · " (if selected "latest" (subs revision 0 (min 7 (count revision))))))
              (reviews/ancestry-link dispatch! (session/file-request directory pane))
              (when selected
                (el/button {:disabled locked? :on-click latest!}
                  "Open main"))
              (reviews/listing proposals dispatch! false))))
        (when (and addressed? document (not draft) (not plain?))
          (icons/tool :download "Download file"
                      #(dispatch! [:download (assoc (session/file-request directory pane)
                                                    :path path :revision revision)])))
        (when-not plain?
          (revision-history history locked? (if addressed?
                                              #(visit! (assoc location :revision % :path path))
                                              #(visit! {:revision %}))))
        (when (and (:source? editor) (not draft) (not kind))
          (el/button {:on-click #(select! (dissoc editor :source?))} "Back to note"))
        (when (and (:record-source document) (not (:source? editor)) (not (:entity editor)))
          (el/button {:on-click #(select! (assoc editor :source? true))} "View source"))
        (when (and addressed? document (not draft) (not (:domain document)))
          (el/details {:class "document-actions"}
            (el/summary {:aria-label "Document actions" :title "Document actions"} "•••")
            (el/div {:class "file-tree"
                     :on-click #(set! (.-open (.closest (.-currentTarget %) "details")) false)}
              (when plain?
                (el/button {:on-click #(dispatch! [:layout :open (layout/base pane)])} "All files"))
              (when-not (or readonly? code note? (:binary document))
                (el/button {:disabled locked? :on-click #(begin! false)} "Edit file"))
              (when suggest?
                (el/button {:disabled locked? :on-click #(begin! false)} "Propose edit"))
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
              (when-not (= "owned" (layout/room pane))
                (el/button {:disabled locked?
                            :on-click #(dispatch! [:cite (layout/pane :room (layout/room pane))
                                                   (session/reference directory pane path revision)])}
                  "Discuss revision")))))
        (when (and (not addressed?) ready?)
          (if (paths collections/schema-path)
            (el/button {:disabled locked? :on-click #(open! collections/schema-path)} "Contacts & matters")
            nil))
        (when (and ready? (not readonly?) (not addressed?) (not locked?))
          (el/details {:class "property-designer"}
            (el/summary {} "Schemas")
            (when-not (paths collections/schema-path)
              (el/button {:on-click #(write! {:op :install-crm :basis revision :path collections/schema-path})} "Set up CRM"))
            (when-not (paths "Types/matter.md")
              (el/button {:on-click #(edit! (assoc (forms/example) :new? true :basis revision))} "New form template"))
            (forms/new-type paths revision save!)))
        (when (and (not addressed?) ready? (not readonly?))
          (el/button {:disabled locked? :on-click #(edit! {:path "" :text "" :basis revision :new? true})}
                     "New file"))
        (when (and (not addressed?) ready? (not readonly?))
          (el/button {:disabled locked?
                      :on-click (fn [_]
                                  (let [path (first (remove paths (cons "Workbook.xlsx" (map #(str "Workbook " % ".xlsx") (iterate inc 2)))))]
                                    ;; The first command keeps Sheet1 where it is, so the workbook starts empty.
                                    (dispatch! [:act (merge (session/file-request directory pane)
                                                            {:op :save-file :path path :basis revision :create-only true :edits [{:sheet "Sheet1" :position 0}]})
                                                pane #(when-not (:error %) (visit! {:path path}))])))}
                     "New workbook"))
        (when (and (not addressed?) ready? (not readonly?))
          (transfer/upload "Upload file" locked? #(upload! "/" %)))
        (when (or selected error)
          (el/button {:disabled locked? :on-click latest!} "Return to latest"))
        (when (and selected addressed? document (not (:domain document)) (session/writable? directory pane)
                   (some #{"simmis_arrange-files"} actions))
          (el/button {:disabled locked?
                      :on-click #(dispatch! [:arrange (assoc scope :op :arrange-files :kind "restore" :path path :revision selected
                                                             :basis (:head files)) pane {:path path}])}
            "Restore this version")))
      (when (and error (some editor [:as-type :property :after-path]))
        (el/button {:on-click #(select! {})} "Reset property view"))
      (when-let [{:keys [memory proposal]} (:submitted editor)]
        (el/p {:role "status"} "Submitted for review. The published note is unchanged. "
          (jump dispatch! (layout/proposal-tab memory proposal) "Open proposal")))
      (when error (el/p {:role "alert"} (str "File unavailable · " (name error))))
      (when (and (not ready?) (not error)) (el/p {} "Loading files…"))
      (when (and page? source? (next parts))
        (el/div {:class "page-parts" :role "group" :aria-label "Files of this page"}
          (mapv (fn [{p :path k :kind}]
                  (el/button {:key p :title p :aria-pressed (str (= p path)) :on-click #(turn! p true)}
                    (case k :page "Page" :rules "Rules" "3D scene"))) parts)))
      (when (or ready? draft)
        (el/div {:class (cond addressed? "document-pane"
                              (or code note? draft document) "file-panes"
                              :else "file-panes file-listing")}
          (when-not addressed?
            (file-tree (:files files) open! path locked?
                       (assoc scope :revision revision) changes dispatch!))
          (cond
            page?
            (let [page (fn [document preview?] (view/pane document preview? scope pane dispatch!))
                  shown (page (cond-> document code (assoc :text (:text code))) (boolean draft))]
              (el/div {:class (str "file-editor page-file" (when source? " page-source"))}
                (cond
                  (not source?) (if code (notebook/code-file (cond-> state suggest-page? (assoc :store "Propose")) dispatch! code false store-code! shown) shown)
                  code (notebook/code-file (cond-> state suggest-page? (assoc :store "Propose")) dispatch! code false store-code!)
                  :else (source/view {:id (layout/route pane) :path path :value (:text document) :label "Source preview" :read-only? true}))
                (when source?
                  (el/section {:key "beside" :class "page-beside" :aria-label "Preview"}
                    (el/small {} (cond (= :rules kind) "The page as it is saved. New rules start the world anew once you save them."
                                       draft "Preview of your text. It saves no records."
                                       :else "Preview"))
                    (cond (not= :rules kind) shown
                          front (page {:path front} false))))))
            code
            (el/div {:class "file-editor"}
              (when (and document (= :image (media/kind path)))
                (media/view (merge (session/file-request directory pane) (select-keys document [:path :revision])) dispatch!))
              (notebook/code-file state dispatch! code executable? save!))
            note?
            (el/div {:class "file-editor"}
              (notebook/edit-bar
               {:draft note :document document :waiting waiting :store! #(store-note! (:text note))
                :discard! #(if markdown?
                             (edit! (assoc note :id (random-uuid) :text (:text document) :saved (:text document) :basis revision))
                             (select! (dissoc editor :draft)))
                :keep! #(edit! (assoc note :saved (:text document) :basis revision))}
               (el/button {:disabled (boolean (and waiting (not note)))
                           :on-click #(cond
                                        (nil? note) (begin! false)
                                        (not markdown?) (edit! (-> note (assoc :inline? false)
                                                                 (dissoc :region :preview :selection :preview-error)))
                                        draft (dispatch! [:preview-markdown pane note])
                                        :else (select! (dissoc editor :draft)))}
                 (if markdown? "Back to note" "Markdown")))
              (when (:preview-error note)
                (el/p {:role "alert"} "Unable to render this text. Check the frontmatter and block markers. Your text is still here."))
              (when-not markdown? (properties))
              (if note
                (edit-body note store-note!)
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
                    invalid? (or stale? waiting (and readonly? (not suggest?)) (str/blank? (:path draft))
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
                                :on-click #(if suggest?
                                             (write! (assoc (select-keys draft [:path :basis :text]) :op :propose-file))
                                             (save! draft))}
                      (cond suggest? "Submit for review" (and (not dirty?) (not new?)) "Saved" :else "Save file"))
                    (el/button {:class "draft-end" :disabled (boolean waiting) :on-click #(select! (dissoc editor :draft :source?))}
                      (if dirty? "Discard draft" "Done")))
                  (when (:preview-error draft)
                    (el/p {:role "alert"} "Unable to render this draft. Check the frontmatter and block markers. Your text is still here."))
                  (when stale?
                    (el/p {:role "alert"} "Memory changed. Your draft is preserved."
                      (when (and (not new?) (= (:path draft) (:path document)) (= saved (:text document)))
                        (el/button {:on-click #(edit! (assoc draft :basis revision))} "Continue on latest"))))
                  (when (and new? (paths (:path draft))) (el/p {:role "alert"} "A file already exists at this path."))
                  (edit-body draft (when-not (or new? suggest?) #(when-not invalid? (save! (assoc draft :text %))))))))
            (:office document)
            (office/preview document (session/file-request directory pane) pane dispatch!
                            (when-not readonly? write!) locked? (boolean (or waiting (:refreshing? files))) editor select!)

            (and (:binary document) (media/kind path))
            (media/view (merge (session/file-request directory pane) (select-keys document [:path :revision])) dispatch!)
            (:binary document)
            (el/p {} (str (:size document) " bytes · Download to open this file."))
            (:domain document)
            (el/div {:class "file-editor"}
              (if (and (:source? editor) (:record-source document))
                (source/view {:id (layout/route pane) :path path :value (:record-source document)
                              :label "Record Markdown" :read-only? true})
                (collections/view document editor select! open! write! readonly? waiting wiki)))
            document
            (el/div {:class "file-editor"}
              (properties)
              (if (:source? editor)
                (source/view {:id (layout/route pane) :path path :value (:text document)
                              :label "Markdown preview" :read-only? true})
                (if-let [body (get-in document [:form :body])]
                  (markdown/view body wiki)
                  (when-not (:form document)
                    (if md?
                      (notebook/page state dispatch! wiki body-start
                                     (if executable? document (dissoc document :units))
                                     (when-not (or readonly? locked?) begin!))
                      (source/view {:id (layout/route pane) :path path :value (:text document)
                                    :label "Source preview" :read-only? true}))))))
            (empty? paths) (el/p {} "This Memory has no files yet."))))))))
