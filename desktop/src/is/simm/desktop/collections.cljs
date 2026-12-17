(ns is.simm.desktop.collections
  "Typed Memory records share editor ownership, commands and fields with files."
  (:require [clojure.string :as str]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.markdown :as markdown]
            [org.replikativ.spindel.dom.elements :as el]))

(def schema-path "Schema/managed.edn")
(defn- entity-path [id] (str "Entities/" id ".md"))

(defn- group-label [{:keys [role label]}] (str (str/capitalize role) " · " label))

(defn- applicable [roles selected]
  (set (mapcat :includes (filter #(contains? (set selected) (:id %)) roles))))

(defn edit-record [{:keys [roles fields options]} draft update! save! cancel! open! blocked?]
  (let [{:keys [id values body basis]} draft
        selected (set (:roles draft))
        effective (applicable roles selected)
        visible (filterv #(effective (:role %)) fields)
        set-value! (fn [k v] (update! (assoc-in draft [:values k] v)))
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
                                               " from this record?")))
                      (save! {:op :save-entity :path (entity-path id) :basis basis
                              :text (js/JSON.stringify (clj->js {:roles (vec (sort selected))
                                                                :values clean :body body}))}))))]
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
      (when (some :target visible)
        (el/div {:class "file-toolbar"}
          (el/input {:aria-label "Search references" :placeholder "Name or record ID"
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
               values blocked? set-value! nil #(open! (entity-path %)))) visible)
      (when (some #(> (count (get options (:target %))) 100) visible)
        (el/p {} "Showing the first 100 matching references."))
      (when-not (:block? draft)
        (el/element :textarea {:aria-label "Record notes" :placeholder "Markdown notes and [[wiki links]]"
                            :value body :disabled blocked? :rows 5
                            :on-input #(update! (assoc draft :body (.. % -target -value)))}))
      (el/div {:class "file-toolbar"}
        (el/button {:type "submit" :disabled (boolean (or blocked? (empty? selected)))} (if (:block? draft) "Save properties" "Save record"))
        (el/button {:type "button" :on-click cancel!} "Discard changes")))))

(defn- cells [xs open!]
  (mapv (fn [x] (if (map? x)
                  (el/button {:key (:id x) :on-click #(open! (entity-path (:id x)))} (:title x))
                  (el/span {:key x} x))) xs))

(defn record-card [{:keys [fields record roles]} open! wiki]
  (let [effective (applicable roles (:roles record))]
    (el/div {:class "collection-card"}
      (el/div {:class "role-list"}
        (mapv #(el/span {:key %} (str/capitalize %)) (:roles record)))
      (mapv (fn [{:keys [id label target many] :as field}]
              (let [raw (get (:values record) id)
                    xs (if many raw [raw])]
                (when (and (seq raw) (not (and (#{"Name" "Title"} label) (= raw (:title record)))))
                  (el/div {:key id :class "record-field"}
                    (el/span {} (if (= 1 (count (:roles record))) label (group-label field)))
                    (el/div {:class "collection-values"}
                      (cells (if target
                               (mapv (fn [x] (or (get-in record [:references x])
                                                {:id x :title x})) xs) xs) open!))))))
            (filterv #(effective (:role %)) fields))
      (markdown/view (:body record) wiki))))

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
            (mapv (fn [{:keys [id title cells] :as row}]
                    (el/element :tr {:key id}
                      (el/element :td {} (el/button {:title id :on-click #(open! (entity-path id))} title))
                      (mapv (fn [f] (el/element :td {:key (:id f)}
                                      (is.simm.desktop.collections/cells (get cells (:id f)) open!))) columns))) rows))))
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

(defn- customize [roles role revision save!]
  (el/details {:class "room-source"}
    (el/summary {} (str "Customize " (str/capitalize role)))
    (el/p {} "Derived roles inherit this role’s properties. New properties are optional and apply to all descendants.")
    (el/form {:class "file-toolbar"
              :on-submit (fn [e]
                           (.preventDefault e)
                           (let [data (js/FormData. (.-currentTarget e))
                                 kind (.get data "kind")]
                             (save! (cond-> {:op :extend-crm :path schema-path :basis revision
                                             :as-type role :kind kind :property (.get data "key")}
                                      (= kind "ref") (assoc :target (.get data "target"))))))}
      (el/element :select {:aria-label "Schema addition" :name "kind"}
        (mapv (fn [[v label]] (el/element :option {:key v :value v} label))
              [["text" "Text property"] ["integer" "Integer property"]
               ["ref" "Reference property"] ["role" "Derived role"]]))
      (el/input {:name "key" :aria-label "Property or role key" :placeholder "e.g. preferred-language"
                 :required true :maxlength 64 :pattern "[a-z][a-z0-9\\-]{0,63}"})
      (el/element :select {:name "target" :aria-label "Target for references"}
        (el/element :option {:value ""} "Target for references")
        (mapv (fn [{:keys [id label]}] (el/element :option {:key id :value id} label)) roles))
      (el/button {:type "submit"} "Add to schema"))))

(defn view [{:keys [domain revision path]} editor select! open! save! readonly? waiting wiki]
  (let [{:keys [record table]} domain
        draft (:entity editor)
        stale? (and draft (not= (:basis draft) revision))
        update! #(select! (assoc editor :entity %))
        writable? (not (or readonly? waiting))]
    (el/div {:class "collection"}
      (el/div {:class "file-toolbar"}
        (if (= path schema-path) (el/strong {} "Contacts & matters")
            (el/button {:on-click #(open! schema-path)} "Contacts & matters"))
        (when (and writable? (not draft))
          (el/button {:on-click #(update! (assoc (or record {:id (str (random-uuid)) :values {}
                                                             :roles [(:role table)] :body ""}) :basis revision))}
            (if record "Edit record" "New record"))))
      (when (and writable? (= schema-path path) table (not draft))
        (customize (:roles domain) (:role table) revision save!))
      (when stale? (el/p {:role "alert"} "Memory changed. Preserve your edits before reloading."))
      (cond draft (edit-record domain draft update! save! #(select! (dissoc editor :entity))
                               open! (boolean (or stale? waiting readonly?)))
            record (record-card domain open! wiki)
            :else (grid domain editor select! open! save! revision writable?)))))
