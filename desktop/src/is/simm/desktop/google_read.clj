(ns is.simm.desktop.google-read
  "GET only, fixed Google API origin. One short-lived credential per read. No browser or room chooses a URL."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [jsonista.core :as json])
  (:import [java.net URI URLEncoder HttpURLConnection]
           [java.nio.charset StandardCharsets]))

(defn check [ok reason]
  (when-not ok (throw (ex-info "Google read unavailable" {:reason reason}))))

(defn encode [v] (str/replace (URLEncoder/encode (str v) StandardCharsets/UTF_8) "+" "%20"))

(defn- fixed-reader [origin pattern token!]
  (fn [path params limit]
    (check (and (re-matches pattern path)
                (not (str/includes? path ".."))) :invalid)
    (let [query (str/join "&" (for [[k v] params :when (some? v)] (str (name k) "=" (encode v))))
          ^HttpURLConnection connection (.openConnection (.toURL (URI. (str origin path "?" query))))
          token (str/trim (token!))]
      (try
        (check (and (seq token) (not (re-find #"\s" token))) :unavailable)
        (doto connection
          (.setInstanceFollowRedirects false)
          (.setUseCaches false)
          (.setConnectTimeout 10000)
          (.setReadTimeout 20000)
          (.setRequestProperty "Authorization" (str "Bearer " token)))
        (let [status (.getResponseCode connection)]
          (check (= 200 status) (cond
                                  (#{401 403} status) :grant-denied
                                  (and (= 404 status) (= "/gmail/v1/users/me/history" path)) :expired-history
                                  :else :unavailable)))
        (with-open [stream (.getInputStream connection)]
          (let [body (.readNBytes stream (inc (int limit)))]
            (check (<= (alength body) limit) :limit)
            body))
        (catch clojure.lang.ExceptionInfo e (throw e))
        (catch Exception _ (check false :unavailable))
        (finally (.disconnect connection))))))

(defn reader [token-file]
  (fixed-reader "https://www.googleapis.com" #"/(?:drive|calendar)/v3/[a-zA-Z0-9._%/~-]+"
                #(slurp token-file)))

(def ^:private userinfo-path "/v1/userinfo")

(defn gmail-token-reader [token]
  (let [token! (constantly token)
        userinfo (fixed-reader "https://openidconnect.googleapis.com" #"/v1/userinfo" token!)
        gmail (fixed-reader "https://gmail.googleapis.com"
                            #"/gmail/v1/users/me/(?:profile|history|threads/[A-Za-z0-9_-]+|messages(?:/[A-Za-z0-9_-]+)?)" token!)]
    (fn [path params limit]
      (if (= path userinfo-path)
        (do (check (empty? params) :invalid)
            (userinfo path {} (min 16384 limit)))
        (gmail path params limit)))))

(defn gmail-reader [token-file]
  ;; One credential for the entire reconciliation, even if the file rotates.
  (gmail-token-reader (slurp (java.io.File. ^String token-file))))

(defn request [fetch path params]
  (let [result (json/read-value (fetch path params 2097152) json/keyword-keys-object-mapper)]
    (check (map? result) :invalid)
    result))

(defn identity-key [fetch address]
  (let [issuer "https://accounts.google.com"
        {:keys [sub email email_verified] :as info} (request fetch userinfo-path {})]
    (check (and (= issuer (:iss info issuer))
                (string? sub) (re-matches #"[!-~]{1,255}" sub)
                (true? email_verified) (string? email) (not (str/blank? email))
                (= email address))
           :identity)
    (str (hasch/uuid [issuer sub]))))

(defn gmail-profile [fetch address]
  (let [key (identity-key fetch address)
        profile (request fetch "/gmail/v1/users/me/profile" {})]
    (check (= address (:emailAddress profile)) :identity)
    {:google-account key :history-id (:historyId profile)}))

(defn gmail-account [fetch address]
  (:google-account (gmail-profile fetch address)))

(defn pages [fetch path params field max-pages]
  (loop [items [] token nil seen #{}]
    (check (and (< (count seen) max-pages) (not (contains? seen token))) :incomplete)
    (let [page (request fetch path (assoc params :pageToken token))
          rows (get page field)
          next-token (:nextPageToken page)]
      (check (and (vector? rows) (not (:incompleteSearch page))) :incomplete)
      (if next-token
        (recur (into items rows) next-token (conj seen token))
        (into items rows)))))

(defn drive-reader [token valid?]
  (fixed-reader "https://www.googleapis.com" #"/drive/v3/(?:drives|files(?:/[a-zA-Z0-9_-]+(?:/export)?)?|changes(?:/startPageToken)?)"
                #(do (check (valid?) :unavailable) token)))

(defn calendar-reader [token valid?]
  (fixed-reader "https://www.googleapis.com" #"/calendar/v3/(?:calendars/[a-zA-Z0-9._%~-]+/events|users/me/calendarList)"
                #(do (check (valid?) :unavailable) token)))

(defn workspace-check! [token permission]
  ;; Probe only the service, without reading event text or listing files.
  (case permission
    :calendar-read
    (check (= "calendar#events"
              (:kind (request (fixed-reader "https://www.googleapis.com"
                                            #"/calendar/v3/calendars/primary/events" (constantly token))
                              "/calendar/v3/calendars/primary/events" {:fields "kind" :maxResults 1}))) :invalid)
    :drive-read
    (check (seq (:id (request (fixed-reader "https://www.googleapis.com"
                                            #"/drive/v3/files/root" (constantly token))
                              "/drive/v3/files/root" {:fields "id"}))) :invalid)))
