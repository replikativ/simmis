(ns is.simm.desktop.server
  "Loopback host for one fictional team. Credentials, grants and
   application effects belong to the host. The browser submits commands."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.model.providers :as providers]
            [dvergr.audio.stt :as stt]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.bootstrap :as bootstrap]
            [is.simm.desktop.books :as books]
            [is.simm.desktop.sync.channel :as channel]
            [is.simm.desktop.sync.directory-replica :as replica]
            [is.simm.desktop.intake :as intake]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.rooms :as rooms]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.meeting :as meeting]
            [is.simm.desktop.attendance :as attendance]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.sync.excerpt :as excerpt]
            [jsonista.core :as json])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.util.concurrent Executors]))

(defn- asset [uri]
  (case uri
    "/" ["text/html" "index.html"]
    "/js/worker.js" ["application/javascript" "target/directory/worker.js"]
    "/word-editor.html" ["text/html" "word-editor.html"]
    "/word-editor.js" ["application/javascript" "target/word-editor.js"]
    "/word-editor.css" ["text/css" "node_modules/@docx-editor.dev/core/dist/editor.css"]
    "/docx-preview.html" ["text/html" "docx-preview.html"]
    "/docx-preview-frame.js" ["application/javascript" "docx-preview-frame.js"]
    "/vendor/docx/jszip.min.js" ["application/javascript" "node_modules/jszip/dist/jszip.min.js"]
    "/vendor/docx/docx-preview.min.js" ["application/javascript" "node_modules/docx-preview/dist/docx-preview.min.js"]
    "/logo.png" ["image/png" "logo.png"]
    "/main.css" ["text/css" "base.css"]
    "/fonts/space-grotesk.woff2" ["font/woff2" "fonts/space-grotesk.woff2"]
    "/fonts/ibm-plex-sans.woff2" ["font/woff2" "fonts/ibm-plex-sans.woff2"]
    "/fonts/LICENSE.txt" ["text/plain" "fonts/LICENSE.txt"]
    "/shell.css" ["text/css" "shell.css"]
    (when (re-matches #"/js/(?:cljs-runtime/)?[\w.-]+\.js" uri)
      ["application/javascript" (str (if (Boolean/getBoolean "simmis.watch") "target/watch" "target") uri)])))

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
  ;; Reserve envelope space for a 1 MiB base64 file upload.
  (let [limit (+ 16384 1398104)
        body (.readNBytes (.getRequestBody exchange) (inc limit))]
    (when (<= (alength body) limit)
      (try (if (json? exchange) (json/read-value body mapper)
               (edn/read-string (String. body StandardCharsets/UTF_8)))
           (catch Exception _ nil)))))

(defn- generation [{:keys [state]} actor]
  (access/epoch @state actor))

(defn- active [{:keys [sessions] :as host} token]
  (let [{:keys [actor until epoch] :as session} (get @sessions token)]
    (when (and session (< (System/currentTimeMillis) until)
               (= epoch (generation host actor)) (ops/can? host actor :signed-in))
      session)))

