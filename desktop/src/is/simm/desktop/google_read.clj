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

(defn reader [token-file]
  (fn [path params limit]
    (check (and (re-matches #"/(?:drive|calendar)/v3/[a-zA-Z0-9._%/~-]+" path)
                (not (str/includes? path ".."))) :invalid)
    (let [query (str/join "&" (for [[k v] params :when (some? v)] (str (name k) "=" (encode v))))
          ^HttpURLConnection connection (.openConnection (.toURL (URI. (str "https://www.googleapis.com" path "?" query))))
          token (str/trim (slurp token-file))]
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
        (catch Exception _ (check false :unavailable))
        (finally (.disconnect connection))))))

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
