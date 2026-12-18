(ns is.simm.desktop.memory-tools
  "Attached Memories as Dvergr read tools. The same definitions serve a
   Run's operation table (`room/perform` in SCI) and a model's tool calls.

   Every call is authorized afresh from its tool context: the live Run, its
   owner (an assignment's actor) and the principal whose trigger started it.
   A host binds a resolver that answers for its own control rooms. A call
   no resolver answers for is refused."
  (:require [clojure.walk :as walk]
            [dvergr.tools :as tools]))

(def files-tool-name "simmis_memory_files")
(def knowledge-tool-name "simmis_memory_knowledge")

(def tool-keys
  "Registry names as keywords, for a delegation policy's :tools. Dvergr munges
   a keyword's name to the registry name and drops any namespace."
  #{:simmis-memory-files :simmis-memory-knowledge})

(defonce ^:private resolvers (atom {}))

(defn bind!
  "Bind resolve, a function of a tool context returning nil when the call's
   control room is not the host's, or a reader (fn [op input]) after
   authorizing the call, throwing ex-info with :reason when refused.
   Returns a token for `unbind!`."
  [resolve]
  (let [token (random-uuid)]
    (swap! resolvers assoc token resolve)
    token))

(defn unbind! [token]
  (swap! resolvers dissoc token)
  nil)

(defn- reader [ctx]
  (or (some #(% ctx) (vals @resolvers))
      (throw (ex-info "denied" {:reason :denied}))))

(defn- authorize [_ ctx]
  (try (reader ctx)
       {:decision :authorized :sources #{::memory-grant}}
       (catch clojure.lang.ExceptionInfo e
         {:decision :denied :sources #{::memory-grant}
          :reason (str "Memory read refused: " (name (or (:reason (ex-data e)) :denied)))})))

(defn- execute [op]
  (fn [input ctx]
    ;; Authorize again at use: a grant may have changed since :authorize ran.
    (try
      {:type :success :content (pr-str ((reader ctx) op (walk/keywordize-keys input)))}
      (catch clojure.lang.ExceptionInfo e
        {:type :error :error (str "Memory read refused: " (name (or (:reason (ex-data e)) :invalid)))}))))

(def ^:private selector
  {:memory {:type "string" :description "Memory id from the room's catalog."}
   :revision {:type "string" :description "Published revision; the head when omitted."}})

(def files-tool
  {:name files-tool-name
   :description (str "Read an attached Memory: list a folder (\"/\" for the root), search paths, or "
                     "open one file. Supply exactly one of folder, search or path. Listings return "
                     "100 entries per page; pass next as after_path. Returns EDN.")
   :effect :reads
   :parameters {:type "object"
                :properties (merge selector
                                   {:folder {:type "string"} :search {:type "string" :maxLength 128}
                                    :path {:type "string"} :after_path {:type "string"}})
                :required ["memory"]}
   :authorize authorize
   :execute (execute :files)})

(def knowledge-tool
  {:name knowledge-tool-name
   :description (str "Read one Markdown page's outline and its outgoing and incoming references in "
                     "an attached Memory, by path or by block identity. Returns EDN.")
   :effect :reads
   :parameters {:type "object"
                :properties (merge selector {:path {:type "string"} :identity {:type "string"}})
                :required ["memory"]}
   :authorize authorize
   :execute (execute :knowledge)})

(defn register! []
  (tools/register! files-tool)
  (tools/register! knowledge-tool))
