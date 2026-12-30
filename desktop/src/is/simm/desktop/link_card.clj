(ns is.simm.desktop.link-card
  "What a web page says of itself, for the card under a message that links to it.

   The server asks for the page, once for all readers, so no other site learns who reads a message.
   It asks only for what somebody wrote in a room, over https, at public addresses, without any cookie. What
   comes back is text and a small picture. Nothing of it is run."
  (:require [clojure.string :as str]
            [dvergr.intake.network :as network]
            [jsonista.core :as json])
  (:import [java.io BufferedInputStream ByteArrayOutputStream InputStream]
           [java.net InetAddress InetSocketAddress Socket URI URLEncoder]
           [java.nio.charset Charset StandardCharsets]
           [java.util.concurrent Semaphore]
           [javax.net.ssl SNIHostName SSLSocket SSLSocketFactory]))

(def ^:private max-page 1048576)
(def ^:private max-picture 409600)
(def ^:private patience "Milliseconds for one page or picture with all that it leads to." 10000)

;; One request. The JDK's client looks an address up again when it connects, so what was checked
;; need not be what it reaches. This connects to the address that was checked.

(defn- read-line! [^InputStream in]
  (let [out (ByteArrayOutputStream.)]
    (loop []
      (let [b (.read in)]
        (cond (or (neg? b) (= 10 b)) (str/trimr (.toString out StandardCharsets/ISO_8859_1))
              (< 8192 (.size out)) (throw (ex-info "Header too long" {}))
              :else (do (.write out b) (recur)))))))

