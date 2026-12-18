(ns is.simm.desktop.server
  "Loopback host for one fictional team. Credentials, grants and
   application effects belong to the host. The browser submits commands."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [is.simm.desktop.channel :as channel]
            [is.simm.desktop.intake :as intake]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.rooms :as rooms]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.model-turn :as turn]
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
  ;; JSON may escape a single byte as six characters. Reserve envelope
  ;; space in addition to the file writer's decoded UTF-8 limit.
  (let [limit (+ 16384 (* 6 32768))
        body (.readNBytes (.getRequestBody exchange) (inc limit))]
    (when (<= (alength body) limit)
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

(defn- login! [{:keys [accounts sessions dev-reviewer] :as host} data]
  (when-let [{:keys [actor name]}
             (if (and dev-reviewer (= data {:dev-reviewer dev-reviewer}))
               (first accounts)
               (some #(when (= data (select-keys % [:email :password])) %) accounts))]
    (when (ops/can? host actor :read)
      (let [id (str (random-uuid))
            now (System/currentTimeMillis)]
        (swap! sessions (fn [m] (assoc (into {} (filter #(> (:until (val %)) now) m))
                                       (str "Bearer " id)
                                       {:actor actor :until (+ now 28800000) :epoch (generation host actor)
                                        :mcp (mcp/session host actor)})))
        {:token id :actor actor :name name}))))

(defn- snapshot [host actor data cursor]
  (let [{:keys [rooms] :as roster} (ops/invoke! host actor :rooms {})
        requested-docs (set (take 32 (when (vector? (:documents data)) (:documents data))))
        documents (into {} (for [{room :id :keys [memories]} (:directory roster)
                                 {:keys [id generation read-only?]} memories
                                 :let [key [room id generation]]
                                 :when (and read-only? (requested-docs key))]
                             [key (ops/invoke! host actor :document
                                               {:room room :memory id :generation generation})]))
        browsers (into {} (for [[pane request] (concat (take 3 (when (map? (:browsers data)) (:browsers data)))
                                                     (take 16 (when (map? (:rail data)) (:rail data))))
                                 :when (and (string? pane) (map? request)
                                            (or (not (contains? (:rail data) pane))
                                                (and (or (:folder request) (:search request))
                                                     (not (:path request)))))]
                             [pane {:request request
                                    :data (ops/invoke! host actor :files
                                                       (cond-> request
                                                         (:path request) (assoc :focused true)
                                                         (get (:heads data) pane)
                                                         (assoc :if-head (get (:heads data) pane))))}]))
        pages (into {} (for [[pane request] (take 3 (when (map? (:windows data)) (:windows data)))
                             :when (and (string? pane) (map? request) (some #{(:room request)} rooms))]
                         [pane {:request request :data (ops/invoke! host actor :workspace request)}]))
        requested (when (vector? (:rooms data)) (set (:rooms data)))
        loaded (into {} (for [room rooms :when (contains? requested room)]
                          [room (ops/invoke! host actor :workspace {:room room})]))]
    (cond-> (merge roster (ops/invoke! host actor :list (select-keys data [:after]))
                   (hash-map :documents documents :browsers browsers :pages pages
                   :cursor cursor :loaded loaded
                   :actions (mapv :name (ops/available-tools host actor))))
      (:study? data) (assoc :study (ops/invoke! host actor :study {})
                            :evaluation (ops/invoke! host actor :scorecard
                                                    (cond-> {:room "studio"}
                                                      (:scorecard-id data) (assoc :id (:scorecard-id data))))))))

(defn- api! [{:keys [state sessions streams] :as host} ^HttpExchange exchange uri]
  (let [token (.getFirst (.getRequestHeaders exchange) "Authorization")
        stream (get streams (:actor (get @sessions token)))
        data (payload exchange)
        version #(ops/directory-version host)
        cut (volatile! nil)
        respond (fn [result]
                  ;; Serialize before the final policy check. Never hold the
                  ;; admission monitor during a potentially blocking socket write.
                  (let [[mime body] (encode exchange result)]
                    (case (locking state
                            (cond (not (active host token)) :expired
                                  (and @cut (not= @cut (version))) :changed
                                  :else :ok))
                      :ok (respond! exchange 200 mime body)
                      :changed (reply! exchange 200
                                       (if (= uri "/mcp")
                                         {:jsonrpc "2.0" :id (:id data)
                                          :error {:code -32000 :message "Directory changed"}}
                                         {:error :changed}))
                      :expired (reply! exchange 401 {:error :signed-out}))))]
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
              (when (= actor (:owner host)) (vreset! cut (version)))
              (snapshot host actor data cursor)))))
      :else
      (respond
        (locking state
          (when-let [{:keys [actor mcp]} (active host token)]
            (when (and (= actor (:owner host))
                       (or (#{:rooms :document :files :knowledge} (:op data))
                           (#{"simmis_rooms" "simmis_document" "simmis_files" "simmis_knowledge"} (get-in data [:params :name]))))
              (vreset! cut (version)))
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
              (if (and (= uri "/") (:dev-reviewer host))
                (respond! exchange 200 mime
                          (.getBytes (str/replace-first (slurp file :encoding "UTF-8") "<head>"
                                                        (str "<head><meta name=\"dev-reviewer\" content=\""
                                                             (:dev-reviewer host) "\">"))
                                     StandardCharsets/UTF_8))
                (respond! exchange 200 mime (Files/readAllBytes (.toPath file))))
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
          (run! channel/invalidate! (vals (:streams host)))
          (.stop server 0)
          (.shutdownNow executor))))))

(defn- with-team [path accounts streams serve]
  (let [owner (:actor (first accounts))
        people (into {} (map (juxt :actor :name) accounts))
        model-ids (turn/configured-models)
        preferences (some-> (System/getenv "SIMMIS_AGENT_MODELS") edn/read-string)
        _ (when-not (or (nil? preferences)
                        (and (map? preferences)
                             (every? (set agents/personas) (keys preferences))
                             (every? string? (vals preferences))))
            (throw (ex-info "Expected persona to model map" {})))
        grants (some-> (System/getenv "SIMMIS_ROOM_GRANTS") edn/read-string)
        personal (into {} (map (fn [actor] [actor (agents/personal actor)])) (keys people))
        workflow (intake/workflow-id (parse-uuid owner))
        notify! #(run! channel/invalidate! (vals streams))
        private! #(channel/invalidate! (get streams owner))]
    (ledger/with-profile path
      (fn [control run]
        (intake/with-desks control run true
          (fn [id _] (when (= workflow id) (notify!)))
          (fn [dispatch!]
            (ops/with-workspace control run owner people dispatch! notify!
              (fn [team]
                (ledger/with-studio path
                  (fn [studio]
                    (let [with-desk #(ops/with-workspace %1 nil owner (select-keys people [owner]) nil private! %2)]
                      (binding [turn/*preferences* preferences
                                allowance/*grants* (:studio grants)
                                turn/*extra-models* model-ids
                                turn/*live?* (= "1" (System/getenv "SIMMIS_STUDIO_LUNA"))]
                        (with-desk studio
                          (fn [desk]
                            (when (zero? (:agent-version @(:state desk)))
                              (when-not (:receipt (ops/invoke! desk owner :add-agent agents/studio-agent))
                                (throw (ex-info "Studio assistant initialization failed" {}))))
                            (rooms/with-registry path with-desk
                              (fn [registry]
                                (doseq [[actor id] personal]
                                  ((:install-for! registry) id "My assistants"
                                   (fn [control ready!]
                                     (binding [turn/*preferences* preferences
                                               allowance/*grants* (:personal grants)
                                               turn/*extra-models* (if (= actor owner) model-ids [])
                                               turn/*personal?* (= actor owner)
                                               turn/*live?* (and (= actor owner) (= "1" (System/getenv "SIMMIS_STUDIO_LUNA")))]
                                     (ops/with-workspace control nil actor (select-keys people [actor]) nil
                                       #(channel/invalidate! (get streams actor))
                                       (fn [personal-desk]
                                         (when (zero? (:agent-version @(:state personal-desk)))
                                           (when-not (:receipt (ops/invoke! personal-desk actor :add-agent (agents/default-agent actor)))
                                             (throw (ex-info "Personal assistant initialization failed" {}))))
                                         (ready! (assoc personal-desk :limited? (not= actor owner)))))))))
                                (let [catalog (:catalog @(:state desk))]
                                  (doseq [id (:created catalog)]
                                    ((:install! registry) id (get-in catalog [:rooms id :title]))))
                                (files/with-stores path
                                  (fn [file-conn]
                                    (let [host (merge (rooms/sourced path "team" team) registry
                                                      {:personal personal :studio (rooms/sourced path "studio" desk)
                                                       :file-conn file-conn})]
                                      (ops/with-memory-tools host #(serve host)))))))))))))))))))))

(defn -main [path port]
  (let [account (edn/read-string (slurp (io/file path "account.edn")))
        dev-reviewer (when (= "reviewer" (System/getenv "SIMMIS_DEV_AUTOLOGIN"))
                       (when-not (and (= "intake@example.invalid" (:email account))
                                      (= (:actor account) (str (parse-uuid (:actor account)))))
                         (throw (ex-info "Auto-login requires the fictional reviewer profile" {})))
                       (println "Development auto-login enabled. Local clients have reviewer access.")
                       (:actor account))
        accounts [account (edn/read-string (slurp (io/file path "colleague.edn")))]
        streams (into {} (map (fn [{:keys [actor]}] [actor (channel/stream)]) accounts))
        stop (promise)
        closed (promise)]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable (fn [] (deliver stop true) @closed)))
    (try
      (with-team path accounts streams
        (fn [workspace]
          (serve! (assoc workspace :accounts accounts :dev-reviewer dev-reviewer :sessions (atom {}) :streams streams)
                  (parse-long port)
                  (fn [bound]
                    (println (str "Simmis desktop ready at http://127.0.0.1:" bound "/"))
                    (flush)
                    @stop))))
      (println "Simmis desktop closed")
      (flush)
      (finally (deliver closed true)))))
