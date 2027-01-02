(ns is.simm.desktop.directory
  "One person's rooms and Memories in the shape the desktop shows, and the
   commands that change them. The organization decides what is allowed."
  (:require [hasch.core :as hasch]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.organization :as organization]
            [is.simm.memory :as memory]))

(defn view-at
  "Catalog and scope to admit work against, with the rooms this person can open."
  [db actor]
  (let [{:keys [catalog] :as view} (some-> (access/id actor) (->> (organization/view db)))]
    (assoc (or view {:catalog {:rooms {} :memories {}} :scope {:grants {}}})
           :visible (->> (:rooms catalog)
                         (sort-by (fn [[id {:keys [personal? title]}]] [(not personal?) title id]))
                         (mapv key)))))

(defn view [{:keys [organization]} actor]
  (view-at @organization actor))

(defn- permission [rights]
  (cond (:decide rights) "write" (:propose rights) "propose" :else "read"))

(defn- describe-room [{:keys [catalog scope]} id]
  (let [{:keys [native title parent personal?]} (get-in catalog [:rooms id])]
    {:id id :personal? (boolean personal?) :parent parent :title title :native native
     :memories
     (->> (memory/file-paths catalog scope id)
          (map (fn [{[memory] :target :keys [generation default? rights]}]
                 (let [{:keys [title manage? source]} (get-in catalog [:memories memory])]
                   {:id memory :capabilities [:files] :native? (= memory native) :manage? (boolean manage?) :rename? (and manage? (not personal?))
                    :title title :files-only? (nil? source) :generation generation :default? default?
                    :permission (permission rights) :read-only? (not (contains? rights :propose))})))
          (sort-by (juxt :read-only? :title :id)) vec)}))

(def owned-generation
  "A Memory reached through ownership has no attachment to be replaced."
  1)

(defn describe [{:keys [catalog visible] :as view}]
  {:rooms visible
   :directory (mapv (partial describe-room view) visible)
   ;; Memories this person owns that did not come with a room.
   :owned (->> (:memories catalog)
               (keep (fn [[id {:keys [owner source title parent]}]]
                       (when (and owner (nil? source))
                         {:id id :capabilities [:files] :title title :parent parent :generation owned-generation :manage? true :rename? true})))
               (sort-by (juxt :title :id)) vec)
   :version (:version catalog)})

(def levels {"read" :read "propose" :propose "write" :write})

(defn native
  "The Memory created with a room. Derived, so that a repeated command agrees."
  [command]
  (hasch/uuid [::native command]))

(defn- target [{:keys [room memory]}]
  (if room [:room (access/id room)] [:memory (access/id memory)]))

(defn request
  "Translate a desktop command into the organization's. Creation uses the
   command id for what it creates."
  [{:keys [op command title parent destination memory mode permission room person email name role status microdollars route token enabled programs image reach sites any_site megabytes of erasure decision path oid size] :as cmd}]
  (let [command (access/id command) room-id (access/id (or destination room)) memory-id (access/id memory)
        person (access/id person)]
    (assoc
     (case op
       :create-room (cond-> {:op op :id command :memory (native command) :title title}
                      parent (assoc :parent (access/id parent)))
       :create-memory (cond-> {:op op :id command :title title} parent (assoc :parent (access/id parent)))
       (:rename-room :rename-memory) {:op :rename :resource (target cmd) :title title}
       :link-memory (case mode
                      "attach" {:op :attach :room room-id :memory memory-id :level (levels (or permission "read"))}
                      "detach" {:op :detach :room room-id :memory memory-id}
                      "default" {:op :set-default :room room-id :memory memory-id})
       (:add-member :remove-member) {:op op :room room-id :person person}
       :transfer {:op op :resource (target cmd) :person person}
       :add-person {:op op :id command :home (hasch/uuid [::home command]) :memory (native command)
                    :name name :email email :role (keyword (or role "user"))}
       :set-room-limit {:op op :room room-id :microdollars microdollars}
       :set-role {:op op :person person :role (keyword role)}
       :set-status {:op op :person person :status (keyword status)}
       :invite {:op op :person person}
       :create-token {:op op :name name}
       :revoke-token {:op op :token (access/id token)}
       :change-credit {:op op :microdollars microdollars}
       :set-allowance {:op op :person person :microdollars microdollars}
       :set-default-model {:op op :route route}
       :allow-programs (cond-> {:op op :enabled enabled} (some? any_site) (assoc :any-site? any_site))
       :set-room-memory (cond-> {:op op :megabytes megabytes :of (if (= "programs" of) :programs :heap)} room (assoc :room room-id))
       :set-network (cond-> {:op op :room room-id :reach reach} sites (assoc :sites sites))
       :set-programs (cond-> {:op op :room room-id :programs programs} image (assoc :image image))
       :ask-erasure {:op op :memory memory-id :oid oid :path path :size size}
       :decide-erasure {:op op :erasure (access/id erasure) :decision (keyword decision)})
     :command command)))
