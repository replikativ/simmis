(ns is.simm.desktop.directory
  "The reviewer's durable directory. Each Memory has a separate file store.
   Room-native checklists and decisions remain in their source room."
  (:require [is.simm.desktop.agents :as agents]
            [is.simm.memory :as memory]))

(defn- add-room [catalog id title label native]
  (-> catalog
      (assoc-in [:memories native] {:title label :source id})
      (memory/attach id [native :main] memory/actions)
      (assoc-in [:rooms id :title] title)
      (assoc-in [:rooms id :native] native)))

(defn with-personal [catalog actor id]
  (-> catalog
      (add-room id "My assistants" "Personal notes" (agents/notes actor))
      (assoc-in [:rooms id :personal?] true)))

(defn seed [organization]
  (-> (memory/catalog organization)
      (add-room "team" "Team room" "Memory" "team")
      (add-room "studio" "Research studio" "Studio notes" "studio")
      (assoc :version 0 :created [])))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn change [catalog {:keys [op command title destination memory mode basis parent native]}]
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
             (add-room command title (str title " notes") (or native command))
             (cond-> parent (assoc-in [:rooms command :parent] parent))
             (update :created conj command)))
     :link-memory
     (let [target [memory :main]
           room (get-in catalog [:rooms destination])
           attached (get-in room [:links target])]
       ;; Only private destinations in this profile. A room always retains
       ;; its own writable path. Other paths grant read access only.
       (check (and room (not= destination "team") (get-in catalog [:memories memory])) :denied)
       (case mode
         "attach" (do (check (nil? attached) :conflict)
                      (memory/attach catalog destination target #{:read}))
         "detach" (do (check (and attached (not= (:native room) memory)) :denied)
                      (memory/detach catalog destination target))
         "default" (do (check attached :invalid) (memory/default-to catalog destination target)))))
   :version inc))

(defn scope [catalog actor visible epoch admin?]
  (let [allowed (set visible)]
    {:organization (:organization catalog) :actor actor
     :grants (into {} (for [room visible
                            [target _] (get-in catalog [:rooms room :links])
                            :let [{:keys [source owner]} (get-in catalog [:memories (first target)])]
                            :when (or (allowed source) (and admin? (= actor owner)))]
                        [[room target] {:epoch epoch :revision 1
                                        :rights (if admin? memory/actions #{:read :propose})}]))}))

(defn- describe-room [catalog scope allowed id]
  (let [{:keys [native title parent]} (get-in catalog [:rooms id])]
    {:id id :personal? (boolean (get-in catalog [:rooms id :personal?])) :parent (allowed parent) :title title :native native
     :memories
     (->> (memory/paths catalog scope {:room id})
          (map (fn [{[memory] :target :keys [generation default? rights]}]
                 {:id memory :native? (= memory native)
                  :title (get-in catalog [:memories memory :title])
                  :files-only? (nil? (get-in catalog [:memories memory :source]))
                  :generation generation :default? default?
                  :read-only? (not (contains? rights :propose))}))
          (sort-by (juxt :read-only? :title :id)) vec)}))

(defn describe [catalog scope visible admin?]
  (cond-> {:rooms visible
           :directory (mapv (partial describe-room catalog scope (set visible)) visible)}
    admin? (assoc :version (:version catalog)
                  :owned (->> (:memories catalog)
                              (keep (fn [[id {:keys [owner] :as m}]]
                                      (when (= owner (:actor scope))
                                        (assoc (select-keys m [:title :generation :parent]) :id id))))
                              (sort-by (juxt :title :id)) vec))))
