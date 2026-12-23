(ns is.simm.desktop.directory
  "The reviewer's durable directory. Each Memory has a separate file store.
   Room-native checklists and decisions remain in their source room."
  (:require [is.simm.desktop.agents :as agents]
            [is.simm.memory :as memory]))

(defn- add-room [catalog id title native]
  (-> catalog
      (assoc-in [:memories native] {:title title :source id})
      (memory/attach id [native :main] memory/actions)
      (assoc-in [:rooms id :title] title)
      (assoc-in [:rooms id :native] native)))

(defn with-personal [catalog actor id]
  (-> catalog
      (add-room id "My assistants" (agents/notes actor))
      (assoc-in [:rooms id :personal?] true)))

(defn seed [organization]
  (-> (memory/catalog organization)
      (add-room "team" "Team room" "team")
      (add-room "studio" "Research studio" "studio")
      (assoc :version 0 :created [])))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def levels {"read" #{:read} "propose" #{:read :propose} "write" memory/actions})

(defn change [catalog {:keys [op command title destination memory mode basis parent native permission]}]
  (check (= basis (:version catalog)) :stale)
  (update
   (case op
     :create-memory
     (do (check (not (contains? (:memories catalog) command)) :conflict)
         (check (or (nil? parent) (contains? (:memories catalog) parent)) :denied)
         (assoc-in catalog [:memories command]
                   {:title title :parent parent :owner (:organization catalog)
                    :generation (inc basis)}))
     :create-room
     (do (check (not (contains? (:rooms catalog) command)) :conflict)
         ;; Parents must predate their child. This edge has no grant semantics.
         (check (or (nil? parent) (get-in catalog [:rooms parent])) :denied)
         (check (nil? (get-in catalog [:memories (or native command)])) :conflict)
         (-> catalog
             (add-room command title (or native command))
             (cond-> parent (assoc-in [:rooms command :parent] parent))
             (update :created conj command)))
     :rename-memory
     (do (check (contains? (:memories catalog) memory) :denied)
         (assoc-in catalog [:memories memory :title] title))
     :link-memory
     (let [target [memory :main]
           room (get-in catalog [:rooms destination])
           attached (get-in room [:links target])]
       (check (and room (not (:personal? room)) (get-in catalog [:memories memory])) :denied)
       (check (or (nil? permission) (and (#{"attach" "permission"} mode) (levels permission))) :invalid)
       (case mode
         ("attach" "permission")
         (let [rights (levels (or permission "read"))]
           (check (not= (:native room) memory) :denied)
           (if (= mode "attach")
             (check (nil? attached) :conflict)
             (check (and permission attached (not= rights (:ceiling attached))) :invalid))
           (memory/attach catalog destination target rights))
         "detach" (do (check (and attached (not= (:native room) memory)) :denied)
                      (memory/detach catalog destination target))
         "default" (do (check attached :invalid) (memory/default-to catalog destination target)))))
   :version inc))

(defn scope [catalog actor visible epoch admin?]
  ;; Each granted path is local to its destination. Sharing does not
  ;; confer membership in the source room or its other attachments.
  {:organization (:organization catalog) :actor actor
     :grants (into {} (for [room visible
                          [target link] (get-in catalog [:rooms room :links])
                          :let [native? (= (first target) (get-in catalog [:rooms room :native]))]]
                      [[room target] {:epoch epoch :revision 1
                                      :rights (if (and native? (not admin?))
                                                #{:read :propose} (:ceiling link))}]))})

(defn- describe-room [catalog scope allowed admin? id]
  (let [{:keys [native title parent]} (get-in catalog [:rooms id])]
    {:id id :personal? (boolean (get-in catalog [:rooms id :personal?])) :parent (allowed parent) :title title :native native
     :memories
     (->> (memory/paths catalog scope {:room id})
          (map (fn [{[memory] :target :keys [generation default? rights]}]
                 {:id memory :native? (= memory native)
                  :rename? (boolean (and (get-in catalog [:rooms id :manage?] admin?) (= memory native)
                                          (not (get-in catalog [:rooms id :personal?]))))
                  :title (get-in catalog [:memories memory :title])
                  :files-only? (nil? (get-in catalog [:memories memory :source]))
                  :generation generation :default? default?
                  :permission (cond (:decide rights) "write" (:propose rights) "propose" :else "read")
                  :read-only? (not (contains? rights :propose))}))
          (sort-by (juxt :read-only? :title :id)) vec)}))

(defn describe [catalog scope visible admin?]
  (cond-> {:rooms visible
           :directory (mapv (partial describe-room catalog scope (set visible) admin?) visible)}
    admin? (assoc :version (:version catalog)
                  :owned (->> (:memories catalog)
                              (keep (fn [[id {:keys [owner] :as m}]]
                                      (when (= owner (:actor scope))
                                        (assoc (select-keys m [:title :generation :parent]) :id id :rename? true))))
                              (sort-by (juxt :title :id)) vec))))
