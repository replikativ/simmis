(ns is.simm.desktop.dropbox-mirror
  "Dropbox v2. Follow the connected account root, without mounted folders.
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

(defn- listing [request cursor]
  (loop [token (:token cursor) nodes (or (:nodes cursor) {}) seen #{}]
    (check (and (< (count seen) 100) (not (seen token))))
    (let [{:keys [entries has_more cursor error status]}
          (if token
            (request "/2/files/list_folder/continue" {:cursor token})
            (request "/2/files/list_folder" {:path "" :recursive true :include_deleted true
                                              :include_mounted_folders false :include_non_downloadable_files true}))]
      (if (and token (= 409 status) (= "reset" (get error (keyword ".tag"))))
        (recur nil {} (conj seen token))
        (do
          (check (and (vector? entries) (boolean? has_more) (string? cursor) (seq cursor)))
          (let [nodes (reduce apply-entry nodes entries)]
            (check (<= (count nodes) 500))
            (if has_more
              (recur cursor nodes (conj seen token))
              {:token cursor :nodes nodes})))))))

(defn scan [request download selection cursor]
  (check (= selection {:root true}))
  (let [{:keys [nodes] :as current} (listing request cursor)]
    {:rows (vec (vals nodes))
     :download! (fn [{:keys [id version max-bytes]}]
                  (let [{:keys [metadata data]} (download "/2/files/download" {:path id :rev version} max-bytes)]
                    (check (and (= [id version] ((juxt :id :rev) metadata))
                                (= max-bytes (alength ^bytes data))))
                    data))
     :finish! (fn []
                (let [after (listing request current)]
                  (check (= nodes (:nodes after)))
                  after))}))
