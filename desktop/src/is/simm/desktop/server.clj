(ns is.simm.desktop.server
  "Loopback host for one fictional team. Credentials, grants and
   application effects belong to the host. The browser submits commands."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [is.simm.desktop.channel :as channel]
            [is.simm.desktop.intake :as intake]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.operations :as ops]
            [jsonista.core :as json])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.util.concurrent Executors]))

(defn- asset [uri]
  (case uri
    "/" ["text/html" "index.html"]
    "/logo.png" ["image/png" "../public/logo.png"]
    "/main.css" ["text/css" "../public/main.css"]
    "/shell.css" ["text/css" "shell.css"]
    (when (re-matches #"/js/(?:cljs-runtime/)?[\w.-]+\.js" uri)
      ["application/javascript" (str "target" uri)])))

(defn- respond! [^HttpExchange exchange status mime ^bytes body]
  (let [headers (.getResponseHeaders exchange)]
    (.set headers "Content-Type" mime)
    (.set headers "X-Content-Type-Options" "nosniff")
    (.set headers "Cache-Control" "no-store")
    (.sendResponseHeaders exchange status (alength body))
    (.write (.getResponseBody exchange) body)))

(def mapper (json/object-mapper {:decode-key-fn true}))

(defn- json? [^HttpExchange exchange]
  (= "application/json" (.getFirst (.getRequestHeaders exchange) "Content-Type")))

(defn- encode [exchange data]
  (if (json? exchange)
    ["application/json" (json/write-value-as-bytes data)]
    ["application/edn; charset=utf-8" (.getBytes (pr-str data) StandardCharsets/UTF_8)]))

(defn- reply! [exchange code data]
  (let [[mime body] (encode exchange data)]
    (respond! exchange code mime body)))

(defn- payload [^HttpExchange exchange]
  (let [body (.readNBytes (.getRequestBody exchange) 65537)]
    (when (<= (alength body) 65536)
      (try (if (json? exchange) (json/read-value body mapper)
               (edn/read-string (String. body StandardCharsets/UTF_8)))
           (catch Exception _ nil)))))

(defn- generation [{:keys [state owner]} actor]
  (if (= owner actor) 0 (:generation @state)))

(defn- active [{:keys [sessions] :as host} token]
  (let [{:keys [actor until epoch] :as session} (get @sessions token)]
    (when (and session (< (System/currentTimeMillis) until)
               (= epoch (generation host actor)) (ops/can? host actor :read))
      session)))

(defn- login! [{:keys [accounts sessions] :as host} data]
  (when-let [{:keys [actor name]} (some #(when (= data (select-keys % [:email :password])) %) accounts)]
    (when (ops/can? host actor :read)
      (let [id (str (random-uuid))
            now (System/currentTimeMillis)]
        (swap! sessions (fn [m] (assoc (into {} (filter #(> (:until (val %)) now) m))
                                       (str "Bearer " id)
                                       {:actor actor :until (+ now 28800000) :epoch (generation host actor)
                                        :mcp (mcp/session host actor)})))
        {:token id :actor actor :name name}))))

(defn- api! [{:keys [state sessions stream] :as host} ^HttpExchange exchange uri]
  (let [token (.getFirst (.getRequestHeaders exchange) "Authorization")
        data (payload exchange)
        respond (fn [result]
                  ;; Serialize before the final policy check. Never hold the
                  ;; admission monitor during a potentially blocking socket write.
                  (let [[mime body] (encode exchange result)]
                    (if (locking state (active host token))
                      (respond! exchange 200 mime body)
                      (reply! exchange 401 {:error :signed-out}))))]
    (cond
      (not (map? data)) (reply! exchange 400 {:error :invalid})
      (= uri "/login")
      (if-let [result (locking state (login! host data))]
        (reply! exchange 200 result)
        (reply! exchange 401 {:error :login}))
      (not (active host token)) (reply! exchange 401 {:error :signed-out})
      (= uri "/logout")
      (do (locking state (swap! sessions dissoc token))
          (channel/invalidate! stream)
          (reply! exchange 200 {}))
      (= uri "/observe")
      ;; Wait outside admission. Only observe after reacquiring current rights.
      (let [cursor (:cursor (channel/observe! stream (:cursor data) 20000 (constantly {})))]
        (respond
          (locking state
            (when-let [{:keys [actor]} (active host token)]
              (cond-> (assoc (ops/invoke! host actor :list (select-keys data [:after]))
                            :cursor cursor :workspace (ops/invoke! host actor :workspace {})
                            :actions (mapv :name (ops/tools #(ops/can? host actor %))))
                (nil? (:after data)) (assoc :study (ops/invoke! host actor :study {})))))))
      :else
      (respond
        (locking state
          (when-let [{:keys [actor mcp]} (active host token)]
            (case uri
              "/command" (ops/invoke! host actor (:op data) (dissoc data :op))
              "/mcp" (mcp/handle! mcp data)
              {:error :invalid})))))))

(defn- handle! [host ^HttpExchange exchange]
  (let [uri (.getPath (.getRequestURI exchange))
        method (.getRequestMethod exchange)
        headers (.getRequestHeaders exchange)
        authority (str "127.0.0.1:" (.getPort (.getLocalAddress exchange)))]
    (try
      (cond
        (not= authority (.getFirst headers "Host")) (reply! exchange 403 {})
        (= method "GET")
        (if-let [[mime path] (asset uri)]
          (let [file (io/file path)]
            (if (.isFile file)
              (respond! exchange 200 mime (Files/readAllBytes (.toPath file)))
              (reply! exchange 404 {})))
          (reply! exchange 404 {}))
        (and (= method "POST")
             (= (str "http://" authority) (.getFirst headers "Origin"))
             (if (json? exchange) (contains? #{"/login" "/logout" "/mcp"} uri)
               (and (not= uri "/mcp") (= "application/edn" (.getFirst headers "Content-Type")))))
        (api! host exchange uri)
        :else (reply! exchange 403 {}))
      (catch java.io.IOException _ nil)
      (catch InterruptedException _ (.interrupt (Thread/currentThread)))
      (catch Exception e
        (binding [*out* *err*] (println "Desktop request failed" (class e)))
        (reply! exchange 500 {:error :unavailable}))
      (finally (.close exchange)))))

(defn serve! [host port ready!]
  (with-open [executor (Executors/newVirtualThreadPerTaskExecutor)]
    (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" (int port)) 32)]
      (.setExecutor server executor)
      (.createContext server "/" (reify HttpHandler (handle [_ request] (handle! host request))))
      (.start server)
      (try
        (ready! (.getPort (.getAddress server)))
        (finally
          (reset! (:sessions host) {})
          (channel/invalidate! (:stream host))
          (.stop server 0)
          (.shutdownNow executor))))))

(defn -main [path port]
  (let [account (edn/read-string (slurp (io/file path "account.edn")))
        accounts [account (edn/read-string (slurp (io/file path "colleague.edn")))]
        stream (channel/stream)
        workflow (intake/workflow-id (parse-uuid (:actor account)))
        stop (promise)
        closed (promise)]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable (fn [] (deliver stop true) @closed)))
    (try
      (ledger/with-profile path
        (fn [control run]
          (intake/with-desks control run true
            (fn [id _] (when (= workflow id) (channel/invalidate! stream)))
            (fn [dispatch!]
              (ops/with-workspace control run (:actor account) (into {} (map (juxt :actor :name) accounts))
                dispatch! #(channel/invalidate! stream)
                (fn [workspace]
                  (serve! (assoc workspace :accounts accounts :sessions (atom {}) :stream stream)
                          (parse-long port)
                          (fn [bound]
                            (println (str "Simmis desktop ready at http://127.0.0.1:" bound "/"))
                            (flush)
                            @stop))))))))
      (println "Simmis desktop closed")
      (flush)
      (finally (deliver closed true)))))
