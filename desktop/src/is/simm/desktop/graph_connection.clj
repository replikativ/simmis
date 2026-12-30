(ns is.simm.desktop.graph-connection
  "Delegated Microsoft Graph access for one configured directory."
  (:require [clojure.string :as str]
            [is.simm.desktop.connector-http :as http :refer [check]]
            [is.simm.desktop.file-oauth :as oauth]
            [is.simm.desktop.graph-mirror :as mirror])
  (:import [java.net URI]))

(def ^:private api "https://graph.microsoft.com/v1.0/")
(def ^:private permissions ["User.Read" "Files.Read"])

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

(defn- verify! [tenant address {:keys [access_token scope]} valid?]
  (check (string? scope))
  (oauth/require-scope!
   (str/join " " (map #(str/replace % #"^https://graph\.microsoft\.com/" "") (str/split scope #" +")))
   permissions)
  (let [get! (fn [url limit]
               (check (and (valid?) (str/starts-with? url api)))
               (http/request! "GET" url {"Authorization" (str "Bearer " access_token)} nil limit))
        request (fn [url]
                  (let [{:keys [status body]} (get! url 4194304)]
                    (if (= status 410)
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
    {:subject [tenant id] :transport (mirror/transport request (partial content! get! valid?))}))

(defn client [{:keys [tenant] :as config}]
  (check (and (string? tenant)
              (or (= "consumers" tenant) (and (parse-uuid tenant) (= tenant (str (parse-uuid tenant)))))))
  (let [base (str "https://login.microsoftonline.com/" tenant "/oauth2/v2.0/")]
    (oauth/client (dissoc config :tenant)
                  {:provider :microsoft :label "Microsoft" :description "Read your profile and OneDrive files"
                   :authorize-url (str base "authorize") :token-url (str base "token")
                   :authorization {:prompt "select_account"} :binding tenant
                   :scopes (conj permissions "offline_access") :verify! (partial verify! tenant)})))
