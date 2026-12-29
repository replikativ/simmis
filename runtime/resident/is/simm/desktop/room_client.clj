(ns is.simm.desktop.room-client
  "One short-lived, read-only MCP installation. All entry points run under
   the desktop fence. This registry is separate from sign-in and Git."
  (:require [is.simm.desktop.contract :as contract]
            [is.simm.desktop.directory :as directory]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.organization :as organization]
            [is.simm.memory :as memory]))

(def path-fields (assoc contract/file-fields :room contract/id-field))
(def tools
  [{:name "simmis_rooms" :description "The selected room and Memory."
    :inputSchema (contract/object {} [])}
   {:name "simmis_files" :description "List a published folder (/ by default), or read a text path. Pass revision to require the same head."
    :inputSchema (contract/object
                   (merge path-fields (zipmap [:path :folder :after-path :revision] (repeat contract/text-field)))
                   [:room :memory :generation])}])

(defn- admission [{:keys [organization] :as host} actor {:keys [room memory generation]}]
  (let [{:keys [catalog scope]} (directory/view host actor)
        basis (memory/admit catalog scope room [memory :main] :read)
        native (get-in catalog [:rooms room :native])
        ownership #(organization/ownership @organization (parse-uuid %))]
    (when (= generation (:generation basis))
      [basis (ownership native) (ownership memory)])))

(defn current [host token]
  (when-let [{:keys [actor until path basis] :as client} (get @(:clients host) token)]
    (when (and (< (System/currentTimeMillis) until)
               (try (= basis (admission host actor path))
                    (catch clojure.lang.ExceptionInfo _ false)))
      client)))

(defn- mine! [clients actor]
  (let [now (System/currentTimeMillis)]
    (swap! clients #(into {} (filter (fn [[_ c]] (< now (:until c)))) %))
    (filter #(= actor (:actor (val %))) @clients)))

(defn- summary [client]
  (select-keys client [:id :label :path :until :last-use :calls]))

(defn grant-plan
  "Recompute this at issuance. The reference pairs the initiating terminal
   with an independent reviewer. It confers no permission."
  [{:keys [clients reviewers] :as host} actor {:keys [room memory label minutes reference] :as request}]
  (when (and (= "grant" (:action request))
             (or (and (not (contains? reviewers actor)) (not (contains? request :reference)))
                 (and (string? reference) (re-matches #"[0-9a-f]{8}" reference)))
             (contract/valid? (contract/object
                                (assoc path-fields :action contract/text-field :reference contract/text-field
                                       :label (assoc contract/text-field :maxLength 80)
                                       :minutes {:type "integer" :minimum 1 :maximum 480})
                                [:action :room :memory :generation :label :minutes]) request)
             (< (count (mine! clients actor)) 16))
    (let [path (select-keys request (keys path-fields))]
      (when-let [basis (try (admission host actor path) (catch clojure.lang.ExceptionInfo _ nil))]
        (let [catalog (:catalog (directory/view host actor))]
          {:actor actor :basis basis :path path :label label :minutes minutes
           :display {:action "mcp-read" :reference reference :label label :minutes minutes
                     :path path :room (get-in catalog [:rooms room :title])
                     :memory (get-in catalog [:memories memory :title])}})))))

(defn issue! [{:keys [clients]} {:keys [minutes] :as plan}]
  (let [token (str (random-uuid) (random-uuid))
        client (assoc (select-keys plan [:actor :path :basis :label]) :id (str (random-uuid))
                      :until (+ (System/currentTimeMillis) (* minutes 60000)) :calls 0)]
    (swap! clients assoc (str "Bearer " token) client)
    (assoc (summary client) :token token)))

(defn change! [{:keys [clients] :as host} actor {:keys [action id]}]
  (let [mine (mine! clients actor)
        denied {:error :denied}]
    (case action
      "choices" {:choices (vec (for [room (:directory (directory/describe (directory/view host actor)))
                                     memory (:memories room)]
                                 {:room (:id room) :room-title (:title room)
                                  :memory (:id memory) :memory-title (:title memory)
                                  :generation (:generation memory)}))}
      "list" {:clients (mapv (comp summary val) mine)}
      "revoke" (if-let [token (some (fn [[token c]] (when (= id (:id c)) token)) mine)]
                 (do (swap! clients dissoc token) {:revoked id}) denied)
      denied)))

(defn invoke [host path op args]
  (let [denied {:error :denied}]
    (try
      (let [schema (:inputSchema (some #(when (= (:name %) op) %) tools))]
        (cond
          (not (and schema (contract/valid? schema args))) denied
          (= op "simmis_rooms") {:directory [{:id (:room path)
                                              :memories [{:id (:memory path) :generation (:generation path)
                                                          :permission "read"}]}]}
          (not= path (select-keys args (keys path))) denied
          :else
          (let [snapshot (atom @((:file-conn host) (:memory path)))
                revision (files/head snapshot)]
            (cond
              (and (:revision args) (not= revision (:revision args))) {:error :changed}
              (:path args) (or (when-not (or (:folder args) (:after-path args))
                                 (files/check-path! (:path args))
                                 (when-let [text (files/source snapshot (:path args) revision)]
                                   {:path (:path args) :revision revision :text text}))
                               denied)
              :else (files/listing snapshot (files/tree snapshot) (merge {:folder "/"} args))))))
      (catch Exception _ denied))))
