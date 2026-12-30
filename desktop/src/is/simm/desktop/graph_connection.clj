(ns is.simm.desktop.graph-connection
  "Delegated Microsoft Graph access for one configured directory."
  (:require [clojure.string :as str]
            [is.simm.desktop.connector-http :as http :refer [check]]
            [is.simm.desktop.file-oauth :as oauth]
            [is.simm.desktop.graph-mirror :as mirror])
  (:import [java.net URI]))

(def ^:private api "https://graph.microsoft.com/v1.0/")
(defn- directory-id? [s]
  (and (string? s) (parse-uuid s) (= s (str (parse-uuid s)))))

(defn- site-id? [s]
  (when (string? s)
    (let [[host collection web & extra] (str/split s #"," -1)]
      (and (nil? extra) (re-matches #"[a-z0-9-]+\.sharepoint\.com" host)
           (directory-id? collection) (directory-id? web)))))

(defn- content! [get! valid? url limit]
  (let [{:keys [status location body]} (get! url limit)]
    (if (= status 200)
      body
      (do
        (check (and (= status 302) (string? location) (<= (count location) 16384)))
        ;; A Graph download link is itself a temporary credential. Never
        ;; forward the bearer, persist the link or follow another redirect.
        (let [host (.getHost (URI. location))]
          (check (and (string? host)
                      (some #(str/ends-with? host %) [".sharepoint.com" ".files.1drv.com"])
                      (valid?)))
          (let [{:keys [status body]} (http/request! "GET" location {} nil limit)]
            (check (= 200 status))
            body))))))

(defn- verify! [tenant sites permissions address {:keys [access_token scope]} valid?]
  (check (string? scope))
  (oauth/require-scope!
   (str/join " " (map #(str/replace % #"^https://graph\.microsoft\.com/" "") (str/split scope #" +")))
   permissions)
  (let [get! (fn [url limit]
               (check (and (valid?) (str/starts-with? url api)))
               (http/request! "GET" url {"Authorization" (str "Bearer " access_token)} nil limit))
        request (fn [url]
                  (let [{:keys [status body]} (get! url 4194304)]
                    (if (#{403 404 410} status)
                      {:status status}
                      (do (check (= 200 status))
                          (assoc (http/json-map body) :status status)))))
        personal? (= tenant "consumers")
        {:keys [id mail userType proxyAddresses]}
        (request (str api "me?$select=id,mail" (when-not personal? ",userType,proxyAddresses")))]
    (check (and (string? id) (seq id)))
    (oauth/require-identity!
     (and (= mail address)
          (or personal? (and (= "Member" userType) (vector? proxyAddresses)
                             (some #{(str "SMTP:" address)} proxyAddresses)))))
    {:subject [tenant id] :transport
     (let [download (partial content! get! valid?)]
       (if sites (mirror/selected-sites request download sites) (mirror/transport request download)))}))

(defn client [{:keys [tenant permission sites] :as config}]
  (let [sharepoint? (= :site-read permission)
        _ (check (if sharepoint?
                   (and (directory-id? tenant) (vector? sites) (seq sites)
                        (every? site-id? sites) (apply distinct? sites))
                   (and (= :drive-read permission) (not (contains? config :sites))
                        (or (= "consumers" tenant) (directory-id? tenant)))))
        base (str "https://login.microsoftonline.com/" tenant "/oauth2/v2.0/")
        permissions ["User.Read" (if sharepoint? "Sites.Selected" "Files.Read")]]
    (oauth/client (dissoc config :tenant :sites)
                  {:provider :microsoft :permission permission
                   :label (if sharepoint? "SharePoint" "Microsoft")
                   :description (if sharepoint? "Read your profile and approved site libraries"
                                      "Read your profile and OneDrive files")
                   :authorize-url (str base "authorize") :token-url (str base "token")
                   :authorization {:prompt "select_account"} :binding (if sites [tenant (vec (sort sites))] tenant)
                   :scopes (conj permissions "offline_access")
                   :verify! (partial verify! tenant (when sites (set sites)) permissions)})))
