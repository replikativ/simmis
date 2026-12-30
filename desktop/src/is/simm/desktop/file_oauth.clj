(ns is.simm.desktop.file-oauth
  "Confidential web client for one file permission."
  (:require [clojure.string :as str]
            [is.simm.desktop.connector-http :as http :refer [check]]))

(defn- token? [value]
  (and (string? value) (re-matches #"[!-~]+" value)))

(defn client
  [{:keys [client-id client-secret permission] :as config}
   {:keys [provider label authorize-url token-url authorization scopes verify! binding description] required :permission}]
  (check (and (= #{:permission :client-id :client-secret} (set (keys config)))
              (= (or required :drive-read) permission) (token? client-id) (token? client-secret)))
  (let [base {:provider provider :permission permission :label label :description description}
        exchange #(http/exchange! token-url (assoc % :client_id client-id :client_secret client-secret))
        verify (fn [address {:keys [access_token refresh_token expires_in token_type] :as result} valid?]
                 (check (and (token? access_token) (pos-int? expires_in)
                             (= "bearer" (some-> token_type str/lower-case))
                             (or (nil? refresh_token) (token? refresh_token))))
                 (cond-> (verify! address result valid?)
                   refresh_token (assoc :credential refresh_token)))
        account (fn [person address]
                  (check (and (string? address) (re-matches #"[^\s@]+@[^\s@]+" address)))
                  (assoc base :person person :address address :picker? (not= :drive-write permission)
                         :binding [client-id scopes binding]
                         :begin (fn [redirect state]
                                  (let [verifier (http/pkce)]
                                    {:challenge verifier
                                     :url (str authorize-url "?"
                                               (http/form (merge authorization
                                                                 {:client_id client-id :redirect_uri redirect
                                                                  :response_type "code" :scope (str/join " " scopes)
                                                                  :state state :code_challenge_method "S256"
                                                                  :code_challenge (http/challenge verifier)})))}))
                         :callback-state #(get (http/parameters %) "state")
                         :complete! (fn [redirect expected verifier query valid?]
                                      (let [{:strs [code state error]} (http/parameters query)]
                                        (check (and (= expected state) (not error) (seq code) (valid?)))
                                        (let [reply (exchange {:redirect_uri redirect :grant_type "authorization_code"
                                                               :code code :code_verifier verifier})]
                                          (check (token? (:refresh_token reply)))
                                          (select-keys (verify address reply valid?) [:subject :credential]))))
                         :open! (fn [credential valid?]
                                  (check (valid?))
                                  (try
                                    (verify address (exchange {:grant_type "refresh_token" :refresh_token credential
                                                               :scope (str/join " " scopes)}) valid?)
                                    (catch clojure.lang.ExceptionInfo e
                                      (if (#{:identity :scope-changed :invalid-grant} (:reason (ex-data e)))
                                        {:retired? true}
                                        (throw e)))))))]
    (assoc base :for-person
           (fn [person] (assoc base :person person :for-address (partial account person))))))

(defn require-scope! [actual expected]
  (check (and (string? actual) (seq actual)))
  (when-not (= (set (str/split actual #" +")) (set expected))
    (throw (ex-info "Permission changed" {:reason :scope-changed}))))

(defn require-identity! [matches?]
  (when-not matches? (throw (ex-info "Account changed" {:reason :identity}))))
