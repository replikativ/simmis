(ns is.simm.desktop.navigation-probe
  "Executable design probe. One admitted directory per immutable db value.
   No demo profile, credentials, room messages or file contents."
  (:require [datahike.api :as d]
            [is.simm.desktop.directory :as directory]
            [is.simm.memory :as memory]))

(def schema
  (mapv (fn [[a t mode]]
          (cond-> {:db/ident a :db/valueType (keyword "db.type" (name t))
                   :db/cardinality (if (= mode :many) :db.cardinality/many :db.cardinality/one)}
            (= mode :id) (assoc :db/unique :db.unique/identity)
            (= t :ref) (assoc :db/index true)))
        [[:room/id :string :id] [:room/title :string] [:room/parent :ref]
         [:memory/id :string :id] [:memory/title :string] [:memory/parent :ref]
         [:owned/memory :ref] [:owned/generation :long]
         [:mount/room :ref] [:mount/memory :ref] [:mount/branch :keyword]
         [:mount/generation :long] [:mount/native :boolean] [:mount/default :boolean]
         [:mount/right :keyword :many]]))

(defn projection [empty-db catalog scope visible admin?]
  (let [{:keys [directory owned]} (directory/describe catalog scope visible admin?)
        memories (into {} (map (juxt :id identity)) (concat (mapcat :memories directory) owned))
        ids (fn [items base] (zipmap items (iterate dec base)))
        rooms (ids visible -1)
        mems (ids (keys memories) (- -1 (count rooms)))
        entities (concat
                  (for [{:keys [id title parent]} directory]
                    (cond-> {:db/id (rooms id) :room/id id :room/title title}
                      (rooms parent) (assoc :room/parent (rooms parent))))
                  (for [[id {:keys [title parent]}] memories]
                    (cond-> {:db/id (mems id) :memory/id id :memory/title title}
                      (mems parent) (assoc :memory/parent (mems parent))))
                  (for [{:keys [id generation]} owned]
                    {:owned/memory (mems id) :owned/generation generation})
                  (for [{:keys [id native]} directory
                        {:keys [target generation default? rights]} (memory/paths catalog scope {:room id})
                        :let [[m branch] target]]
                    {:mount/room (rooms id) :mount/memory (mems m) :mount/branch branch
                     :mount/generation generation :mount/native (= native m)
                     :mount/default default? :mount/right rights}))]
    (d/db-with empty-db (vec entities))))

(def owned-paths
  '[:find ?memory ?generation
    :where [?a :owned/memory ?m] [?a :owned/generation ?generation] [?m :memory/id ?memory]])

(def routes
  '[:find ?room ?branch ?generation ?native ?default ?right
    :in $ ?memory
    :where [?m :memory/id ?memory] [?a :mount/memory ?m]
           [?a :mount/room ?r] [?r :room/id ?room]
           [?a :mount/branch ?branch] [?a :mount/generation ?generation]
           [?a :mount/native ?native] [?a :mount/default ?default]
           [?a :mount/right ?right]])

(def children
  '[:find ?id ?title :in $ ?parent
    :where [?p :room/id ?parent] [?r :room/parent ?p]
           [?r :room/id ?id] [?r :room/title ?title]])

(defn exercise [db]
  (let [link #(directory/change %1 {:op :link-memory :memory "team" :destination "intake"
                                    :basis (:version %1) :mode %2})
        catalog (-> (directory/seed "reviewer")
                    (directory/change {:op :create-room :command "intake" :parent "team"
                                       :title "Immigration intake" :basis 0})
                    (link "attach") (link "default"))
        visible ["team" "studio" "intake"]
        scope #(directory/scope % "reviewer" visible 1 true)
        view #(projection db % (scope %) visible true)
        original (view catalog)
        colleague (projection db catalog (directory/scope catalog "reader" ["team"] 1 false) ["team"] false)
        detached (link catalog "detach")
        restored (link detached "attach")
        prior (memory/admit catalog (scope catalog) "intake" nil :read)
        paths #(d/q routes % "team")
        owned (directory/change catalog {:op :create-memory :command "research" :title "Research"
                                         :parent "team" :basis (:version catalog)})
        rows (paths original)]
    (assert (= #{["research" 4]} (d/q owned-paths (view owned))))
    (assert (empty? (d/q owned-paths (projection db owned (directory/scope owned "reader" ["team"] 1 false)
                                               ["team"] false))))
    (assert (= #{["intake" "Immigration intake"]} (d/q children original "team")))
    (assert (= #{["intake" :main 4 false true :read]} (set (filter #(= "intake" (first %)) rows))))
    (assert (= #{:read :decide :propose} (set (map last (paths (view detached))))))
    (assert (= #{"team"} (set (map first (paths (view detached))))))
    (assert (empty? (d/q children colleague "team")))
    (assert (= #{"team"} (set (map first (paths colleague)))))
    (assert (= #{["intake" :main 5 false false :read]}
               (set (filter #(= "intake" (first %)) (paths (view restored))))))
    (assert (= :stale (try (memory/recheck! restored (scope restored) prior)
                           (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))))
    {:children (d/q children original "team") :routes rows :reader (paths colleague)
     :after-detach (paths (view detached)) :after-reattach (paths (view restored))}))

(defn -main [& _]
  (let [cfg {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (d/create-database cfg)
    (try
      (let [conn (d/connect cfg)]
        (try (d/transact conn schema) (prn (exercise @conn))
             (finally (d/release conn))))
      (finally (d/delete-database cfg)))))
