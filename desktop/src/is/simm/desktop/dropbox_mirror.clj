(ns is.simm.desktop.dropbox-mirror
  "Dropbox v2. Follow a connected account or folder, without mounted folders.
   The account adapter supplies the verified read transport."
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
                      (or (get-in entry [:sharing_info :parent_shared_folder_id])
                          (not (true? is_downloadable))) {:skipped :restricted}
                      (not (and (nat-int? size) (<= size files/max-bytes))) {:skipped :size}
                      :else {:max-bytes size :version rev}))))))

(defn- folder-id [s]
  (check (and (string? s) (re-matches #"id:[a-zA-Z0-9_-]+" s)))
  s)

(defn- private-folder? [entry]
  ;; include_mounted_folders=false hides descendants, but the mount
  ;; itself may still be listed. Recheck by ID after moves as well.
  (and (= "folder" (get entry (keyword ".tag")))
       (nil? (:sharing_info entry)) (nil? (:shared_folder_id entry))))

(defn- directory [request id]
  (let [{:keys [status path_lower path_display] :as dir}
        (request "/2/files/get_metadata" {:path (folder-id id)})]
    (check (and (= 200 status) (= id (:id dir)) (private-folder? dir)
                (every? #(and (string? %) (str/starts-with? % "/") (> (count %) 1))
                        [path_lower path_display])))
    dir))

(defn- browse [request selection token]
  (if-not selection
    {:choices [{:name "Dropbox" :selection {:root true}}]}
    (let [folder (:folder selection)
          dir (when folder (directory request folder))
          {:keys [status cursor has_more entries]}
          (if token
            (request "/2/files/list_folder/continue" {:cursor token})
            (request "/2/files/list_folder" {:path (or folder "") :recursive false :include_mounted_folders false
                                             :include_deleted false :limit 100}))]
      (check (and (= 200 status) (vector? entries) (boolean? has_more)
                  (or (not has_more) (and (string? cursor) (seq cursor) (not= token cursor)))))
      {:more (when has_more cursor)
       :choices (mapv (fn [{:keys [id name path_lower path_display]}]
                        (check (and (string? name) (not (str/blank? name)) (not (str/includes? name "/"))
                                    (string? path_lower) (= (or (:path_lower dir) "") (subs path_lower 0 (str/last-index-of path_lower "/")))
                                    (= path_display (str (:path_display dir) "/" name))))
                        {:name name :selection {:folder (folder-id id)}})
                      (filter private-folder? entries))})))

(defn- listing [request path prefix cursor]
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
          ;; Reject out-of-scope tombstones before they can erase a subtree.
          (doseq [entry entries]
            (check (and (string? (:path_lower entry)) (str/starts-with? (:path_lower entry) prefix))))
          (let [nodes (reduce apply-entry nodes entries)]
            (check (<= (count nodes) 2500))
            (if has_more
              (recur cursor nodes (conj seen token))
              {:token cursor :nodes nodes})))))))

(defn- subtree [request id]
  (let [{path :path_lower display :path_display} (directory request id)
        result (listing request id (str path "/") nil)
        ancestors (vec (rest (str/split display #"/")))
        depth (count ancestors)]
    ;; Only keep paths relative to this selection in the checkpoint.
    (check (= (count (:nodes result)) (count (set (map :id (vals (:nodes result)))))))
    (assoc result :nodes
           (into {} (for [{:keys [folders] :as row} (vals (:nodes result))]
                      (do (check (= ancestors (take depth folders)))
                          [(:id row) (assoc row :folders (vec (drop (dec depth) folders)))]))))))

(defn- scan [request download selection _cursor]
  (let [read! #(if (= selection {:root true}) (listing request "" "/" %) (subtree request (:folder selection)))
        ;; An unchanged cursor does not establish continued sharing rights.
        ;; Rebuild from current metadata before accepting a cached version.
        {:keys [nodes] :as current} (read! nil)]
    {:rows (vec (vals nodes))
     :download! (fn [{:keys [id version max-bytes]}]
                  (let [{:keys [metadata data]} (download "/2/files/download" {:path id :rev version} max-bytes)]
                    (check (and (= [id version] ((juxt :id :rev) metadata))
                                (= max-bytes (alength ^bytes data))))
                    data))
     :finish! (fn []
                (let [after (read! current)]
                  (check (= nodes (:nodes after)))
                  (when (:root selection)
                    (check (= nodes (:nodes (read! nil)))))
                  after))}))

(defn transport [request download]
  {:browse! (partial browse request)
   :mirror! (partial scan request download)})
