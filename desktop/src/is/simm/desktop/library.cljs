(ns is.simm.desktop.library
  "A file editor belongs to one pane and one admitted Memory path."
  (:require [clojure.string :as str]
            [is.simm.desktop.layout :as layout]
            [is.simm.desktop.session :as session]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.markdown :as markdown]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- file-tree [entries open! selected disabled?]
  (letfn [(render [nodes]
            (mapv (fn [[label xs]]
                    (let [leaf (some #(when (empty? (next (:parts %))) (:path %)) xs)
                          children (keep #(when (next (:parts %)) (update % :parts next)) xs)]
                      (if leaf
                        (el/button {:key leaf :title leaf :class (if (= selected leaf) "selected" "")
                                    :disabled disabled? :on-click #(open! leaf)} label)
                        (el/details {:key label :open true}
                          (el/summary {} label)
                          (el/div {:class "file-tree"} (render children))))))
                  (sort-by first (group-by (comp first :parts) nodes))))]
    (el/div {:class "file-tree"}
      (render (mapv #(assoc % :parts (str/split (:path %) #"/")) entries)))))

(defn- wiki-target [paths link]
  (let [path (first (str/split link #"#"))]
    (some paths [path (str path ".md")])))

(defn- reference [directory pane path revision]
  (let [{:keys [memory generation]} (session/file-request directory pane)]
    (str "simmis:memory/" memory "/" generation "/" revision "/" (js/encodeURIComponent path))))

(defn citation [room text dispatch!]
  ;; Resolve each reference only through an admitted attachment.
  (into []
        (keep (fn [[token id gen revision encoded]]
                (let [attachment (some #(when (and (= id (:id %)) (= gen (str (:generation %)))) %) (:memories room))
                      path (try (js/decodeURIComponent encoded) (catch :default _ nil))]
                  (when (and attachment path)
                    (el/button {:class "thread-action" :key token
                                :on-click #(dispatch! [:follow (layout/attachment (:id room) attachment)
                                                       {:path path :revision revision}])}
                      (str "Open revision · " path))))))
        (distinct (re-seq #"simmis:memory/([a-z0-9-]{1,64})/([0-9]+)/([0-9a-f-]{36})/([^\s]+)" text))))

(defn references [{:keys [pane files editor]} dispatch!]
  (when-let [document (:document files)]
    (el/div {:class "memory-links"}
      (el/strong {} "Backlinks")
      (if (seq (:backlinks files))
        (mapv (fn [path]
                (el/button {:key path
                            :on-click #(dispatch! [:follow pane (assoc (select-keys editor [:revision]) :path path)])}
                  path)) (:backlinks files))
        (el/span {} "No indexed backlinks"))
      (when (seq (:incoming document))
        (el/strong {} "Related through properties"))
      (mapv (fn [{:keys [field path]}]
              (el/button {:key (str field "/" path)
                          :on-click #(dispatch! [:follow pane (assoc (select-keys editor [:revision]) :path path)])}
                (str field " · " path))) (:incoming document))
      (el/strong {} "Revision")
      (el/code {} (:revision document)))))

(defn- line-ending [text]
  (let [endings (set (re-seq #"\r\n|\r|\n" text))]
    (if (> (count endings) 1) :mixed (or (first endings) "\n"))))

(defn view [{:keys [pane directory files editor waiting actions]} dispatch!]
  (let [{:keys [path draft]} editor
        {:keys [revision document history error]} files
        ending (when (:text document) (line-ending (:text document)))
        paths (set (map :path (:files files)))
        selected (:revision editor)
        readonly? (or selected (and (layout/document pane) (not= "owned" (layout/room pane)))
                      (not (some #{"simmis_save-file"} actions)))
        select! #(dispatch! [:editor pane %])
        addressed? (layout/resource pane)
        visit! #(dispatch! [:follow pane %])
        open! #(visit! (assoc (select-keys editor [:revision]) :path %))
        edit! #(select! (assoc editor :draft %))
        save! (fn [data]
                (dispatch! [:act (merge (session/file-request directory pane)
                                       (select-keys data [:path :text :basis])
                                       {:op :save-file}) pane]))
        write! #(dispatch! [:act (merge (session/file-request directory pane) %) pane])
        stale? (and draft (not= revision (:basis draft)))
        locked? (boolean (or draft waiting (:form-draft editor)))
        ready? (and revision (or (not path) (= path (:path document)))
                    (or (not selected) (= selected revision)))]
    (el/div {:class "file-browser"}
      (el/div {:class "file-toolbar"}
        (if addressed?
          (el/button {:on-click #(dispatch! [:layout :open (layout/base pane)])} "All files")
          (el/strong {} "Files"))
        (when revision (el/span {:title revision} (if selected "Historical revision" "main")))
        (when (and (not addressed?) ready?)
          (if (paths collections/schema-path)
            (el/button {:disabled locked? :on-click #(open! collections/schema-path)} "Contacts & matters")
            (when-not readonly?
              (el/button {:disabled locked? :on-click #(write! {:op :install-crm :basis revision
                                                               :path collections/schema-path})} "Set up CRM"))))
        (when (and (not addressed?) ready? (not readonly?) (not (paths "Types/matter.md")))
          (el/button {:disabled locked? :on-click #(edit! (assoc (forms/example) :new? true :basis revision))}
                     "New form template"))
        (when (and (not addressed?) ready? (not readonly?))
          (el/button {:disabled locked? :on-click #(edit! {:path "" :text "" :basis revision :new? true})}
                     "New file"))
        (when (or selected error)
          (el/button {:disabled locked? :on-click #(if addressed? (visit! {:path path}) (select! {}))} "Return to latest")))
      (when (and ready? (not readonly?) (not addressed?) (not locked?))
        (forms/new-type paths revision save!))
      (when (and error (some editor [:as-type :property :after-path]))
        (el/button {:on-click #(select! {})} "Reset property view"))
      (when error (el/p {:role "alert"} (str "File unavailable · " (name error))))
      (when (and (not ready?) (not error)) (el/p {} "Loading files…"))
      (when (or ready? draft)
        (el/div {:class (if addressed? "document-pane" "file-panes")}
          (el/div {}
            (when-not addressed? (file-tree (:files files) open! path locked?))
            (when (seq history)
              (el/details {:class "file-tree"}
                (el/summary {} "Revision history")
                (mapv (fn [{:keys [revision message]}]
                        (el/button {:key revision :disabled locked? :title revision
                                    :on-click #(if addressed? (visit! {:revision revision :path path})
                                                  (select! {:revision revision}))}
                          (str (subs revision 0 7) " · " message))) history))))
          (cond
            draft
            (el/div {:class "file-editor"}
              (el/element :input {:value (:path draft) :aria-label "File path" :placeholder "Procedures/Welcome.md"
                                  :maxlength 512 :disabled (boolean (or waiting (not (:new? draft))))
                                  :on-input #(edit! (assoc draft :path (.. % -target -value)))})
              (el/element :textarea {:value (:text draft) :aria-label "Markdown source" :rows 12 :maxlength 32768
                                     :disabled (boolean waiting)
                                     :on-input #(edit! (assoc draft :text (str/replace (.. % -target -value) "\n" (or (:ending draft) "\n"))))})
              (when stale? (el/p {:role "alert"} "Memory changed. Copy your draft before reloading."))
              (when (and (:new? draft) (paths (:path draft))) (el/p {} "A file already exists at this path."))
              (el/div {:class "file-toolbar"}
                (el/button {:disabled (boolean (or stale? waiting readonly? (str/blank? (:path draft))
                                                   (and (:new? draft) (paths (:path draft)))))
                            :on-click #(save! draft)} "Save file")
                (el/button {:disabled (boolean waiting) :on-click #(select! (dissoc editor :draft))} "Discard draft")))
            (:domain document)
            (el/div {:class "file-editor"}
              (collections/view document editor select! open! write! readonly? waiting)
              (when (seq (:links document))
                (el/div {:class "file-toolbar"}
                  (mapv (fn [link]
                          (when-let [target (wiki-target paths link)]
                            (el/button {:key link :on-click #(open! target)} link))) (:links document)))))
            document
            (el/div {:class "file-editor"}
              (el/div {:class "file-toolbar"}
                (el/strong {} path)
                (when-not (= "owned" (layout/room pane))
                  (el/button {:disabled locked?
                              :on-click #(dispatch! [:cite (layout/pane :room (layout/room pane))
                                                     (reference directory pane path revision)])}
                             "Discuss revision"))
                (when-not readonly?
                  (if (= :mixed ending)
                    (el/span {} "Mixed line endings · edit exact source through MCP")
                    (el/button {:disabled locked? :on-click #(edit! {:path path :text (:text document) :ending ending :basis revision})} "Edit file"))))
              (when (and (not readonly?) (seq (:types document)))
                (el/div {:class "file-toolbar"}
                  (el/strong {} "Properties")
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
              (el/div {:class "file-toolbar"}
                (el/button {:on-click #(select! (update editor :source? not))}
                  (if (:source? editor) "Close source" "View source")))
              (if (:source? editor)
                (el/pre {} (:text document))
                (if-let [body (get-in document [:form :body])]
                  (markdown/view body)
                  (when-not (:form document) (markdown/view (:text document)))))
              (when (seq (:links document))
                (el/div {:class "file-toolbar"}
                  (el/strong {} "Wiki links")
                  (mapv (fn [link]
                          (if-let [target (wiki-target paths link)]
                            (el/button {:key link :disabled locked? :on-click #(open! target)} link)
                            (el/span {:key link} (str link " · unresolved")))) (:links document)))))
            :else (el/p {} (if (seq paths) "Select a file." "This Memory has no files yet."))))))))