(defn- login! [{:keys [accounts sessions dev-reviewer] :as host} data]
  (when-let [{:keys [actor name]}
             (if (and dev-reviewer (= data {:dev-reviewer dev-reviewer}))
               (first accounts)
               (some #(when (= data (select-keys % [:email :password])) %) accounts))]
    (when (ops/can? host actor :signed-in)
      (let [id (str (random-uuid))
            now (System/currentTimeMillis)]
        (swap! sessions (fn [m] (assoc (into {} (filter #(> (:until (val %)) now) m))
                                       (str "Bearer " id)
                                       {:actor actor :until (+ now 28800000) :epoch (generation host actor)
                                        :mcp (mcp/session host actor)})))
        {:token id :actor actor :name name}))))

(defn- snapshot [host actor data cursor]
  (let [{:keys [rooms] :as roster} (ops/invoke! host actor :rooms {})
        roster (update roster :directory
                       #(mapv (fn [entry] (cond-> entry
                                            (:meeting host) (assoc :meeting? true)
                                            (:captions? host) (assoc :captions? true)
                                            (:narrate host) (assoc :narration? true))) %))
        requested-docs (set (take 32 (when (vector? (:documents data)) (:documents data))))
        documents (into {} (for [{room :id :keys [memories]} (:directory roster)
                                 {:keys [id generation native?]} memories
                                 :let [key [room id generation]]
                                 :when (and (not native?) (requested-docs key))]
                             [key (ops/invoke! host actor :document
                                               {:room room :memory id :generation generation})]))
        browsers (into {} (for [[pane request] (concat (take 3 (when (map? (:browsers data)) (:browsers data)))
                                                     (take 16 (when (map? (:rail data)) (:rail data))))
                                 :when (and (string? pane) (map? request)
                                            (or (not (contains? (:rail data) pane))
                                                (and (or (:folder request) (:search request))
                                                     (not (:path request)))))]
                             (let [cmd (cond-> request
                                         (:path request) (assoc :focused true)
                                         (get (:heads data) pane) (assoc :if-head (get (:heads data) pane)))]
                               [pane {:request request
                                      :data (if (and (:replicate? data) (contains? (:rail data) pane))
                                              (replica/observe host actor cmd)
                                              (ops/invoke! host actor :files cmd))}])))
        pages (into {} (for [[pane request] (take 3 (when (map? (:windows data)) (:windows data)))
                             :when (and (string? pane) (map? request) (some #{(:room request)} rooms))]
                         [pane {:request request :data (ops/invoke! host actor :workspace request)}]))
        requested (when (vector? (:rooms data)) (set (:rooms data)))
        loaded (into {} (for [room rooms :when (contains? requested room)]
                          [room (ops/invoke! host actor :workspace {:room room})]))]
    (cond-> (merge roster (when (some #{"team"} rooms) (ops/invoke! host actor :list (select-keys data [:after])))
                   (hash-map :documents documents :browsers browsers :pages pages
                   :cursor cursor :loaded loaded :membership-revision (access/revision @(:state host) actor)
                   :actions (mapv :name (ops/available-tools host actor))))
      (map? (:accounting data))
      (assoc :accounting {:request (:accounting data) :data (ops/invoke! host actor :book-report (:accounting data))})
      (map? (:briefing data))
      (assoc :briefing {:request (:briefing data) :data (ops/invoke! host actor :briefing (:briefing data))})
      (map? (:search data))
      (assoc :search {:request (:search data) :data (ops/invoke! host actor :search (:search data))})
      (and (map? (:activity data))
           (#{:calendar :wiki-history :message-history :run-history :file-history} (get-in data [:activity :op])))
      (assoc :activity (let [{:keys [op] :as request} (:activity data)]
                         {:request request :data (ops/invoke! host actor op (dissoc request :op))}))
      (and (map? (:simulation data))
           (#{:experiment-history :scorecard :study :evaluation-report :shop-study} (get-in data [:simulation :op])))
      (assoc :simulation (let [{:keys [op] :as request} (:simulation data)]
                           {:request request :data (ops/invoke! host actor op (dissoc request :op))}))
      (:study? data) (assoc :study (ops/invoke! host actor :study {})
                            :evaluation (ops/invoke! host actor :scorecard
                                                    (cond-> {:room "studio"}
                                                      (:scorecard-id data) (assoc :id (:scorecard-id data))))))))

(defn- api! [{:keys [state sessions streams] :as host} ^HttpExchange exchange uri]
  (let [token (.getFirst (.getRequestHeaders exchange) "Authorization")
        stream (get streams (:actor (get @sessions token)))
        data (payload exchange)
        version #(vector (ops/directory-version host)
                         (access/revision @state (:actor (get @sessions token))))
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
              (vreset! cut (version))
              (snapshot host actor data cursor)))))
      :else
      (respond
        (locking state
          (when-let [{:keys [actor mcp]} (active host token)]
            (let [result (case uri
                           "/meeting" (attendance/presence! (:leases host) (:signal! host) token actor
                                                         (:rooms (ops/invoke! host actor :rooms {}))
                                                         (:meeting host) (get (:people host) actor) data)
                           "/preview" (excerpt/read-target (partial ops/invoke! host actor) data)
                           "/directory" (replica/read! host actor data)
                           "/command" (ops/invoke! host actor (:op data) (dissoc data :op))
                           "/mcp" (mcp/handle! mcp data)
                           {:error :invalid})]
              (vreset! cut (version))
              result)))))))

(defn- local-narrator []
  ;; The Dvergr speech chain tries hosted services first. Do not offer
  ;; local-only narration if the host could route microphone audio there.
  (when (and (not (System/getenv "GROQ_API_KEY")) (not (System/getenv "OPENAI_API_KEY"))
             (some-> (System/getenv "DVERGR_WHISPER_SCRIPT") io/file .isFile))
    (let [slot (java.util.concurrent.Semaphore. 1)]
      (fn [stream]
        (if-not (.tryAcquire slot)
          {:error :busy}
          (try
            (let [audio (.readNBytes ^java.io.InputStream stream 4194305)]
              (if (<= 1 (alength audio) 4194304)
                {:text (stt/transcribe {:mime "audio/webm" :bytes audio})}
                {:error :limit}))
            (finally (.release slot))))))))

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
        (and (= method "POST") (= uri "/narration") (:narrate host)
             (= (str "http://" authority) (.getFirst headers "Origin"))
             (= "audio/webm" (.getFirst headers "Content-Type")))
        (let [token (.getFirst headers "Authorization")]
          (if-not (active host token)
            (reply! exchange 401 {})
            (let [result ((:narrate host) (.getRequestBody exchange))]
              (if (active host token) (reply! exchange 200 result) (reply! exchange 401 {})))))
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
    (let [host (cond-> host
                 (= "1" (System/getenv "SIMMIS_DIRECTORY_REPLICAS")) (assoc :directory-cache (atom {})))
          server (HttpServer/create (InetSocketAddress. "127.0.0.1" (int port)) 32)]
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
        luna? (= "1" (System/getenv "SIMMIS_STUDIO_LUNA"))
        model-ids (turn/configured-models)
        preferences (some-> (System/getenv "SIMMIS_AGENT_MODELS") edn/read-string)
        _ (when-not (or (nil? preferences)
                        (and (map? preferences)
                             (every? (set agents/personas) (keys preferences))
                             (every? string? (vals preferences))))
            (throw (ex-info "Expected persona to model map" {})))
        grants (some-> (System/getenv "SIMMIS_ROOM_GRANTS") edn/read-string)
        ;; Bind on the opening thread, including registry virtual threads.
        ;; Only the two demo rooms receive an implicit initial allowance.
        shop-study (when-let [path (System/getenv "SIMMIS_SHOP_STUDY")]
                     ((requiring-resolve 'is.simm.shop.installation/load-study) path))
        comparisons (when-let [path (System/getenv "SIMMIS_STUDIO_COMPARISON")]
                      (ops/comparisons (edn/read-string (slurp path))))
        runtime (atom nil)
        drive! (fn [desk id clock] (when-let [root @runtime] (ops/drive-wiki! root desk id clock)))
        with-desk (fn [key control run owner people dispatch! notify! ready! & [policy]]
                    (binding [turn/*preferences* preferences
                              allowance/*grants* (when key
                                                   (get grants key (when-not (#{:studio :personal} key) [])))
                              turn/*extra-models* (if key model-ids [])
                              turn/*personal?* (= :personal key)
                              turn/*live?* (and key luna?)]
                      (ops/with-workspace control run owner people dispatch! notify! ready!
                                          (assoc policy :drive-wiki! drive!))))
        personal (into {} (map (fn [actor] [actor (agents/personal actor)])) (keys people))
        workflow (intake/workflow-id (parse-uuid owner))
        notify! #(run! channel/invalidate! (vals streams))
        private! #(channel/invalidate! (get streams owner))]
    ;; Dvergr treats a manually populated registry as complete. Discover
    ;; native providers before the first desk registers its rehearsal model.
    (when (or luna? (seq model-ids))
      (providers/ensure-initialized!))
    (ledger/with-profile path
      (fn [control run]
        (intake/with-desks control run true
          (fn [id _] (when (= workflow id) (notify!)))
          (fn [dispatch!]
            (with-desk :team control run owner people dispatch! notify!
              (fn [team]
                (ledger/with-studio path
                  (fn [studio]
                    (let [private-desk (fn [control ready!]
                                         (let [key (if (= (:id control) :desktop-studio) :studio
                                                     (subs (name (:id control)) (count "private-")))]
                                           (with-desk key control nil owner (select-keys people [owner])
                                                      nil private! ready!)))]
                      (private-desk studio
                        (fn [desk]
                          (when (zero? (:agent-version @(:state desk)))
                            (when-not (:receipt (ops/invoke! desk owner :add-agent agents/studio-agent))
                              (throw (ex-info "Studio assistant initialization failed" {}))))
                          (files/with-stores path
                            (fn [file-conn]
                              (let [notes (into {} (map (fn [[actor id]] [id (agents/notes actor)])) personal)
                                    initialize (fn [id room]
                                                 (let [s @(:state desk)
                                                       native (or (notes id) (get-in s [:catalog :rooms id :native]))
                                                       pin (get-in s [:receipts id :starter])]
                                                   (rooms/sourced file-conn id native pin room)))]
                                (rooms/with-registry path private-desk initialize
                                  (fn [registry]
                                    (doseq [[actor id] personal]
                                      ((:install-for! registry) id "My assistants"
                                       (fn [control ready!]
                                         (with-desk (when (= actor owner) :personal)
                                           control nil actor (select-keys people [actor]) nil
                                           #(channel/invalidate! (get streams actor))
                                           (fn [personal-desk]
                                             (when (zero? (:agent-version @(:state personal-desk)))
                                               (when-not (:receipt (ops/invoke! personal-desk actor :add-agent (agents/default-agent actor)))
                                                 (throw (ex-info "Personal assistant initialization failed" {}))))
                                             (ready! personal-desk))
                                           {:limited? (not= actor owner)}))))
                                    (let [catalog (:catalog @(:state desk))]
                                      (doseq [id (:created catalog)]
                                        ((:install! registry) id (get-in catalog [:rooms id :title]))))
                                    (let [book (books/demo owner)
                                          _ (force (:snapshot book))
                                          host (merge (initialize "team" team) registry
                                                      {:personal personal :studio (assoc (initialize "studio" desk) :comparisons comparisons
                                                                                                         :shop-study (when-not (:card shop-study) shop-study))
                                                       :business-book book
                                                       :operator owner :template (bootstrap/prepare!)
                                                       :file-conn file-conn})
                                          host (if (:card shop-study) ((requiring-resolve 'is.simm.shop.installation/install!) host shop-study) host)]
                                      (ops/with-memory-tools host
                                        (fn []
                                          (reset! runtime host)
                                          (try (serve host) (finally (reset! runtime nil))))))))))))))))))))))))

(defn -main [path port]
  (let [account (edn/read-string (slurp (io/file path "account.edn")))
        dev-reviewer (when (= "reviewer" (System/getenv "SIMMIS_DEV_AUTOLOGIN"))
                       (when-not (and (= "intake@example.invalid" (:email account))
                                      (= (:actor account) (str (parse-uuid (:actor account)))))
                         (throw (ex-info "Auto-login requires the fictional reviewer profile" {})))
                       (println "Development auto-login enabled. Local clients have reviewer access.")
                       (:actor account))
        issue (meeting/issuer #(System/getenv %) (:actor account))
        accounts [account (edn/read-string (slurp (io/file path "colleague.edn")))]
        streams (into {} (map (fn [{:keys [actor]}] [actor (channel/stream)]) accounts))
        stop (promise)
        closed (promise)]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable (fn [] (deliver stop true) @closed)))
    (try
      (with-team path accounts streams
        (fn [workspace]
          (let [inbox (when issue (System/getenv "SIMMIS_TRANSCRIPTS_DIR"))
                leases (atom {})
                sessions (atom {})
                signal! (partial ops/call-presence! workspace)
                expire! (when issue #(locking (:state workspace)
                                       (attendance/expire! leases signal! (fn [token] (get @sessions token)))))
                receive! (partial ops/receive-meeting! workspace (partial meeting/conference-id (:actor account)))]
            (with-open [watcher (meeting/watch! inbox receive! expire!)]
              (serve! (assoc workspace :meeting issue :narrate (local-narrator) :captions? (some? inbox)
                             :accounts accounts :dev-reviewer dev-reviewer :leases leases :signal! signal! :sessions sessions :streams streams)
                      (parse-long port)
                      (fn [bound]
                        (println (str "Simmis desktop ready at http://127.0.0.1:" bound "/"))
                        (flush)
                        @stop))))))
      (println "Simmis desktop closed")
      (flush)
      (finally (deliver closed true)))))
