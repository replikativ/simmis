(ns is.simm.desktop.dropbox-connection
  "Dropbox v2 personal account. No team impersonation or mounted folders."
  (:require [clojure.string :as str]
            [is.simm.desktop.connector-http :as http :refer [check]]
            [is.simm.desktop.dropbox-mirror :as mirror]
            [is.simm.desktop.file-oauth :as oauth]
            [jsonista.core :as json]))

(def ^:private read-scopes ["account_info.read" "files.metadata.read" "files.content.read"])

(def ^:private write-scopes ["account_info.read" "files.metadata.read" "files.content.write"])

(def ^:private refused? #{400 401 403 404 409})

(defn- replace! [rpc headers valid? selection {:keys [file version path after content]}]
  ;; Address the reviewed path, so a move between lookup and upload
  ;; fails the strict revision check instead of following the file.
  (let [lookup #(rpc "/2/files/get_metadata" {:path %})
        dir (when-let [folder (:folder selection)] (lookup folder))
        {:keys [id rev path_display status sharing_info is_downloadable]} (lookup file)
        expected (if dir
                   (str (:path_display dir) "/" (str/join "/" (rest path)))
                   (str "/" (str/join "/" path)))
        args {:path expected :mode {(keyword ".tag") "update" :update version}
              :autorename false :strict_conflict true}
        header (str/replace (json/write-value-as-string args) #"[^ -~]"
                             (fn [s] (apply str (map #(format "\\u%04x" (int %)) s))))]
    (if-not (and (if dir
                  (and (= 200 (:status dir)) (= (:folder selection) (:id dir))
                       (= "folder" (get dir (keyword ".tag"))) (= (first path) (:name dir))
                       (nil? (:sharing_info dir)) (nil? (:shared_folder_id dir)))
                  (= selection {:root true}))
                (= 200 status) (= id file) (= version rev) (= expected path_display)
                (true? is_downloadable) (nil? (:parent_shared_folder_id sharing_info)) (valid?))
      :conflict
      (let [{:keys [status body]}
            (http/request! "POST" "https://content.dropboxapi.com/2/files/upload"
                           (assoc headers "Content-Type" "application/octet-stream" "Dropbox-API-Arg" header)
                           (or content (.getBytes ^String after "UTF-8")) 65536)]
        (if (refused? status)
          :conflict
          (let [result (http/json-map body)]
            (check (and (= 200 status) (= file (:id result)) (seq (:rev result))
                        (not= version (:rev result))))
            :submitted))))))

(defn- verify! [scopes address {:keys [access_token scope account_id]} valid?]
  (oauth/require-scope! scope scopes)
  (let [headers {"Authorization" (str "Bearer " access_token)}
        rpc (fn [path data]
              (check (and (valid?) (#{"/2/users/get_current_account" "/2/files/list_folder"
                                     "/2/files/list_folder/continue" "/2/files/get_metadata"} path)))
              (let [{:keys [body status]} (http/request! "POST" (str "https://api.dropboxapi.com" path)
                                                         (assoc headers "Content-Type" "application/json")
                                                         (json/write-value-as-bytes data) 2097152)]
                (if (and (= scopes write-scopes) (= path "/2/files/get_metadata") (refused? status))
                  {:status status}
                  (do (check (#{200 409} status))
                      (assoc (http/json-map body) :status status)))))
        download (fn [path arg limit]
                   (check (and (valid?) (= path "/2/files/download")))
                   (let [{:keys [body status metadata]}
                         (http/request! "POST" "https://content.dropboxapi.com/2/files/download"
                                        (assoc headers "Dropbox-API-Arg" (json/write-value-as-string arg)) nil limit "Dropbox-API-Result")]
                     (check (and (= 200 status) metadata (valid?)))
                     {:metadata (http/json-map metadata) :data body}))
        account (rpc "/2/users/get_current_account" nil)
        id (:account_id account)]
    (check (and (= 200 (:status account)) (string? id) (seq id)))
    (oauth/require-identity! (and (true? (:email_verified account)) (= address (:email account))
                                  (or (nil? account_id) (= id account_id)) (not (:disabled account))))
    {:subject id :transport (if (= scopes write-scopes)
                              {:replace! (partial replace! rpc headers valid?)}
                              (mirror/transport rpc download))}))

(defn- changed-accounts [secret signature ^bytes body]
  (let [mac (javax.crypto.Mac/getInstance "HmacSHA256")]
    (.init mac (javax.crypto.spec.SecretKeySpec. (.getBytes ^String secret "UTF-8") "HmacSHA256"))
    (check (and (string? signature) (re-matches #"[0-9a-f]{64}" signature)
                (java.security.MessageDigest/isEqual (.doFinal mac body)
                  (.parseHex (java.util.HexFormat/of) ^String signature))))
    (let [accounts (get-in (http/json-map body) [:list_folder :accounts])]
      (check (and (vector? accounts) (every? string? accounts)))
      (set accounts))))

(defn- notification [secret {:keys [method query header body]}]
  (case method
    "GET" (let [challenge (get (http/parameters query) "challenge")]
            (check (and (string? challenge) (re-matches #"[A-Za-z0-9_-]{1,256}" challenge)))
            {:challenge challenge})
    "POST" {:subjects (changed-accounts secret (header "X-Dropbox-Signature") body)}))

(defn client [{:keys [permission] :as config}]
  (let [write? (= :drive-write permission)
        scopes (if write? write-scopes read-scopes)]
    (cond-> (oauth/client config
              {:provider :dropbox :label "Dropbox"
                          :permission (if write? :drive-write :drive-read)
                          :description (if write? "Publish reviewed file changes" "Read and download accessible files")
                          :authorize-url "https://www.dropbox.com/oauth2/authorize"
                          :token-url "https://api.dropboxapi.com/oauth2/token"
                          :authorization {:token_access_type "offline"}
                          :scopes scopes :verify! (partial verify! scopes)})
      (not write?) (assoc :notification (partial notification (:client-secret config))))))
