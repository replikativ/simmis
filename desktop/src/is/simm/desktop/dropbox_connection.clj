(ns is.simm.desktop.dropbox-connection
  "Dropbox v2 personal account. No team impersonation or mounted folders."
  (:require [is.simm.desktop.connector-http :as http :refer [check]]
            [is.simm.desktop.dropbox-mirror :as mirror]
            [is.simm.desktop.file-oauth :as oauth]
            [jsonista.core :as json]))

(def ^:private scopes ["account_info.read" "files.metadata.read" "files.content.read"])

(defn- verify! [address {:keys [access_token scope account_id]} valid?]
  (oauth/require-scope! scope scopes)
  (let [headers {"Authorization" (str "Bearer " access_token)}
        rpc (fn [path data]
              (check (and (valid?) (#{"/2/users/get_current_account" "/2/files/list_folder"
                                     "/2/files/list_folder/continue" "/2/files/get_metadata"} path)))
              (let [{:keys [body status]} (http/request! "POST" (str "https://api.dropboxapi.com" path)
                                                         (assoc headers "Content-Type" "application/json")
                                                         (json/write-value-as-bytes data) 2097152)]
                (check (#{200 409} status))
                (assoc (http/json-map body) :status status)))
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
    {:subject id :transport (mirror/transport rpc download)}))

(defn client [config]
  (oauth/client config {:provider :dropbox :label "Dropbox" :description "Read and download accessible files"
                        :authorize-url "https://www.dropbox.com/oauth2/authorize"
                        :token-url "https://api.dropboxapi.com/oauth2/token"
                        :authorization {:token_access_type "offline"}
                        :scopes scopes :verify! verify!}))
