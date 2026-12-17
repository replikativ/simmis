(ns is.simm.desktop.directory
  "The reviewer's durable directory. A Memory currently exposes one main
   checklist. The source room owns its content and decision log."
  (:require [is.simm.memory :as memory]))

(defn- add-room [catalog id title label]
  (-> catalog
      (memory/attach id [id :main] memory/actions)
      (assoc-in [:rooms id :title] title)
      (assoc-in [:rooms id :label] label)))

(defn seed [organization]
  (-> (memory/catalog organization)
      (add-room "team" "Team room" "Memory")
      (add-room "studio" "Research studio" "Studio notes")
      (assoc :version 0 :created [])))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn change [catalog {:keys [op command title destination memory mode basis]}]
  (check (= basis (:version catalog)) :stale)
  (update
   (case op
     :create-room
     (do (check (not (contains? (:rooms catalog) command)) :conflict)
         (-> catalog
             (add-room command title (str title " notes"))
             (update :created conj command)))
     :link-memory
     (let [target [memory :main]
           room (get-in catalog [:rooms destination])
           attached (get-in room [:links target])]
       ;; Only private destinations in this profile. A room always retains
       ;; its own writable path. Other paths grant read access only.
       (check (and room (not= destination "team") (get-in catalog [:rooms memory])) :denied)
       (case mode
         "attach" (do (check (nil? attached) :conflict)
                      (memory/attach catalog destination target #{:read}))
         "detach" (do (check (and attached (not= destination memory)) :denied)
                      (memory/detach catalog destination target))
         "default" (do (check attached :invalid) (memory/default-to catalog destination target)))))
   :version inc))

(defn scope [catalog actor visible epoch admin?]
  (let [allowed (set visible)]
    {:organization (:organization catalog) :actor actor
     :grants (into {} (for [room visible
                            [target _] (get-in catalog [:rooms room :links])
                            :when (allowed (first target))]
                        [[room target] {:epoch epoch :revision 1
                                        :rights (if admin? memory/actions #{:read :propose})}]))}))

(defn describe [catalog scope visible admin?]
  (cond-> {:rooms visible
           :directory
           (mapv (fn [id]
                   {:id id :title (get-in catalog [:rooms id :title])
                    :memories
                    (->> (memory/paths catalog scope {:room id})
                         (map (fn [{:keys [target generation default? rights]}]
                                (let [source (first target)]
                                  {:id source :title (get-in catalog [:rooms source :label])
                                   :generation generation :default? default?
                                   :read-only? (not (contains? rights :propose))})))
                         (sort-by (juxt :read-only? :title :id)) vec)})
                 visible)}
    admin? (assoc :version (:version catalog))))
