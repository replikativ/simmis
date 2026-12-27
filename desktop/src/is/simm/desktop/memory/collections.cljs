(ns is.simm.desktop.memory.collections
  "Typed Memory records share editor ownership, commands and fields with files."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.forms :as forms]
            [is.simm.desktop.ui.markdown :as markdown]
            [org.replikativ.spindel.dom.elements :as el]))

(def schema-path "Schema/managed.edn")
(defn file-label [path]
  (if (= path schema-path) "Types" (last (str/split path #"/"))))

(defn- entity-path [id] (str "Entities/" id ".md"))

(defn- type-label [id] (str/capitalize (str/replace id "-" " ")))

(defn- group-label [{:keys [role label]}] (str (type-label role) " · " label))

(defn- applicable [roles selected]
  (set (mapcat :includes (filter #(contains? (set selected) (:id %)) roles))))

(defn edit-record [{:keys [roles fields options files]} draft update! save! cancel! open! blocked?]
  (let [{:keys [id values body basis]} draft
        selected (set (:roles draft))
        effective (applicable roles selected)
        visible (filterv #(effective (:role %)) fields)
        card (filterv (set (map :id visible)) (:card draft))
        set-value! (fn [k v] (update! (assoc-in draft [:values k] v)))
        ;; A page or block has its own text. Only a record is edited as a whole.
        part? (or (:block? draft) (:page? draft))
        known (filterv (set (map :id roles)) (sort selected))
        candidates (str "files-" id)
        path-for #(or (some (fn [x] (when (= % (:id x)) (:path x)))
                            (concat (vals (:references draft)) (mapcat val options)))
                      (entity-path %))
        submit! (fn [e]
                  (.preventDefault e)
                  (let [clean (into {} (for [{:keys [id many]} visible
                                             :let [raw (get values id)
                                                   v (if many (vec (remove str/blank? raw)) raw)]
                                             :when (seq v)] [id v]))
                        removed (remove (set (map :id visible)) (keys values))]
                    (when (or (empty? removed)
                              (js/confirm (str "Remove values for "
                                               (str/join ", " (map group-label (filter #(some #{(:id %)} removed) fields)))
                                               " from this " (cond (:block? draft) "block" (:page? draft) "page" :else "record") "?")))
                      (save! {:op :save-entity :path (or (:path draft) (entity-path id)) :basis basis
                              :text (js/JSON.stringify
                                     (clj->js (cond-> {:roles known :values clean}
                                                (not (:page? draft)) (assoc :body body)
                                                (not part?) (assoc :card card))))}))))]
    (el/form {:class "property-form entity-form" :on-submit submit!}
      (el/strong {} (or (:title draft) "New record"))
      (el/div {:class "role-list"}
        (mapv (fn [{:keys [id label]}]
                (let [explicit (boolean (selected id))
                      implied (and (not explicit) (effective id))]
                  (el/button {:key id :type "button" :aria-pressed explicit
                              :class (cond explicit "chosen" implied "inherited" :else "")
                              :disabled (boolean (or blocked? implied))
                              :on-click #(update! (assoc draft :roles
                                                         (vec ((if explicit disj conj) selected id))))}
                    (str label (when implied " · inherited"))))) roles))
      (when (seq files)
        (el/element :datalist {:id candidates}
          (mapv #(el/element :option {:key % :value %}) files)))
      (when (some #(or (:target %) (= "file" (:kind %))) visible)
        (el/div {:class "file-toolbar"}
          (el/input {:aria-label "Search references" :placeholder "Name of a page or file"
                     :value (or (:query draft) (:search draft) "") :maxlength 100
                     :on-input #(update! (assoc draft :query (.. % -target -value)))
                     :on-keydown (fn [e]
                                   (when (= "Enter" (.-key e))
                                     (.preventDefault e)
                                     (update! (assoc draft :search (str/trim (or (:query draft) ""))))))})
          (el/button {:type "button" :on-click #(update! (assoc draft :search (str/trim (or (:query draft) ""))))}
            "Search references")))
      (mapv (fn [{:keys [kind target] :as f}]
              (forms/property-input
               (cond-> (assoc f :type kind :label (group-label f))
                 target (assoc :targets (get options target [])))
               values blocked? set-value! candidates #(open! (if (= "file" kind) % (path-for %))))) visible)
      (when (some #(> (count (get options (:target %))) 100) visible)
        (el/p {} "Showing the first 100 matching references."))
      (when-not part?
        (el/details {:class "card-choices"}
          (el/summary {} "Chat preview")
          (el/p {} "Select up to 12 properties in display order. An empty selection shows all populated properties. Anyone with access can open the full record.")
          (mapv (fn [{:keys [id] :as field}]
                  (let [order (first (keep-indexed (fn [i k] (when (= id k) (inc i))) card))]
                    (el/label {:key id}
                      (el/input {:type "checkbox" :checked (boolean order)
                                 :disabled (boolean (or blocked? (and (not order) (>= (count card) 12))))
                                 :on-change #(update! (assoc draft :card (if order (filterv (partial not= id) card)
                                                                             (conj card id))))})
                      (str (when order (str order ". ")) (group-label field))))) visible)))
      (when-not part?
        (el/element :textarea {:aria-label "Record notes" :placeholder "Markdown notes and [[wiki links]]"
                            :value body :disabled blocked? :rows 5
                            :on-input #(update! (assoc draft :body (.. % -target -value)))}))
      (el/div {:class "file-toolbar"}
        (el/button {:type "submit" :disabled (boolean (or blocked? (and (empty? known) (not (:page? draft)))))}
          (if part? "Save properties" "Save record"))
        (el/button {:type "button" :on-click cancel!} "Discard changes")))))

(defn- shown
  "A value for `cells`. A file opens like a page."
  [kind x]
  (if (= "file" kind) {:id x :path x :title (last (str/split x #"/"))} (forms/shown kind x)))

(defn- cells [xs open!]
  (mapv (fn [x] (if (map? x)
                  (let [path (or (:path x) (entity-path (:id x)))]
                    (el/button {:key (:id x) :data-file path :on-click #(open! path)} (:title x)))
                  (el/span {:key x} x))) xs))

(defn- line [id label content]
  (el/div {:key id :class "record-field"}
    (el/span {} label)
    (el/div {:class "collection-values"} content)))

(defn value-card [{:keys [title rows]}]
  (el/div {:class "collection-card"}
    (el/strong {} title)
    (mapv (fn [[label value]] (line label label value)) rows)))

(defn summary-card [{:keys [fields record roles]} open!]
  (let [effective (applicable roles (:roles record))
        by-id (into {} (map (juxt :id identity) fields))
        fields (if (seq (:card record)) (keep by-id (:card record)) fields)]
    (el/div {:class "collection-card"}
      (el/div {:class "role-list"}
        (mapv #(el/span {:key %} (type-label %)) (:roles record)))
      (mapv (fn [{:keys [id label target many kind] :as field}]
              (let [raw (get (:values record) id)
                    xs (if many raw [raw])]
                (when (and (seq raw) (not (and (#{"Name" "Title"} label) (= raw (:title record)))))
                  (line id (if (= 1 (count (:roles record))) label (group-label field))
                        (cells (if target
                                 (mapv (fn [x] (or (get-in record [:references x])
                                                  {:id x :title x})) xs)
                                 (mapv (partial shown kind) xs)) open!)))))
            (filterv #(effective (:role %)) fields)))))

(defn record-card [domain open! wiki]
  (el/div {:class "collection-card"}
    (summary-card (update domain :record dissoc :card) open!)
    (markdown/view (get-in domain [:record :body]) wiki)))

(defn- grid [{:keys [roles table]} editor select! open! save! revision writable?]
  (let [{:keys [role columns rows next property equals]} table
        change! #(select! (merge (dissoc editor :after-path :property :equals) %))]
    (el/div {:class "property-table collection-grid"}
      (when (= schema-path (:path editor))
        (el/div {:class "role-list"}
          (mapv (fn [{:keys [id label]}]
                  (el/button {:key id :class (when (= id role) "chosen")
                              :on-click #(change! {:as-type id})} label)) roles)))
      (el/form {:class "file-toolbar"
                :on-submit (fn [e]
                             (.preventDefault e)
                             (let [d (js/FormData. (.-currentTarget e))]
                               (change! {:property (.get d "column") :equals (.get d "value")})))}
        (el/element :select {:aria-label "Collection property" :name "column"}
          (mapv #(el/element :option {:key (:id %) :value (:id %) :selected (= property (:id %))}
                    (group-label %)) columns))
        (el/input {:name "value" :value (or equals "") :aria-label "Match value" :placeholder "Exact value or target ID" :required true})
        (el/button {:type "submit"} "Filter")
        (when (or property (:after-path editor))
          (el/button {:type "button" :on-click #(change! {})} "Reset")))
      (when (seq rows)
        (el/element :table {}
          (el/element :thead {} (el/element :tr {}
            (el/element :th {} "Record")
            (mapv #(el/element :th {:key (:id %)} (group-label %)) columns)))
          (el/element :tbody {}
            (mapv (fn [{:keys [id title path cells]}]
                    (el/element :tr {:key id}
                      (el/element :td {} (el/button {:data-file path :on-click #(open! path)} title))
                      (mapv (fn [f] (el/element :td {:key (:id f)}
                                      (is.simm.desktop.memory.collections/cells
                                       (mapv (partial shown (:kind f)) (get cells (:id f))) open!))) columns))) rows))))
      (when (empty? rows) (el/p {} (str "No matching " role " records.")))
      (when next (el/button {:on-click #(select! (assoc editor :after-path next))} "Next 50"))
      (when writable?
        (el/form {:class "file-toolbar"
                  :on-submit (fn [e]
                               (.preventDefault e)
                               (let [n (.get (js/FormData. (.-currentTarget e)) "title")]
                                 (save! (cond-> {:op :save-collection :basis revision :as-type role
                                                 :path (str "Collections/" n ".edn")}
                                          property (assoc :property property :equals equals)))))}
          (el/input {:name "title" :aria-label "View name" :placeholder "Name this view"
                     :required true :maxlength 80 :pattern "[a-zA-Z0-9][a-zA-Z0-9 _\\-]{0,79}"})
          (el/button {:type "submit"} "Save view"))))))

(def additions
  [["text" "Text"] ["integer" "Whole number"] ["decimal" "Decimal number"] ["date" "Date"]
   ["boolean" "Yes / no"] ["choice" "Choice"] ["ref" "Link to a page"] ["file" "File"] ["type" "Type that builds on this one"]])

(defn- choices [text]
  (vec (distinct (remove str/blank? (map str/trim (str/split (or text "") #","))))))

(defn- slug
  "The key for a name that somebody typed."
  [text]
  (-> (str/lower-case text) (str/replace #"[^a-z0-9]+" "-") (str/replace #"^[^a-z]+|-+$" "")))

(defn new-type [revision label create!]
  (el/form {:key (str "new-type-" revision) :class "file-toolbar"
            :on-submit (fn [e]
                         (.preventDefault e)
                         (let [key (slug (.get (js/FormData. (.-currentTarget e)) "type"))]
                           (when (seq key)
                             (create! key {:op :extend-crm :path schema-path :basis revision :kind "type" :property key}))))}
    (el/input {:key "type" :name "type" :aria-label "Name of the new type" :placeholder "e.g. Tool"
               :required true :maxlength 64})
    (el/button {:key "create" :type "submit"} label)))

(defn- customize [roles role revision chosen choose! save!]
  (let [kind (or chosen "text")]
    (el/details {:key "customize" :class "room-source" :open (some? chosen)}
      (el/summary {} (str "Customize " (type-label role)))
      (el/p {} (case kind
                 "type" (str "The new type has all properties of " (type-label role) " and can add its own.")
                 "choice" "Separate the choices with commas. To add choices to a property, enter its name again."
                 "New properties are optional. Types that build on this one have them too."))
      (el/form {:key revision :class "file-toolbar"
                :on-submit (fn [e]
                             (.preventDefault e)
                             (let [data (js/FormData. (.-currentTarget e))]
                               ;; The section is still open when the next property comes.
                               (choose! kind)
                               (save! (cond-> {:op :extend-crm :path schema-path :basis revision
                                               :as-type role :kind kind :property (slug (.get data "key"))}
                                        (= kind "choice") (assoc :choices (choices (.get data "choices")))
                                        (= kind "ref") (assoc :target (.get data "target"))))))}
        (el/element :select {:key "kind" :aria-label "Kind of property" :name "kind" :on-input #(choose! (.. % -target -value))}
          (mapv (fn [[v label]] (el/element :option {:key v :value v :selected (= v kind)} label)) additions))
        (el/input {:key "key" :name "key" :aria-label "Name of the property or type"
                   :placeholder (if (= kind "type") "e.g. Subscriber" "e.g. Preferred language")
                   :required true :maxlength 64 :pattern ".*[A-Za-z].*"})
        (when (= kind "choice")
          (el/input {:key "choices" :name "choices" :aria-label "Choices" :placeholder "e.g. New, In review, Closed"
                     :required true :maxlength 2000}))
        (when (= kind "ref")
          (el/element :select {:key "target" :name "target" :aria-label "Type of the linked page" :required true}
            (el/element :option {:value ""} "Type of the linked page")
            (mapv (fn [{:keys [id label]}] (el/element :option {:key id :value id} label)) roles)))
        (el/button {:key "add" :type "submit"} (if (= kind "type") "Add type" "Add property"))))))

(defn page-types
  "The types and properties of an ordinary page, above its text."
  [{:keys [typed path revision]} editor select! open! save! readonly? waiting refreshing?]
  (let [{:keys [record roles]} typed
        draft (when (:page? (:entity editor)) (:entity editor))
        stale? (and draft (not= (:basis draft) revision))
        busy? (boolean (or stale? waiting refreshing? readonly?))
        update! #(select! (assoc editor :entity %))]
    (when (and typed (or record (not readonly?)))
      (el/div {:class "collection page-types"}
        (cond
          draft
          (el/div {:class "collection"}
            (when stale? (el/p {:role "alert"} "Memory changed. Discard these changes to see the page as it is now."))
            (edit-record typed draft update! save! #(select! (dissoc editor :entity :addition)) open! busy?)
            (when-not busy?
              (el/details {:key "new-type" :class "room-source" :open (empty? roles)}
                (el/summary {} "New type")
                (el/p {} "A type says what a page is about, and which properties it has.")
                (new-type revision "Create type"
                          (fn [key cmd] (update! (update draft :roles (comp vec distinct conj) key)) (save! cmd)))))
            (when-let [role (when-not busy? (last (filter (set (map :id roles)) (:roles draft))))]
              (customize roles role revision (:addition editor) #(select! (assoc editor :addition %)) save!)))
          ;; The heading of the page need not say what a name property does.
          record (summary-card (update typed :record dissoc :title) open!)
          :else nil)
        (when-not (or draft readonly?)
          (el/button {:disabled busy?
                      :on-click #(update! (assoc (or record {:id path :values {} :roles []})
                                                 :path path :page? true :title "Types and properties" :basis revision))}
            (if record "Edit properties" "Add a type")))))))

(defn view [{:keys [domain revision path]} editor select! open! save! readonly? waiting wiki]
  (let [{:keys [record table]} domain
        draft (:entity editor)
        stale? (and draft (not= (:basis draft) revision))
        update! #(select! (assoc editor :entity %))
        writable? (not (or readonly? waiting))]
    (el/div {:class "collection"}
      (el/div {:class "file-toolbar"}
        (when-not (= path schema-path)
            (el/button {:on-click #(open! schema-path)} "Types"))
        (when (and writable? (not draft))
          (el/button {:on-click #(update! (assoc (or record {:id (str (random-uuid)) :values {}
                                                             :roles [(:role table)] :body ""}) :basis revision))}
            (if record "Edit record" "New record"))))
      (when (and writable? (= schema-path path) (not draft))
        (new-type revision "New type" (fn [_ cmd] (save! cmd))))
      (when (and writable? (= schema-path path) table (not draft))
        (customize (:roles domain) (:role table) revision (:addition editor)
                   #(select! (assoc editor :addition %)) save!))
      (when stale? (el/p {:role "alert"} "Memory changed. Preserve your edits before reloading."))
      (cond draft (edit-record domain draft update! save! #(select! (dissoc editor :entity))
                               open! (boolean (or stale? waiting readonly?)))
            record (record-card domain open! wiki)
            :else (grid domain editor select! open! save! revision writable?)))))
