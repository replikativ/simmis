(ns is.simm.desktop.google-read
  "GET only, fixed Google API origin. The operator supplies a short-lived
   access token outside the desktop. No browser or room chooses a URL."
  (:require [clojure.string :as str]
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
        (check (= 200 (.getResponseCode connection)) :unavailable)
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

(defn gmail-reader [token-file]
  ;; Keep the same identity from the profile check through the last message.
  (fixed-reader "https://gmail.googleapis.com" #"/gmail/v1/users/me/(?:profile|messages(?:/[A-Za-z0-9_-]+)?)"
                (constantly (slurp (java.io.File. ^String token-file)))))

(defn request [fetch path params]
  (let [result (json/read-value (fetch path params 2097152) json/keyword-keys-object-mapper)]
    (check (map? result) :invalid)
    result))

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