(defn- unchunked ^bytes [^InputStream in limit]
  (let [out (ByteArrayOutputStream.)]
    (loop []
      (let [size (Long/parseLong (str/trim (first (str/split (read-line! in) #";" 2))) 16)]
        (when (and (pos? size) (< (.size out) limit))
          (.write out (.readNBytes in (int (min size (- limit (.size out))))))
          (when (< (.size out) limit) (read-line! in) (recur)))))
    (.toByteArray out)))

(defn- get!
  "One answer: its `:status`, `:headers` and no more than `limit` bytes of its `:body`."
  [^URI uri accept limit deadline]
  (let [uri (URI. (.toASCIIString uri))
        host (.getHost uri)
        address (first (filter network/public? (InetAddress/getAllByName host)))
        left #(let [ms (- deadline (System/currentTimeMillis))] (if (pos? ms) (int ms) (throw (ex-info "Too slow" {}))))]
    (when-not address (throw (ex-info "Not a public address" {})))
    (with-open [plain (doto (Socket.) (.connect (InetSocketAddress. ^InetAddress address 443) (left)))
                ^SSLSocket socket (.createSocket ^SSLSocketFactory (SSLSocketFactory/getDefault) plain host 443 true)]
      ;; Reading in small pieces could go on forever otherwise.
      (let [watch (doto (Thread/ofVirtual) (.name "link-card"))
            guard (.start watch ^Runnable (fn [] (try (Thread/sleep (long (left))) (.close plain) (catch Exception _ nil))))]
        (try
          (.setSoTimeout socket (left))
          (.setSSLParameters socket (doto (.getSSLParameters socket)
                                      (.setEndpointIdentificationAlgorithm "HTTPS")
                                      (.setServerNames [(SNIHostName. ^String host)])))
          (.startHandshake socket)
          (let [path (str (or (not-empty (.getRawPath uri)) "/") (some->> (.getRawQuery uri) (str "?")))]
            (doto (.getOutputStream socket)
              (.write (.getBytes (str "GET " path " HTTP/1.1\r\nHost: " host "\r\nUser-Agent: Mozilla/5.0 (compatible; Simmis link preview)\r\nAccept: " accept
                                      "\r\nAccept-Encoding: identity\r\nAccept-Language: en\r\nConnection: close\r\n\r\n") StandardCharsets/US_ASCII))
              (.flush)))
          (let [in (BufferedInputStream. (.getInputStream socket))
                status (some->> (read-line! in) (re-find #"^HTTP/1\.[01] ([0-9]{3})") second parse-long)
                headers (into {} (comp (take 100) (take-while seq) (keep #(when-let [[_ k v] (re-matches #"([^:]+):\s*(.*)" %)] [(str/lower-case k) v])))
                              (repeatedly #(read-line! in)))]
            {:status status :headers headers
             :body (if (= "chunked" (some-> (get headers "transfer-encoding") str/lower-case)) (unchunked in limit) (.readNBytes in (int limit)))})
          (finally (.interrupt ^Thread guard)))))))

(defn- web-address
  "An address of the web that may be asked, or nil: https, no other port, no password."
  [text]
  (try (let [uri (URI. text)]
         (when (and (= "https" (some-> (.getScheme uri) str/lower-case)) (.getHost uri) (nil? (.getRawUserInfo uri)) (#{-1 443} (.getPort uri))
                    (<= (count text) 2048))
           uri))
       (catch Exception _ nil)))

(defn- follow! [text accept limit]
  (let [deadline (+ patience (System/currentTimeMillis))]
    (loop [uri (web-address text) left 5]
      (when (and uri (pos? left))
        (let [{:keys [status headers] :as came} (get! uri accept limit deadline)]
          (case (int (or status 0))
            200 (assoc came :uri uri)
            (301 302 303 307 308) (recur (some-> (get headers "location") (->> (.resolve ^URI uri)) str web-address) (dec left))
            nil))))))

;; What a page says of itself

(def ^:private entities {"amp" "&" "lt" "<" "gt" ">" "quot" "\"" "apos" "'" "nbsp" " "})

(defn- plain [text limit]
  (when text
    (let [text (-> (str/replace text #"&(?:#([0-9]{1,7})|#[xX]([0-9a-fA-F]{1,6})|([a-z]{2,6}));"
                                (fn [[all dec hex name]]
                                  (or (when-let [n (cond dec (parse-long dec) hex (Long/parseLong hex 16))]
                                        (when (and (Character/isValidCodePoint n) (< 31 n)) (String. (Character/toChars n))))
                                      (get entities name) all)))
                   (str/replace #"[\s\p{Cntrl}\u202a-\u202e\u2066-\u2069]+" " ") str/trim)]
      (not-empty (if (< limit (count text)) (str (subs text 0 limit) "…") text)))))

(defn- attributes [tag]
  (into {} (for [[_ k a b c] (re-seq #"([a-zA-Z:-]+)\s*=\s*(?:\"([^\"]*)\"|'([^']*)'|([^\s\"'>]+))" tag)] [(str/lower-case k) (or a b c)])))

(defn described
  "Title, site, text and address of a picture from the HTML of the page at `uri`."
  [^URI uri html]
  (let [metas (reduce (fn [found tag]
                        (let [{:strs [property name content]} (attributes tag) k (some-> (or property name) str/lower-case)]
                          (cond-> found (and k content (not (contains? found k))) (assoc k content))))
                      {} (take 300 (re-seq #"(?is)<meta\s[^>]{1,4000}>" html)))
        of #(some (comp not-empty metas) %)]
    {:title (plain (or (of ["og:title" "twitter:title"]) (second (re-find #"(?is)<title[^>]{0,200}>([^<]{1,1000})" html))) 200)
     :text (plain (of ["og:description" "twitter:description" "description"]) 300)
     :site (or (plain (of ["og:site_name"]) 60) (.getHost uri))
     :picture (some-> (of ["og:image:secure_url" "og:image" "twitter:image"]) (plain 2048)
                      (as-> address (try (str (.resolve uri ^String address)) (catch Exception _ nil))))}))

(defn- charset [content-type]
  (try (Charset/forName (or (second (re-find #"(?i)charset=\"?([\w-]+)" (or content-type ""))) "UTF-8")) (catch Exception _ StandardCharsets/UTF_8)))

(defn- starts? [^bytes bytes & signature]
  (and (<= (count signature) (alength bytes)) (every? true? (map #(= (unchecked-byte %1) %2) signature bytes))))

(defn- picture!
  "A picture as an address with its data, if it is one that browsers show without running anything."
  [address]
  (when-let [{:keys [^bytes body]} (try (follow! address "image/webp,image/png,image/jpeg,image/gif" (inc max-picture)) (catch Exception _ nil))]
    (when-let [mime (cond (< max-picture (alength body)) nil
                          (starts? body 0xff 0xd8 0xff) "image/jpeg"
                          (starts? body 0x89 0x50 0x4e 0x47) "image/png"
                          (starts? body 0x47 0x49 0x46 0x38) "image/gif"
                          (and (starts? body 0x52 0x49 0x46 0x46) (= "WEBP" (String. body 8 4 StandardCharsets/US_ASCII))) "image/webp")]
      (str "data:" mime ";base64," (.encodeToString (java.util.Base64/getEncoder) body)))))

(defn video
  "The ID of the video that an address of YouTube leads to, or nil."
  [text]
  (when-let [uri (web-address text)]
    (let [host (str/replace (str/lower-case (.getHost uri)) #"^(www|m|music)\." "") path (or (.getPath uri) "")]
      (second (case host
                "youtu.be" (re-matches #"/([\w-]{11})/?" path)
                ("youtube.com" "youtube-nocookie.com")
                (or (re-matches #"/(?:shorts|live|embed)/([\w-]{11})/?" path)
                    (when (= "/watch" path) (re-find #"(?:^|&)v=([\w-]{11})(?:&|$)" (or (.getRawQuery uri) ""))))
                nil)))))

(defn read!
  "The card of an address, or nil if it has none."
  [address]
  (if-let [id (video address)]
    (when-let [{:keys [body]} (follow! (str "https://www.youtube.com/oembed?format=json&url=" (URLEncoder/encode (str "https://www.youtube.com/watch?v=" id) "UTF-8"))
                                       "application/json" 65536)]
      (let [{:keys [title author_name]} (json/read-value ^bytes body json/keyword-keys-object-mapper)]
        {:title (plain title 200) :text (plain author_name 100) :site "YouTube" :video id
         :image (picture! (str "https://i.ytimg.com/vi/" id "/hqdefault.jpg"))}))
    (when-let [{:keys [uri headers body]} (follow! address "text/html" max-page)]
      (when (re-find #"(?i)^(text/html|application/xhtml)" (get headers "content-type" ""))
        (let [{:keys [title picture] :as card} (described uri (String. ^bytes body ^Charset (charset (get headers "content-type"))))]
          (when title
            (let [image (some-> picture picture!)] (cond-> (dissoc card :picture) image (assoc :image image)))))))))

;; Kept for all readers

(def ^:private kept 200)
(def ^:private lasts 86400000)

(defn cards
  "A function from an address to its card, or to {} if it has none, that asks
   for each address once a day, or again after `kept` others."
  ([] (cards read!))
  ([read!]
   (let [found (atom {}) slots (Semaphore. 8)
         now #(System/currentTimeMillis)
         ask! (fn [address]
                (delay (or (when (.tryAcquire slots patience java.util.concurrent.TimeUnit/MILLISECONDS)
                             (try (read! address) (catch Exception _ nil) (finally (.release slots))))
                           {})))]
     (fn [address]
       (let [at (now)
             entry (get-in (swap! found (fn [m]
                                          (if (< at (+ lasts (get-in m [address :at] 0))) m
                                            (into {address {:at at :card (ask! address)}}
                                                  (take (dec kept) (sort-by (comp - :at val) (dissoc m address)))))))
                           [address :card])]
         @entry)))))
