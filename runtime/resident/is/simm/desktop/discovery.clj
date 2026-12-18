(ns is.simm.desktop.discovery
  "What an agent assignment can find in the Memories attached to its room.
   An assignment never sees more than its owner: its rights are the owner's
   rights on each attached Memory, limited to reading and proposing. The
   catalog is bounded data, never a listing of every page."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [datahike.api :as d]
            [is.simm.desktop.files :as files]
            [is.simm.memory :as memory]
            [is.simm.schema.managed :as m]))

(def rights
  "The most an agent may hold on a Memory. Deciding stays with people."
  #{:read :propose})

(def operations
  "Read operations an agent will call on a Memory it can read, and the
   proposal operation for one it can propose to. Writes go through a fork."
  {:read [:files :knowledge] :propose [:propose]})

(def limits {:memories 16 :folders 12 :types 16 :collections 12})

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn scope
  "Derive an agent's scope in room from principal scopes taken at the same
   cut: its owner's, and the requester's when someone else starts the Run.
   Each right must be held by every principal. Only an active assignment
   gets grants. The grant revision includes every principal's revision and
   the assignment version, so a change to any of them invalidates a basis
   admitted before it."
  [room {:keys [id owner active removed]} agent-version principals]
  (let [owner-scope (get principals owner)]
    (check (and owner-scope active (not removed)
                (every? (fn [[actor s]] (= actor (:actor s))) principals)
                (apply = (map :organization (vals principals))))
           :denied)
    {:organization (:organization owner-scope) :actor id
     :grants (into {} (for [[[r target :as k] grant] (:grants owner-scope)
                            :when (= r room)
                            :let [held (map #(get-in % [:grants k]) (vals principals))
                                  allowed (if (every? some? held)
                                            (apply set/intersection rights (map :rights held))
                                            #{})]
                            :when (:read allowed)]
                        [k (assoc grant :rights allowed
                                  :revision [(into (sorted-map) (map (fn [[a s]] [a (get-in s [:grants k :revision])])) principals)
                                             agent-version])]))}))

(defn- top-folder [path]
  (when-let [i (str/index-of path "/")] (subs path 0 i)))

(defn- types [snapshot revision]
  (when-let [definition (m/read-definition snapshot revision)]
    (let [{:keys [ids schema]} definition
          db @snapshot]
      (->> (:objects schema)
           (map (fn [t] {:role (name t)
                         :count (count (d/datoms db :avet :simmis.row/type (ids t)))}))
           (sort-by (juxt (comp - :count) :role))
           (take (:types limits)) vec))))

(defn summary
  "Bounded facts about a Memory at its published head: no file bodies
   except the managed schema, and no page titles."
  [conn]
  (let [snapshot (atom @conn)
        {:keys [revision files]} (files/tree snapshot)
        paths (map :path files)
        folders (frequencies (keep top-folder paths))
        collections (keep #(second (re-matches #"Collections/(.+)\.edn" %)) paths)]
    (cond-> {:revision revision
             :files (count paths)
             :pages (count (filter #(re-find #"(?i)\.(md|markdown)$" %) paths))
             :sources (count (filter #(re-find #"(?i)\.(clj|cljc|bb)$" %) paths))
             :folders (->> folders (sort-by (juxt (comp - val) key)) (take (:folders limits))
                           (mapv (fn [[path n]] {:path path :files n})))}
      (seq collections) (assoc :collections (vec (take (:collections limits) (sort collections))))
      (some #{m/path} paths) (assoc :types (types snapshot revision)))))

(defn catalog
  "The attached Memories this scope can read in room, default first. The
   summarize function receives a Memory id and returns its summary, or nil
   when the Memory has no file store."
  [directory scope room summarize]
  (let [paths (memory/paths directory scope {:room room})]
    {:room room
     :memories
     (->> paths
          (sort-by (juxt (comp not :default?) (comp first :target)))
          (take (:memories limits))
          (mapv (fn [{[id] :target :keys [generation default?] :as path}]
                  (let [allowed (:rights path)]
                    (cond-> {:id id
                             :title (get-in directory [:memories id :title])
                             :generation generation
                             :rights (into (sorted-set) allowed)
                             :operations (vec (mapcat operations (filter allowed [:read :propose])))}
                      default? (assoc :default? true)
                      (= id (get-in directory [:rooms room :native])) (assoc :native? true)
                      true (merge (summarize id)))))))
     :truncated? (> (count paths) (:memories limits))}))

(defn- line [{:keys [id title rights default? pages sources files folders types collections]}]
  (str "- " title " (memory " id
       (when default? ", default") ", " (str/join " and " (map name (filter rights [:read :propose]))) ")"
       (when files (str ": " files " files, " pages " pages, " sources " Clojure sources"))
       (when (seq folders)
         (str "; folders " (str/join ", " (map #(str (:path %) " (" (:files %) ")") folders))))
       (when (seq types)
         (str "; record types " (str/join ", " (map #(str (:role %) " (" (:count %) ")") types))))
       (when (seq collections)
         (str "; collections " (str/join ", " collections)))))

(defn prompt
  "A short description of the catalog for a model's system prompt."
  [{:keys [memories truncated?]}]
  (when (seq memories)
    (str "Memories attached to this room that you may read:\n"
         (str/join "\n" (map line memories))
         (when truncated? "\nMore Memories are attached than listed.")
         "\nYou cannot open them in this exchange. Ask for a file to be quoted if you need it.")))
