(ns is.simm.desktop.session
  "Own transient editor state across layout and roster transitions."
  (:require [clojure.string :as str]
            [is.simm.desktop.layout :as panes]))

(defn change-layout
  "Retire editor state only when a pane actually leaves the layout.
   A command and its receipt outlive the editor that issued it."
  [{:keys [layout] :as state} f & args]
  (let [next-layout (apply f layout args)
        retained (set (panes/tabs next-layout))
        removed (remove retained (panes/tabs layout))]
    (reduce (fn [s pane]
              (update s :enquiries
                      (fn [q]
                        (cond-> q
                          (:drafts q) (update :drafts dissoc pane)
                          (:editors q) (update :editors dissoc pane)
                          (:cell-runs q) (update :cell-runs dissoc pane)
                          (:sources q) (update :sources dissoc pane)
                          (:windows q) (update :windows dissoc pane)
                          (= pane (:origin q)) (dissoc :origin)))))
            (assoc state :layout next-layout) removed)))

(def file-writes #{:edit-block :save-file :save-entity :install-crm :extend-crm :save-collection})

(defn interrupted [{:keys [op command room] :as cmd}]
  ;; After sign-out retain only a locator. Recovery must be explicitly requested.
  (cond
    (nil? command) cmd
    (or (= op :adopt-draft) (:adoption cmd)) {:op :execution :command command :room room :adoption true}
    (#{:repl :evaluate :execution} op) {:op :execution :command command :room room}
    (#{:benchmark :benchmark-receipt} op)
    {:op :benchmark-receipt :command command :room "studio"}
    (or (file-writes op) (= :file-receipt op))
    (assoc (select-keys cmd [:room :memory :generation :command]) :op :file-receipt)
    :else {:op (if (#{:create-room :post :recover} op) :recover :receipt)
           :room (if (#{:create-room :create-memory :link-memory} op) "studio" (or room "team"))
           :command command}))

(defn reply-to [pane draft] (or (:reply draft) (panes/thread pane)))

(defn finish-command
  "Only the still-attached origin may consume its submitted text."
  [{:keys [origin drafts] :as q} cmd {:keys [error recorded receipt]} unknown?]
  (if (not= cmd (:waiting q))
    q
    (cond-> (assoc q :issue error :working? false)
      (boolean? recorded) (assoc :recovered (if recorded :recorded :absent))
      (not unknown?) (dissoc :waiting :origin :submitted-editor :submitted-draft)
      (and (nil? error) (= :experiment (:op cmd))) (update :drafts dissoc :parent)
      ;; Only an acknowledgement of this editing session advances its basis.
      (and (nil? error) origin (= :save-file (:op cmd)) (:revision receipt)
           (get-in q [:submitted-editor :draft :id])
           (= (get-in q [:submitted-editor :draft :id]) (get-in q [:editors origin :draft :id])))
      (update-in [:editors origin :draft] assoc :basis (:revision receipt) :saved (:text cmd))
      (and (nil? error) origin (file-writes (:op cmd))
           (not (get-in q [:submitted-editor :draft :id]))
           (or (not (contains? q :submitted-editor))
               (= (:submitted-editor q) (get-in q [:editors origin])))
           (or (get-in q [:editors origin :form-draft])
               (nil? (get-in q [:editors origin :draft]))
               (= (:text cmd) (get-in q [:editors origin :draft :text]))))
      (update :editors dissoc origin)
      (and (nil? error) origin (#{:post :propose :ask-model} (:op cmd))
           (= (:submitted-draft q) (get-in drafts [origin :draft-id])) (= (:text cmd) (get-in drafts [origin :text]))
           (= (:reply cmd) (reply-to origin (get drafts origin))))
      (update :drafts dissoc origin))))

(defn file-request [directory pane]
  (let [room (panes/room pane)
        [_ memory generation] (panes/document pane)
        native (when-not memory (some #(when (= room (:id %)) (first (filter :native? (:memories %)))) directory))]
    (when (and (= :memory (panes/kind pane)) (or memory native))
      (cond-> {:memory (or memory (:id native)) :generation (or generation (:generation native))}
        (not= room "owned") (assoc :room room)))))

(defn reference [directory pane path revision]
  (let [{:keys [memory generation]} (file-request directory pane)]
    (str "simmis:memory/" memory "/" generation "/" revision "/"
         #?(:cljs (js/encodeURIComponent path)
            :clj (java.net.URLEncoder/encode path "UTF-8")))))

(defn autosave-command [{:keys [layout enquiries status]} pane id text]
  (let [{:keys [directory waiting actions]} enquiries
        draft (get-in enquiries [:editors pane :draft])
        request (file-request directory pane)
        result (get-in enquiries [:browsers (panes/route pane)])]
    (when (and (= :online status) (nil? waiting) (some #{"simmis_save-file"} actions)
               (some #{pane} (panes/showing layout)) request
               (= request (select-keys (:request result) (keys request)))
               (:auto? draft) id (= id (:id draft)) (= text (:text draft)) (not= text (:saved draft))
               (= (:path draft) (get-in result [:data :document :path]))
               (= (:basis draft) (get-in result [:data :head])))
      (cond-> (merge request (select-keys draft [:basis :path :text]) {:op :save-file})
        (:region draft) (assoc :inline true)))))

(defn- window-for [q pane]
  (let [resource (panes/resource pane)]
    (merge (get-in q [:windows pane] (select-keys resource [:anchor]))
           (select-keys resource [:thread :execution]))))

(defn- editor-for [q pane]
  (merge (get-in q [:editors pane]) (select-keys (panes/resource pane) [:path :revision])))

(defn rail-key [pane folder] (str "rail:" (panes/route pane) ":" folder))

(defn rail-requests [{:keys [trees directory names]}]
  (into {}
        (for [[pane {:keys [open? focus expanded search pages]}] trees
              :when (and open? (contains? names pane))
              :let [base (file-request directory pane)]
              :when base
              folder (if search [:search] (cons (or focus "/") expanded))]
          [(rail-key pane folder)
           (cond-> (merge base (if search {:search search} {:folder folder}))
             (get pages folder) (assoc :after-path (get pages folder)))])))

(defn change-tree [q pane tree]
  (let [next (assoc-in q [:trees pane] tree)]
    (if (> (count (rail-requests next)) 16)
      (assoc q :issue :close-another-folder)
      (dissoc next :issue))))

(defn- citation-request [q pane]
  (let [room (panes/room pane)
        picker (get-in q [:editors pane :picker])
        attachment (select-keys picker [:memory :generation])]
    (when (and (= :room (panes/kind pane)) (:memory picker)
               (some #(and (= (:memory picker) (:id %)) (= (:generation picker) (:generation %)))
                     (:memories (some #(when (= room (:id %)) %) (:directory q)))))
      (merge {:room room} attachment (select-keys picker [:search :folder :after-path])))))

(defn- file-interest [q pane]
  (or (citation-request q pane)
      (when-let [request (file-request (:directory q) pane)]
        (let [{:keys [entity] :as editor} (editor-for q pane)]
          (cond-> (merge request (select-keys editor [:path :revision :as-type :property :equals :after-path]))
            (:block (panes/resource pane)) (assoc :locate (:block (panes/resource pane)))
            (and (not (:revision editor)) (get-in editor [:block :id])) (assoc :block-id (get-in editor [:block :id]))
            (seq (:roles entity)) (assoc :editing-roles (str/join "," (sort (:roles entity))))
            (seq (:search entity)) (assoc :reference-search (:search entity)))))))

(defn interests [{:keys [layout enquiries]}]
  (let [base (panes/interests layout)
        basic (cond-> base
                (and (:study? base) (:scorecard-id enquiries))
                (assoc :scorecard-id (:scorecard-id enquiries)))]
    (assoc basic
           :rail (rail-requests enquiries)
           :windows (into {} (for [pane (panes/showing layout)
                                   :let [window (window-for enquiries pane)] :when (seq window)]
                               [(panes/route pane) (assoc window :room (panes/room pane))]))
           :browsers (into {} (for [pane (panes/showing layout)
                                    :let [base (file-interest enquiries pane)] :when base]
                                [(panes/route pane) base])))))

(defn- pane-data [q pane]
  (let [kind (panes/kind pane)
        room (or (panes/room pane) "team")
        path (panes/document pane)
        editor (editor-for q pane)
        window (window-for q pane)
        page (get-in q [:pages (panes/route pane)])
        result (get-in q [:browsers (panes/route pane)])]
    (case kind
      :intake (select-keys q [:actions :cases :editing :draft :pending :sending? :error])
      :history (select-keys q [:cases :position :pending])
      (cond-> (select-keys q [:actions :waiting :working? :issue :recovered])
        (panes/room pane) (merge (select-keys q [:names :directory :owned :version])
                                 {:drafts (select-keys (:drafts q) [pane])
                                  :window window
                                  :citation (citation-request q pane)
                                  :source-file (get-in q [:sources pane])
                                  :editor editor
                                  :cell-runs (get-in q [:cell-runs pane])
                                  :files (let [wanted (file-interest q pane)
                                               prior (:request result)
                                               base #(dissoc % :block-id :editing-roles :reference-search)]
                                           (cond
                                             (= prior wanted) (:data result)
                                             ;; A property picker changes only its own options.
                                             ;; Retain the same admitted page while those arrive.
                                             (and (or (:block-id prior) (:block-id wanted))
                                                  (= (base prior) (base wanted)))
                                             (cond-> (assoc (:data result) :refreshing? true)
                                               (not= (:block-id prior) (:block-id wanted)) (dissoc :block-model))))})
        (= :inbox kind) (merge (select-keys q [:cases :pending]))
        (= :campaigns kind) (assoc :study (:study q) :evaluation (:evaluation q) :scorecard-id (:scorecard-id q) :drafts (select-keys (:drafts q) [:parent]))
        (not= :campaigns kind) (assoc :workspace (cond (= room "owned") {:files-only? true :memory (second path)}
                                                       path (get-in q [:documents path])
                                                       (seq window) (when (= (:request page) (assoc window :room room))
                                                                      (:data page))
                                                       :else
                                                       (get-in q [:loaded room])))))))

(defn render-items
  "Keyed Spindel items compare by identity. Keep only visible inputs from
   the preceding frame, never a history of closed or unauthorized panes."
  [previous {:keys [layout enquiries status]}]
  (when (= status :online)
    (let [prior (into {} (map (juxt :key identity)) previous)
          reuse (fn [item] (let [old (prior (:key item))] (if (= old item) old item)))]
      (into []
            (mapcat (fn [[i k]]
                      (cond-> [(reuse {:key (panes/route k) :index i :layout layout
                                       :names (:names enquiries)
                                       :data (assoc (pane-data enquiries k)
                                                    :height (get-in layout [:columns i :height])
                                                    :bottom? (contains? (:bottom layout) k)
                                                    :context? (contains? (:contexts layout) k))})]
                        (< i (count (:cuts layout)))
                        (conj (reuse {:key (str "divider-" i) :index i :cuts (:cuts layout)})))))
            (map-indexed vector (panes/showing layout))))))

(defn direct-assistant
  "Only a single leading address with a body is a direct question. Never
   turn a group mention, a thread reply or a selected route into a new Run."
  [workspace draft replying]
  (when-not (or replying (:route draft))
    (let [text (or (:text draft) "")
          [_ handle body] (re-matches #"^\s*(?:/ask\s+)?(@[A-Za-z][A-Za-z0-9-]*)[,:]?\s+([\s\S]+)" text)]
      (when (and handle (not (str/blank? body))
                 (not (re-find #"(?:^|\s)@[A-Za-z]" body)))
        (some #(when (and (:active %) (= "contextual" (:policy %))
                          (= (:handle %) (str/lower-case handle))) %)
              (:agents workspace))))))
