(ns is.simm.desktop.connector-http
  "Bounded, single-hop HTTPS for host adapters. No caller-selected URLs."
  (:require [clojure.string :as str]
            [jsonista.core :as json])
  (:import [java.net HttpURLConnection URI URLDecoder URLEncoder]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest SecureRandom]
           [java.util Base64]))

(defn check [ok]
  (when-not ok (throw (ex-info "Connector unavailable" {}))))

(defn form [params]
  (str/join "&" (for [[k v] params]
                  (str (name k) "=" (URLEncoder/encode (str v) StandardCharsets/UTF_8)))))

(defn parameters [query]
  (check (and (string? query) (<= (count query) 8192)))
  (reduce (fn [m field]
            (let [[k v] (map #(URLDecoder/decode ^String % StandardCharsets/UTF_8)
                             (str/split field #"=" 2))]
              (check (and v (not (contains? m k))))
              (assoc m k v)))
          {} (str/split query #"&")))

(defn- base64 [^bytes bytes]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes))

(defn pkce []
  (let [bytes (byte-array 32)]
    (.nextBytes (SecureRandom.) bytes)
    (base64 bytes)))

(defn challenge [^String verifier]
  (base64 (.digest (MessageDigest/getInstance "SHA-256")
                   (.getBytes verifier StandardCharsets/US_ASCII))))

(defn- connect [^URI uri]
  (.openConnection (.toURL uri)))

(defn request! [method url headers body limit & [response-header]]
  (let [uri (URI. url)
        _ (check (and (= "https" (.getScheme uri)) (.getHost uri)
                      (nil? (.getUserInfo uri)) (= -1 (.getPort uri)) (nil? (.getFragment uri))))
        ^HttpURLConnection c (connect uri)]
    (try
      (doto c (.setInstanceFollowRedirects false) (.setUseCaches false)
            (.setConnectTimeout 10000) (.setReadTimeout 20000) (.setRequestMethod method))
      (doseq [[k v] headers] (.setRequestProperty c k v))
      (when body
        (.setDoOutput c true)
        (.setFixedLengthStreamingMode c (alength ^bytes body))
        (with-open [out (.getOutputStream c)] (.write out ^bytes body)))
      (let [status (.getResponseCode c)
            size (int (if (= 200 status) limit 16384))
            bytes (when-let [in (cond (= 200 status) (.getInputStream c)
                                      (>= status 400) (.getErrorStream c))]
                    (with-open [stream in] (.readNBytes stream (inc size))))]
        (check (or (nil? bytes) (<= (alength ^bytes bytes) size)))
        {:status status :body bytes :location (.getHeaderField c "Location")
         :metadata (when response-header (.getHeaderField c response-header))})
      (finally (.disconnect c)))))

(defn json-map [body]
  (let [value (json/read-value body json/keyword-keys-object-mapper)]
    (check (map? value))
    value))

(defn exchange! [url params]
  (let [{:keys [status body]} (request! "POST" url {"Content-Type" "application/x-www-form-urlencoded"}
                                       (.getBytes ^String (form params) StandardCharsets/UTF_8) 32768)
        result (json-map body)]
    (when (and (= 400 status) (= "invalid_grant" (:error result)))
      (throw (ex-info "Permission ended" {:reason :invalid-grant})))
    (check (= status 200))
    result))
