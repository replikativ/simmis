(ns is.simm.desktop.memory.library
  "A file editor belongs to one pane and one admitted Memory path."
  (:require [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.ui.icons :as icons]
            [clojure.string :as str]
            [is.simm.desktop.memory.office :as office]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.workspace.preview :as preview]
            [is.simm.desktop.review.pushed :as pushed]
            [is.simm.desktop.review.reviews :as reviews]
            [is.simm.desktop.sync.session :as session]
            [is.simm.desktop.memory.source-editor :as source]
            [is.simm.desktop.memory.forms :as forms]
            [is.simm.desktop.memory.collections :as collections]
            [is.simm.desktop.ui.markdown :as markdown]
            [is.simm.desktop.memory.notebook :as notebook]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- file-tree [entries open! selected disabled? scope upload! dispatch!]
  (letfn [(render [nodes folder]
            (mapv (fn [[label xs]]
                    (let [leaf (some #(when (empty? (next (:parts %))) (:path %)) xs)
                          children (keep #(when (next (:parts %)) (update % :parts next)) xs)]
                      (if leaf
                        (let [ref (assoc scope :path leaf)]
                          (el/div {:key leaf :class "file-row"}
                            (el/button {:draggable "true" :on-dragstart (transfer/drag-start ref)
                                        :on-dragend transfer/end! :data-file leaf :class (if (= selected leaf) "selected" "")
                                          :disabled disabled? :on-click #(open! leaf)} label)
                            (icons/tool :download (str "Download " leaf) #(dispatch! [:download ref]))))
                        (let [dir (str folder label)
                              drop (transfer/drop-target (when upload! #(upload! dir %)) nil)]
                          (el/details {:key label :open true :on-dragover (:on-dragover drop)
                                       :on-dragleave (:on-dragleave drop) :on-drop (:on-drop drop)}
                            (el/summary {} label)
                            (el/div {:class "file-tree"} (render children (str dir "/"))))))))
                  (sort-by first (group-by (comp first :parts) nodes))))]
    (el/div {:class "file-tree" :data-preview-rail "files"}
      (render (mapv #(assoc % :parts (str/split (:path %) #"/")) entries) ""))))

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
  ;; Only standalone, trailing attachment lines have a corresponding card.
  (if (str/includes? text "simmis:memory/")
    (->> (str/split-lines text)
         reverse
         (drop-while (fn [line]
                       (when-let [[_ id gen _ path] (re-matches memory-link line)]
                         (and (admitted room id gen)
                              (try (js/decodeURIComponent path) (catch :default _ nil))))))
         reverse (str/join "\n"))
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
                          (icons/tool :download (str "Download " path) #(dispatch! [:download ref])))))))))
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
  (let [{:keys [path draft]} editor
        {:keys [revision document history error]} files
        location (select-keys (layout/resource pane) [:block :fragment])
        anchor (:block location)
        offset (get-in document [:fragments (:fragment location)])
        path (if anchor (or (:path document) path) path)
        paths (set (map :path (:files files)))
        selected (:revision editor)
        memory (:memory (session/file-request directory pane))
        proposals (filterv #(= memory (:memory %)) (:workspace-reviews state))
        pushed (filterv #(= memory (:memory %)) (:pushed-proposals state))
        readonly? (or selected (not (session/writable? directory pane))
                      (not (some #{"simmis_save-file"} actions)))
        executable? (and (not readonly?) (not (layout/document pane))
                         (some #{"simmis_evaluate"} actions) (not (:form document)))
        select! #(dispatch! [:editor pane %])
        addressed? (:path (layout/resource pane))
        visit! #(dispatch! [:follow pane %])
        latest! #(cond addressed? (visit! (assoc location :path path))
                       (layout/resource pane) (dispatch! [:layout :open (layout/base pane)])
                       :else (select! {}))
        open! #(if (:room %)
                 (dispatch! [:follow (layout/pane :room (:room %)) (:resource %)])
                 (visit! (merge (select-keys editor [:revision]) (if (map? %) % {:path %}))))
        wiki {:paths paths :destinations (:destinations document) :rooms (set (map :id directory)) :open! open!}
        edit! #(select! (assoc editor :draft %))
        save! (fn [data]
                (dispatch! [:act (merge (session/file-request directory pane)
                                       (select-keys data [:path :text :basis])
                                       (cond-> {:op :save-file} (:region data) (assoc :inline true))) pane]))
        write! #(dispatch! [:act (merge (session/file-request directory pane) %) pane])
        stale? (and draft (not= revision (:basis draft)))
        locked? (boolean (or draft waiting (:refreshing? files) (:form-draft editor) (:entity editor)))
        md? (= "markdown" (source/language path))
        suggest? (and md? (not selected)
                      (not (some #(and (= (:id %) (layout/room pane)) (:personal? %)) directory)) (= "propose" (session/permission directory pane))
                      (some #{"simmis_propose-file"} actions)
                      (not (or (:form document) (:domain document)
                               (re-find #"^(Entities|Collections|Schema|Types|Records)/" path))))
        displayed (or (:preview draft) document)
        heading (when addressed? (title-line displayed))
        body-start (+ (or (:body-from displayed) 0) (count heading))
        state (assoc state :jump (cond anchor {:id anchor :token anchor} offset {:offset offset :token (:fragment location)})
                     :selection (:block editor)
                     :select-block! (when-not locked?
                                      (fn [section]
                                        (select! (assoc editor :block (assoc section :basis revision)))
                                        (when-not (:context? state) (dispatch! [:layout :context pane])))))
        begin! (fn [inline? & [offset region]]
                 (edit! {:id (random-uuid) :path path :text (:text document) :saved (:text document)
                         :basis revision :inline? inline? :region region
                         :selection (when offset {:anchor offset :head offset})}))
        ready? (and revision (or (not path) (= path (:path document)))
                    (or (not selected) (= selected revision)))]
    (let [upload! (when (and ready? (not readonly?) (not addressed?) (not locked?))
                    (fn [folder local]
                      (dispatch! [:upload pane {:files local :basis revision :folder folder :paths paths
                                                :target (session/file-request directory pane)}])))
          drop (transfer/drop-target (when upload! #(upload! "/" %)) nil)]
    (el/div {:on-dragover (:on-dragover drop) :on-dragleave (:on-dragleave drop) :on-drop (:on-drop drop)
             :class (if addressed? "file-browser open-document" "file-browser")
             :data-memory-scope (pr-str (merge (session/file-request directory pane) (select-keys editor [:revision])))
             :data-wiki-scope (when (:inline? draft) (pr-str (dissoc wiki :open!)))}
      (el/div {:class (if addressed? "file-toolbar document-heading" "file-toolbar")}
        (when addressed?
          (el/div {:class "document-title" :title path}
            (if heading (markdown/view heading wiki)
                (el/h1 {} (or (get-in document [:domain :record :title])
                              (collections/file-label path))))))
        (if addressed?
          (el/button {:on-click #(dispatch! [:layout :open (layout/base pane)])} "All files")
          (el/strong {} "Files"))
        (when addressed?
          (preview/control :settings "Memory settings" "See which rooms use this Memory and manage its attachments." #(dispatch! [:layout :open (layout/settings-tab pane)])))
        (when addressed? (el/span {:class "branch-divider"} "/"))
        (when revision
          (el/details {:class "proposal-menu"}
            (el/summary {:title revision} (if selected "Historical revision" "Branch · main"))
            (el/div {:class "proposal-popover"}
              (el/strong {} "Branches & workspace proposals")
              (el/span {} (str "main · " (if selected "latest" (subs revision 0 (min 7 (count revision))))))
              (reviews/ancestry-link dispatch! (session/file-request directory pane))
              (when selected
                (el/button {:disabled locked? :on-click latest!}
                  "Open main"))
              (when (seq pushed) (pushed/listing pushed dispatch! false))
              (reviews/listing proposals (:names state) dispatch! false))))
        (when (and addressed? document (not draft))
          (icons/tool :download "Download file"
                      #(dispatch! [:download (assoc (session/file-request directory pane)
                                                    :path path :revision revision)])))
        (revision-history history locked? (if addressed?
                                            #(visit! (assoc location :revision % :path path))
                                            #(visit! {:revision %})))
        (when (and (:source? editor) (not draft))
          (el/button {:on-click #(select! (dissoc editor :source?))} "Back to note"))
        (when (and (:record-source document) (not (:source? editor)) (not (:entity editor)))
          (el/button {:on-click #(select! (assoc editor :source? true))} "View source"))
        (when (and addressed? document (not draft) (not (:domain document)))
          (el/details {:class "document-actions"}
            (el/summary {:aria-label "Document actions" :title "Document actions"} "•••")
            (el/div {:class "file-tree"
                     :on-click #(set! (.-open (.closest (.-currentTarget %) "details")) false)}
              (when-not (or readonly? (:binary document))
                (el/button {:disabled locked? :on-click #(begin! false)} "Edit file"))
              (when suggest?
                (el/button {:disabled locked? :on-click #(begin! false)} "Propose edit"))
              (when (and md? (not (:source? editor)))
                (el/button {:disabled locked? :on-click #(select! (assoc editor :source? true))} "View source"))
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
          (transfer/upload "Upload file" locked? #(upload! "/" %)))
        (when (or selected error)
          (el/button {:disabled locked? :on-click latest!} "Return to latest")))
      (when (and error (some editor [:as-type :property :after-path]))
        (el/button {:on-click #(select! {})} "Reset property view"))
      (when (:submitted-review editor)
        (el/p {:role "status"} "Submitted for review. The published note is unchanged."))
      (when error (el/p {:role "alert"} (str "File unavailable · " (name error))))
      (when (and (not ready?) (not error)) (el/p {} "Loading files…"))
      (when (or ready? draft)
        (el/div {:class (if addressed? "document-pane" "file-panes")}
          (when-not addressed?
            (file-tree (:files files) open! path locked?
                       (assoc (session/file-request directory pane) :revision revision) upload! dispatch!))
          (cond
            draft
            (el/div {:class "file-editor"}
              (when (:new? draft)
                (el/input {:value (:path draft) :aria-label "File path" :placeholder "Procedures/Welcome.md"
                           :maxlength 512 :disabled (boolean waiting)
                           :on-input #(edit! (assoc draft :path (.. % -target -value)))}))
              (let [{:keys [id inline? auto? text new? saved]} draft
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
                    (when-not (or new? suggest?)
                      (el/label {:class "autosave"}
                        (el/input {:type "checkbox" :checked (boolean auto?)
                                   :on-change #(edit! (assoc draft :auto? (.. % -target -checked)))})
                        "Autosave"))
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
                  (let [cell (get-in draft [:region :cell])
                        props {:id [(layout/route pane) id (get-in draft [:region :start])]
                               :path (if cell "cell.clj" (:path draft))
                               :inline? (and (not cell) markdown? inline?) :selection (:selection draft)
                               :wiki wiki :links (or (:completions files) (mapv :path (:files files)))
                               :read-only? (or (and readonly? (not suggest?)) (and new? waiting))
                               :label (if cell "Edit Clojure cell" "Markdown source") :auto-focus? (not new?)}
                        render! (fn [prefix suffix evaluate!]
                                  (source/view
                                   (assoc props
                                          :on-evaluate evaluate!
                                          :value (subs text (count prefix) (- (count text) (count suffix)))
                                          :on-change (fn [v selection]
                                                       (edit! (assoc draft :selection selection :preview-error false
                                                                     :text (str prefix v suffix)))))))]
                    (cond
                      (:preview draft)
                      (notebook/page state dispatch! wiki body-start
                                     (cond-> (:preview draft) (not executable?) (dissoc :units))
                                     (when-not readonly?
                                       (fn [inline? caret & [region]]
                                         (edit! (-> draft (dissoc :preview)
                                                    (assoc :inline? inline? :region region
                                                           :selection {:anchor caret :head caret})))))
                                     {:executable? executable?})
                      (:region draft)
                      (let [{:keys [original start end body-start]} (:region draft)]
                        (notebook/page state dispatch! wiki body-start original
                                       (when-not readonly?
                                         (fn [inline? caret & [next-region]]
                                           (edit! (notebook/switch-region draft inline? caret next-region))))
                                       {:at start :cell cell :executable? executable?
                                        :editor (fn [evaluate!]
                                                  (render! (subs (:text original) 0 start)
                                                           (subs (:text original) end) evaluate!))}))
                      :else (render! "" "" nil))))))
            (:office document)
            (office/preview document (session/file-request directory pane) pane dispatch!
                            (when-not readonly? write!) locked? editor select!)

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
                          #(select! (assoc editor :form-draft %)) open! (layout/route pane))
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
                                    :label "Source preview" :read-only? true})))))
              (when executable?
                (notebook/file-control state dispatch! document)))
            :else (el/p {} (if (seq paths) "Select a file." "This Memory has no files yet.")))))))))
