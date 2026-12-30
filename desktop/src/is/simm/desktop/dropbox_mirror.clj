(ns is.simm.desktop.dropbox-mirror
  "Dropbox v2. Follow a connected account or folder, without mounted folders.
   Injected read transport only. No live account offer yet."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Incomplete Dropbox listing" {}))))

(defn- apply-entry [nodes {:keys [path_lower path_display id rev size name is_downloadable] :as entry}]
  (check (and (string? path_lower) (str/starts-with? path_lower "/") (> (count path_lower) 1)))
  (case (get entry (keyword ".tag"))
    "deleted" (into {} (remove (fn [[path]] (or (= path path_lower)
                                                (str/starts-with? path (str path_lower "/"))))) nodes)
    "folder" (dissoc nodes path_lower)
    "file"
    (do
      (check (and (string? id) (str/starts-with? id "id:") (string? path_display)
                  (str/starts-with? path_display "/") (str/ends-with? path_display (str "/" name))))
      (assoc nodes path_lower
             (merge {:id id :name name :folders (vec (butlast (rest (str/split path_display #"/"))))}
                    (cond
                      (not (true? is_downloadable)) {:skipped :restricted}
                      (not (and (nat-int? size) (<= size files/max-bytes))) {:skipped :size}
                      :else {:max-bytes size :version rev}))))))

(defn- folder-id [s]
  (check (and (string? s) (re-matches #"id:[a-zA-Z0-9_-]+" s)))
  s)

(defn- browse [request selection token]
  (if-not selection
    {:choices [{:name "Dropbox" :selection {:root true}}]}
    (let [path (if (:root selection) "" (folder-id (:folder selection)))
          {:keys [status cursor has_more entries]}
          (if token
            (request "/2/files/list_folder/continue" {:cursor token})
            (request "/2/files/list_folder" {:path path :recursive false :include_mounted_folders false
                                             :include_deleted false :limit 100}))]
      (check (and (= 200 status) (vector? entries) (boolean? has_more)
                  (or (not has_more) (and (string? cursor) (seq cursor) (not= token cursor)))))
      {:more (when has_more cursor)
       :choices (mapv (fn [{:keys [id name]}]
                        (check (and (string? name) (not (str/blank? name))))
                        {:name name :selection {:folder (folder-id id)}})
                      (filter #(= "folder" (get % (keyword ".tag"))) entries))})))

(defn- listing [request path cursor]
  (loop [token (:token cursor) nodes (or (:nodes cursor) {}) seen #{}]
    (check (and (< (count seen) 100) (not (seen token))))
    (let [{:keys [entries has_more cursor error status]}
          (if token
            (request "/2/files/list_folder/continue" {:cursor token})
            (request "/2/files/list_folder" {:path path :recursive true :include_deleted true
                                              :include_mounted_folders false :include_non_downloadable_files true}))]
      (if (and token (= 409 status) (= "reset" (get error (keyword ".tag"))))
        (recur nil {} (conj seen token))
        (do
          (check (and (= 200 status) (vector? entries) (boolean? has_more) (string? cursor) (seq cursor)))
          (let [nodes (reduce apply-entry nodes entries)]
            (check (<= (count nodes) 500))
            (if has_more
              (recur cursor nodes (conj seen token))
              {:token cursor :nodes nodes})))))))

(defn- subtree [request id]
  (let [dir (request "/2/files/get_metadata" {:path (folder-id id)})
        path (:path_lower dir)
        display (:path_display dir)]
    (check (and (= 200 (:status dir)) (= id (:id dir)) (= "folder" (get dir (keyword ".tag")))
                (string? path) (str/starts-with? path "/") (> (count path) 1)
                (string? display) (str/starts-with? display "/") (> (count display) 1)))
    (let [result (listing request id nil)
          ancestors (vec (rest (str/split display #"/")))
          depth (count ancestors)]
      ;; Only keep paths relative to this selection in the checkpoint.
      (check (= (count (:nodes result)) (count (set (map :id (vals (:nodes result)))))))
      (assoc result :nodes
             (into {} (for [[file {:keys [folders] :as row}] (:nodes result)]
                        (do (check (and (str/starts-with? file (str path "/"))
                                        (= ancestors (take depth folders))))
                            [(:id row) (assoc row :folders (vec (drop (dec depth) folders)))])))))))

(defn- scan [request download selection cursor]
  (let [read! #(if (= selection {:root true}) (listing request "" %) (subtree request (:folder selection)))
        {:keys [nodes] :as current} (read! cursor)]
    {:rows (vec (vals nodes))
     :download! (fn [{:keys [id version max-bytes]}]
                  (let [{:keys [metadata data]} (download "/2/files/download" {:path id :rev version} max-bytes)]
                    (check (and (= [id version] ((juxt :id :rev) metadata))
                                (= max-bytes (alength ^bytes data))))
                    data))
     :finish! (fn []
                (let [after (read! current)]
                  (check (= nodes (:nodes after)))
                  after))}))

(defn transport [request download]
  {:browse! (partial browse request)
   :mirror! (partial scan request download)})
