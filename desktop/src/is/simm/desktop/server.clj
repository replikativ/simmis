(ns is.simm.desktop.server
  "Loopback host for one fictional workspace. Credentials, grants and
   application effects belong to the host. The browser submits commands."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [is.simm.desktop.channel :as channel]
            [is.simm.desktop.intake :as intake])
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

(defn- reply! [exchange code data]
  (respond! exchange code "application/edn; charset=utf-8"
            (.getBytes (pr-str data) StandardCharsets/UTF_8)))

(defn- payload [^HttpExchange exchange]
  (let [body (.readNBytes (.getRequestBody exchange) 65537)]
    (when (<= (alength body) 65536)
      (try (edn/read-string (String. body StandardCharsets/UTF_8))
           (catch Exception _ nil)))))

(defn- active? [sessions token]
  (< (System/currentTimeMillis) (get @sessions token 0)))

(defn- api! [{:keys [account sessions stream dispatch!]} ^HttpExchange exchange uri]
  (let [token (.getFirst (.getRequestHeaders exchange) "Authorization")
        {:keys [actor name]} account
        data (payload exchange)]
    (cond
      (not (map? data)) (reply! exchange 400 {:error :invalid})
      (= uri "/login")
      (if (= (select-keys account [:email :password]) data)
        (let [id (str (random-uuid))
              now (System/currentTimeMillis)]
          (swap! sessions (fn [m] (assoc (into {} (filter #(> (val %) now) m))
                                         (str "Bearer " id) (+ now 28800000))))
          (reply! exchange 200 {:token id :actor actor :name name}))
        (reply! exchange 401 {:error :login}))
      (not (active? sessions token)) (reply! exchange 401 {:error :signed-out})
      (= uri "/logout")
      (do (swap! sessions dissoc token)
          (channel/invalidate! stream)
          (reply! exchange 200 {}))
      :else
      (let [result (case uri
                     "/observe" (channel/observe! stream (:cursor data) 20000
                                                  #(dispatch! actor (cond-> {:op :list}
                                                                      (some? (:after data))
                                                                      (assoc :after (:after data)))))
                     "/command" (if (case (:op data)
                                      :assess (string? (:event data))
                                      :decide (string? (:command data))
                                      false)
                                  (dispatch! actor data)
                                  {:error :invalid})
                     {:error :invalid})]
        (if (active? sessions token)
          (reply! exchange 200 result)
          (reply! exchange 401 {:error :signed-out}))))))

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
             (= "application/edn" (.getFirst headers "Content-Type")))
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
        stream (channel/stream)
        workflow (intake/workflow-id (parse-uuid (:actor account)))
        stop (promise)
        closed (promise)]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable (fn [] (deliver stop true) @closed)))
    (try
      (intake/with-host path true
        (fn [id _] (when (= workflow id) (channel/invalidate! stream)))
        (fn [dispatch!]
          (serve! {:account account :sessions (atom {}) :stream stream :dispatch! dispatch!}
                  (parse-long port)
                  (fn [bound]
                    (println (str "Simmis desktop ready at http://127.0.0.1:" bound "/"))
                    (flush)
                    @stop))))
      (println "Simmis desktop closed")
      (flush)
      (finally (deliver closed true)))))
