(ns is.simm.desktop.server
  "HTTP host of one organization. It listens on loopback only; put a TLS proxy
   in front to serve it elsewhere. Identity comes from the session, never from a
   request, and every answer is cut and checked under the host's fence."
  (:require [is.simm.desktop.camera :as camera]
            [is.simm.desktop.controlled-mail :as controlled-mail]
            [is.simm.desktop.room-connections :as connections]
            [is.simm.desktop.world-tools :as world-tools]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.model.providers :as providers]
            [geschichte.lfs.http :as lfs-http]
            [dvergr.audio.stt :as stt]
            [is.simm.desktop.access :as access]
            [is.simm.desktop.account-mail :as account-mail]
            [is.simm.desktop.accounts :as accounts]
            [is.simm.desktop.sync.channel :as channel]
            [is.simm.desktop.github-credentials :as credentials]
            [is.simm.desktop.google-connection :as google]
            [is.simm.desktop.google-calendar :as google-calendar]
            [is.simm.desktop.calendar-delivery :as calendar-delivery]
            [is.simm.desktop.external-accounts :as external]
            [is.simm.desktop.connectors :as connectors]
            [is.simm.desktop.file-import :as file-import]
            [is.simm.desktop.file-mirror :as file-mirror]
            [is.simm.desktop.mirror-sync :as mirror-sync]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-server :as git-server]
            [is.simm.desktop.git-sync :as git-sync]
            [is.simm.desktop.health :as health]
            [is.simm.desktop.instance :as instance]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.room-client :as client]
            [is.simm.desktop.trusted-review :as review]
            [is.simm.desktop.telegram-media :as media]
            [is.simm.desktop.telegram-store :as telegram-store]
            [is.simm.desktop.link-card :as link-card]
            [is.simm.desktop.links :as links]
            [is.simm.desktop.live :as live]
            [is.simm.desktop.meeting :as meeting]
            [is.simm.desktop.attendance :as attendance]
            [is.simm.desktop.room-calendar :as room-calendar]
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.mail-sync :as mail-sync]
            [is.simm.desktop.mail-delivery :as mail-delivery]
            [is.simm.desktop.sharing :as sharing]
            [is.simm.desktop.speech :as speech]
            [is.simm.desktop.writing-down :as writing-down]
            [is.simm.desktop.screens :as screens]
            [is.simm.desktop.slack :as slack]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.scene-assets :as assets]
            [is.simm.desktop.models :as models]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.programs :as programs]
            [is.simm.desktop.sync.excerpt :as excerpt]
            [jsonista.core :as json]
            [replikativ.logging :as log])
  (:import [com.fasterxml.jackson.databind DeserializationFeature ObjectMapper]
           [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.util.concurrent Executors Semaphore]))

(defn- asset [uri]
  (case uri
    "/" ["text/html" "index.html"]
    "/word-editor.html" ["text/html" "word-editor.html"]
    "/word-editor.js" ["application/javascript" "target/word-editor.js"]
    "/word-editor.css" ["text/css" "node_modules/@docx-editor.dev/core/dist/editor.css"]
    "/docx-preview.html" ["text/html" "docx-preview.html"]
    "/docx-preview-frame.js" ["application/javascript" "docx-preview-frame.js"]
    "/vendor/docx/jszip.min.js" ["application/javascript" "node_modules/jszip/dist/jszip.min.js"]
    "/vendor/docx/docx-preview.min.js" ["application/javascript" "node_modules/docx-preview/dist/docx-preview.min.js"]
    "/scene.html" ["text/html" "scene.html"]
    "/scene-frame.js" ["application/javascript" "scene-frame.js"]
    "/scene-kit.js" ["application/javascript" "scene-kit.js"]
    "/logo.png" ["image/png" "logo.png"]
    "/main.css" ["text/css" "base.css"]
    "/fonts/space-grotesk.woff2" ["font/woff2" "fonts/space-grotesk.woff2"]
    "/fonts/ibm-plex-sans.woff2" ["font/woff2" "fonts/ibm-plex-sans.woff2"]
    "/fonts/LICENSE.txt" ["text/plain" "fonts/LICENSE.txt"]
    "/shell.css" ["text/css" "shell.css"]
    (cond
      (re-matches #"/js/(?:cljs-runtime/)?[\w.-]+\.js" uri)
      ["application/javascript" (str (if (Boolean/getBoolean "simmis.watch") "target/watch" "target") uri)]
      (re-matches #"/vendor/three/three\.(?:module|core)\.min\.js" uri)
      ["application/javascript" (str "node_modules/three/build/" (subs uri 14))]
      (re-matches #"/vendor/three/addons/(?:[a-z]+/)+\w+\.js" uri)
      ["application/javascript" (str "node_modules/three/examples/jsm/" (subs uri 21))])))

(def ^:private scene-policy
  "Code of a scene comes from a Memory. It runs without an origin, and nothing
   that it was told can leave the frame other than through its port."
  (str "sandbox allow-scripts; default-src 'none'; script-src 'self' blob: 'wasm-unsafe-eval' 'sha256-Zkc6nHgiiuWw67aFJ61A5j6lCgXG+LWfMdKFpxs6srI='; "
       "worker-src blob:; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; media-src data: blob:; "
       "connect-src data: blob:; frame-src 'none'; base-uri 'none'; form-action 'none'"))

(defn- page-policy
  "A frame could otherwise carry what it knows to another site by going there."
  []
  (str/trim (str "frame-src 'self' blob: https://www.youtube-nocookie.com " (System/getenv "SIMMIS_JITSI_URL"))))

(defn- policies [uri]
  (cond
    (= uri "/") {"Content-Security-Policy" (page-policy)}
    (= uri "/scene.html") {"Content-Security-Policy" scene-policy}
    ;; Modules are fetched with CORS, and a scene has no origin. Public code.
    (or (= uri "/scene-kit.js") (str/starts-with? uri "/vendor/three/")) {"Access-Control-Allow-Origin" "*"}))

(defn- scene-file
  "What the camera may load, as browsers get it."
  [uri]
  (when (re-matches #"/(?:scene\.html|scene-(?:frame|kit)\.js|vendor/three/.+)" uri)
    (when-let [[mime path] (asset uri)]
      (let [file (io/file path)]
        (when (.isFile file)
          {:headers (assoc (policies uri) "Content-Type" mime) :body (Files/readAllBytes (.toPath file))})))))

(defn- respond! [^HttpExchange exchange status mime ^bytes body]
  (let [headers (.getResponseHeaders exchange)]
    (.set headers "Content-Type" mime)
    (.set headers "X-Content-Type-Options" "nosniff")
    (.set headers "Cache-Control" "no-store")
    (.sendResponseHeaders exchange status (alength body))
    (.write (.getResponseBody exchange) body)))

(defn- send-file!
  "Without having all of it in memory. A file that grows is sent as it was."
  [^HttpExchange exchange mime ^java.io.File file]
  (with-open [in (io/input-stream file)]
    (let [size (.length file) out (.getResponseBody exchange) buffer (byte-array 65536)]
      (doto (.getResponseHeaders exchange)
        (.set "Content-Type" mime) (.set "X-Content-Type-Options" "nosniff") (.set "Cache-Control" "no-store"))
      (.sendResponseHeaders exchange 200 (if (zero? size) -1 size))
      (loop [left size]
        (when (pos? left)
          (let [n (.read in buffer 0 (int (min left (alength buffer))))]
            (when (pos? n) (.write out buffer 0 n) (recur (- left n)))))))))

(def mapper
  ;; Whole numbers as in EDN. The database refuses a 32 bit one for a long.
  (.enable ^ObjectMapper (json/object-mapper {:decode-key-fn true}) DeserializationFeature/USE_LONG_FOR_INTS))

(defn- json? [^HttpExchange exchange]
  (= "application/json" (.getFirst (.getRequestHeaders exchange) "Content-Type")))

(defn- encode [exchange data]
  (if (json? exchange)
    ["application/json" (json/write-value-as-bytes data)]
    ["application/edn; charset=utf-8" (.getBytes (pr-str data) StandardCharsets/UTF_8)]))

(defn- reply! [exchange code data]
  (let [[mime body] (encode exchange data)]
    (respond! exchange code mime body)))

(defn- discard!
  "Read what is left of a request that is refused, without keeping it and up to
   the size of a file. A client that still sends would miss the answer otherwise."
  [^java.io.InputStream in]
  (let [buffer (byte-array 65536)]
    (loop [left contract/max-base64]
      (when (pos? left)
        (let [n (.read in buffer)]
          (when (pos? n) (recur (- left n))))))))

(defn- payload
  "Only someone signed in may send a file."
  [^HttpExchange exchange file?]
  (let [limit (+ 1048576 (if file? contract/max-base64 0))
        in (.getRequestBody exchange)
        body (.readNBytes in (inc limit))]
    (if (< limit (alength body))
      (discard! in)
      (try (if (json? exchange) (json/read-value body mapper)
               (edn/read-string (String. body StandardCharsets/UTF_8)))
           (catch Exception _ nil)))))

(defn- epoch [{:keys [organization]} actor]
  (organization/epoch @organization (parse-uuid actor)))

(defn- active [{:keys [sessions] :as host} token]
  (let [{:keys [actor until] :as session} (get @sessions token)]
    (when (and session (< (System/currentTimeMillis) until)
               (= (:epoch session) (epoch host actor)) (ops/can? host actor :signed-in))
      session)))

(defn- call-membership [{:keys [lookup organization]} actor room]
  (when-let [desk (and (access/id room) (lookup room))]
    (when (access/can? desk actor :read)
      (organization/membership-epoch @organization (access/id room) (access/id actor)))))

(defn- stream-of [{:keys [streams]} actor]
  (or (get @streams actor)
      (get (swap! streams update actor #(or % (channel/stream))) actor)))

(def ^:private session-ms 28800000)

(defn- open-session!
  "Call under the fence with someone whose password was just checked. It may
   have changed since."
  [{:keys [sessions organization] :as host} {:keys [id name password-hash]}]
  (let [actor (str id) token (str (random-uuid)) now (System/currentTimeMillis)]
    (if (and (ops/can? host actor :signed-in) password-hash
             (= password-hash (organization/password-hash @organization id)))
      (do (swap! sessions (fn [m] (assoc (into {} (filter #(> (:until (val %)) now)) m)
                                         (str "Bearer " token)
                                         {:actor actor :until (+ now session-ms) :epoch (epoch host actor)
                                          :roster (atom nil) :mcp (mcp/session host actor)})))
          {:token token :actor actor :name name})
      {:error :login})))

(defn- client-address
  "Where a request came from, as told by the proxy. Only the proxy uses the
   public name, and it appends the address it saw itself. One IPv6 customer
   has many addresses, so those count by network."
  [{:keys [authority]} ^HttpExchange exchange]
  (let [headers (.getRequestHeaders exchange)
        ip (when (and authority (= authority (.getFirst headers "Host")))
             (some-> (last (.get headers "X-Forwarded-For")) (str/split #",") last str/trim))]
    (cond
      (str/blank? ip) nil
      (re-matches #"[0-9a-fA-F:.]*:[0-9a-fA-F:.]*" ip)
      (vec (take 8 (.getAddress (java.net.InetAddress/getByName ip))))
      :else ip)))

(defn- signed-out-elsewhere!
  "Under the fence. Whoever else is signed in with the old password is signed out."
  [{:keys [sessions]} actor token]
  (swap! sessions #(into {} (remove (fn [[t s]] (and (= actor (:actor s)) (not= t token)))) %)))

(defn- tell-of-change! [{:keys [organization account-mail]} id]
  ;; Nobody reads the folder of the server for a mere notice.
  (when (= :mail (:to account-mail))
    (when-let [email (organization/address @organization id)]
      (account-mail/send! account-mail
        {:to email :subject "Your Simmis password was changed"
         :text (str "The password of your account at " (:origin account-mail) " was just changed, and every other browser was signed out.\n\n"
                    "If that was not you, choose “Forgot password?” where you sign in, and tell an admin.\n")}))))

(defn- send-link! [{:keys [account-mail]} by {:keys [name email]} secret]
  (account-mail/send! account-mail
    {:to email :subject "Choose a new password for Simmis"
     :text (str "Hello " name ",\n\n"
                (if by (str by " asked Simmis to send you this link.") "Somebody asked for a new password for your account.")
                " Open it to choose one:\n\n" (:origin account-mail) "/#reset=" secret
                "\n\nIt works once, for one hour. If you do not need it, ignore this message. Your password stays as it is.\n")}))

(defn- forgotten! [{:keys [organization limiter links account-mail] :as host} address data]
  (if-not account-mail
    {:error :unavailable}
    (let [reply (accounts/forgotten! organization limiter links address data (partial send-link! host nil))]
      (cond-> reply (not (:error reply)) (assoc :to (:to account-mail))))))

(defn- offer-reset!
  "An admin has a link sent to somebody. They never see it, since it lets its holder read private rooms."
  [{:keys [organization links account-mail] :as host} actor {:keys [person]}]
  (let [db @organization by (access/id actor) id (access/id person)]
    (cond
      (not (organization/can? db by :manage-people :organization)) {:error :denied}
      (nil? account-mail) {:error :unavailable}
      :else (if-let [secret (accounts/reset-link! organization links id)]
              (let [names (organization/names db)]
                (send-link! host (get names by) {:name (get names id) :email (organization/address db id)} secret)
                {:person person :to (:to account-mail)})
              {:error :limit}))))

(defn- login! [{:keys [organization limiter dev-login fence links] :as host} address uri data]
  ;; Hash before taking the fence.
  (let [person (cond (= uri "/join") (accounts/join! organization data)
                     (= uri "/reset") (accounts/reset-password! organization links data)
                     (and dev-login (= data {:dev-login (:token dev-login)}))
                     (organization/account @organization (:email dev-login))
                     :else (accounts/sign-in organization limiter address data))]
    (if-let [id (:id person)]
      (locking fence
        (when (= uri "/reset")
          (signed-out-elsewhere! host (str id) nil)
          (tell-of-change! host id))
        (open-session! host person))
      person)))

(defn- remember?
  "Whether this browser can stay signed in. The cookie needs the public https address."
  [{:keys [origin]} ^HttpExchange exchange]
  (and (str/starts-with? (or origin "") "https://")
       (= origin (str "https://" (.getFirst (.getRequestHeaders exchange) "Host")))))

(defn- browser-key [^HttpExchange exchange]
  (some->> (.getFirst (.getRequestHeaders exchange) "Cookie")
           (re-find #"(?:^|; *)__Host-simmis-remember=([A-Za-z0-9_-]{20,100})(?:;|$)") second))

;; A link from another site may open the desktop. Only a same-origin
;; POST can resume a session. Other endpoints do not accept the cookie.
(defn- remember! [^HttpExchange exchange key seconds]
  (.set (.getResponseHeaders exchange) "Set-Cookie"
        (str "__Host-simmis-remember=" key "; Secure; HttpOnly; Path=/; SameSite=Lax; Max-Age=" seconds)))

(def ^:private remember-seconds (* 30 24 60 60))

(defn- browser-login!
  "Sign in with a password, and on request stay signed in with this browser. The organization keeps
   that, so it outlives the session and a restart. Tabs of one browser share a session."
  [{:keys [sessions fence organization limiter] :as host} ^HttpExchange exchange data]
  (let [known (organization/digest (browser-key exchange))
        forget! #(when known (organization/forget-browser! organization known) (remember! exchange "" 0))
        as! (fn [token browser] (swap! sessions update (str "Bearer " token) assoc :browser browser))]
    (if (= data {:resume true})
      (locking fence
        (let [{:keys [id name] :as account} (organization/browser-account @organization known)
              open (when account
                     (some (fn [[token {:keys [actor browser]}]]
                             (when (and (= browser known) (= actor (str id)) (active host token)) token)) @sessions))
              {:keys [token] :as reply} (cond open {:token (subs open (count "Bearer ")) :actor (str id) :name name}
                                              account (open-session! host account)
                                              :else {:error :login})]
          (if token (as! token known) (forget!))
          reply))
      (let [{:keys [id password-hash] :as person} (accounts/sign-in organization limiter (client-address host exchange) data)]
        (if-not id
          person
          (locking fence
            (forget!)
            (let [{:keys [token] :as reply} (open-session! host person)]
              (when (and token (true? (:remember data)))
                (let [secret (organization/secret) browser (organization/digest secret)]
                  (when (organization/remember-browser! organization id password-hash browser
                          (java.util.Date. (long (+ (System/currentTimeMillis) (* 1000 remember-seconds)))))
                    (as! token browser)
                    (remember! exchange secret remember-seconds))))
              reply)))))))

(defn- sign-out!
  "End a session, and with it every tab of a browser that stays signed in."
  [{:keys [sessions fence organization]} ^HttpExchange exchange token]
  (locking fence
    (when-let [browser (:browser (get @sessions token))]
      (organization/forget-browser! organization browser)
      (when (= browser (organization/digest (browser-key exchange))) (remember! exchange "" 0))
      (swap! sessions #(into {} (remove (fn [[_ s]] (= browser (:browser s)))) %)))
    (swap! sessions dissoc token)))

(defn- change-password! [{:keys [organization limiter fence] :as host} address token actor data]
  (let [reply (accounts/change-password! organization limiter address (parse-uuid actor) data)]
    (when (:changed reply)
      (locking fence (signed-out-elsewhere! host actor token))
      (tell-of-change! host (parse-uuid actor)))
    reply))

(defn- requested-rooms [data]
  (when (vector? (:rooms data)) (:rooms data)))

(defn- chat-versions
  "Check under admission, including after encoding. Appends wake the next
   poll. Edits, removal and a fenced or replaced delivery invalidate this one."
  [{:keys [lookup]} actor data]
  (let [windows (when (map? (:windows data)) (take 3 (vals (:windows data))))]
    (into {}
          (for [id (distinct (concat (requested-rooms data) (map :room windows)))
                :when (and (string? id) (access/id id))
                :let [{:keys [state delivery] :as desk} (lookup id)]
                :when (and delivery (access/can? desk actor :read))]
            ;; Edits and access changes are serialized by the host fence.
            ;; A worker can independently retire this owner. Sample its
            ;; monotone closed flag last, without waiting on its journal.
            (let [edit (:last-message-change @state)
                  closed? (:closed? delivery)]
              [id [closed? @closed? edit]])))))

(defn- render-snapshot [host actor snapshot]
  ;; Receipt lookup needs the viewer's rendered cards, before compaction.
  (let [{:keys [loaded pages] :as view} (update snapshot :loaded update-vals ops/render-workspace)
        copies (calendar-delivery/copies host actor
                 (concat loaded (for [[_ {:keys [request data]}] pages] [(:room request) data])))]
    (cond-> view copies (assoc-in [:settings :personal :calendar-copies] copies))))

(defn- snapshot [host actor data cursor {:keys [controlled room-pages external access]}]
  (let [{:keys [rooms] :as roster} (ops/invoke! host actor :rooms {})
        roster (update roster :directory
                       #(mapv (fn [entry] (cond-> entry
                                            (:meeting host) (assoc :meeting? true)
                                            (:captions? host) (assoc :captions? true)
                                            (:records-calls? host) (assoc :records-calls? true)
                                            (:hear! host) (assoc :live-speech? true)
                                            (:narrate host) (assoc :narration? true))) %))
        mailbox (mail/settings host actor)
        calendars (when-let [settings (get-in host [:calendars :settings])] (settings actor))
        ;; Only authenticated desktop observations add the owner's private schedule.
        calendar-host (if-let [events (get-in host [:calendars :desktop-events])]
                        (assoc host :room-events (partial events actor)) host)
        accounts (when-let [settings (get-in host [:external-accounts :settings])] (settings actor))
        room-mirrors (when-let [rooms (get-in host [:mirrors :rooms])] (rooms actor))
        mirrors (when-let [settings (get-in host [:mirrors :settings])] (settings actor))
        imports (when-let [settings (get-in host [:imports :settings])] (settings actor))
        connection (connections/settings host actor (:directory roster))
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
                                      :data (cond
                                              (and (:conversations? request) (contains? request :room))
                                              (if (contains? (:rail data) pane) {:error :denied}
                                                  (get controlled pane {:error :denied}))
                                              (:conversations? request)
                                              (mail/observe host actor request (get (:heads data) pane))
                                              (:git? request) (ops/invoke! host actor :git-status (dissoc request :git?))
                                              :else (ops/invoke! host actor :files cmd))}])))
        pages (into {} (for [[pane request] (take 3 (when (map? (:windows data)) (:windows data)))
                             :when (and (string? pane) (map? request) (some #{(:room request)} rooms))]
                         [pane {:request request :data (ops/invoke! host actor :workspace (dissoc request :selection))}]))
        shared (controlled-mail/visible-pages
                (:controlled-mail host)
                (select-keys room-pages
                             (for [[pane {:keys [request data]}] pages
                                   :when (or (nil? (:thread request))
                                             (and (get-in data [:root :source-discussion?])
                                                  (= (:thread request) (get-in data [:root :id]))))]
                               pane)))
        requested (set (requested-rooms data))
        loaded (into {} (for [room rooms :when (contains? requested room)]
                          [room (ops/capture-workspace host actor room)]))]
    (cond-> (merge roster
                   (hash-map :documents documents :browsers browsers :pages pages
                   :cursor cursor :loaded loaded :membership-revision access)
                   (ops/actions host actor))
      shared (assoc :room-mail shared)
      external (assoc :external (connections/response host external))
      connection (assoc-in [:settings :connections] connection)
      (:build host) (assoc :build (:build host))
      calendars (assoc-in [:settings :calendars] calendars)
      accounts (assoc-in [:settings :personal :external-accounts] accounts)
      room-mirrors (assoc-in [:settings :room-mirrors] room-mirrors)
      mirrors (assoc-in [:settings :personal :file-mirrors] mirrors)
      mirrors (assoc-in [:settings :personal :mirror-memories]
                        (into [] (keep (fn [{:keys [id title]}]
                                        (when (organization/private-file-destination @(:organization host)
                                                (parse-uuid actor) (parse-uuid id))
                                          {:id id :title title}))) (:owned roster)))
      imports (assoc-in [:settings :personal :file-imports] imports)
      mailbox (assoc-in [:settings :personal :mail] mailbox)
      mailbox (update :owned into (mail/memories mailbox))
      (map? (:accounting data))
      (assoc :accounting {:request (:accounting data) :data (ops/invoke! host actor :book-report (:accounting data))})
      (map? (:briefing data))
      (assoc :briefing {:request (:briefing data) :data (ops/invoke! host actor :briefing (:briefing data))})
      (map? (:issues data)) (assoc :issues (ops/invoke! host actor :issues {}))
      (map? (:search data))
      (assoc :search {:request (:search data) :data (ops/invoke! host actor :search (:search data))})
      (= :calendar-overview (get-in data [:activity :op]))
      (assoc :activity {:request (:activity data)
                        :data (room-calendar/overview #(ops/invoke! calendar-host actor :calendar %) rooms (:activity data))})
      (and (map? (:activity data))
           (#{:calendar :wiki-history :message-history :run-history :file-history} (get-in data [:activity :op])))
      (assoc :activity (let [{:keys [op] :as request} (:activity data)]
                         {:request request :data (ops/invoke! (if (= op :calendar) calendar-host host) actor op (dissoc request :op))})))))

(def ^:private ticket-ms 60000)

(def ^:private playable
  {"mp4" "video/mp4" "m4v" "video/mp4" "mov" "video/mp4" "webm" "video/webm" "ogv" "video/ogg"
   "mp3" "audio/mpeg" "m4a" "audio/mp4" "aac" "audio/aac" "ogg" "audio/ogg" "oga" "audio/ogg" "opus" "audio/ogg"
   "wav" "audio/wav" "flac" "audio/flac"})

(defn- ticket!
  "Let the browser itself fetch one `:file` once, as when it is dragged to the desktop,
   or `:play` it, which takes many requests, or send one with the command `:upload`. It
   cannot send the session along, so the page names a secret."
  [{:keys [tickets] :as host} token {:keys [ticket file play upload size]}]
  (let [now (System/currentTimeMillis)
        given (cond (map? file) {:file (dissoc file :op) :play? (boolean play)}
                    (map? upload) {:upload (dissoc upload :op) :size size})]
    (if-not (and (string? ticket) (parse-uuid ticket) given)
      {:error :invalid}
      (let [{:keys [error]} (when upload (ops/may-upload? host (:actor (active host token)) (:upload given) size))]
        (if error
          {:error error}
          (do (swap! tickets (fn [m] (assoc (into {} (filter #(> (:until (val %)) now)) m)
                                            ticket (assoc given :token token :until (+ now ticket-ms)))))
              {}))))))

(def ^:private play-ms "How long the address of a video holds after it was last used." 21600000)

(defn- once! "The ticket if it is there to use for `k`, and good for nothing afterwards." [{:keys [tickets]} ticket k]
  (let [found (get (first (swap-vals! tickets (fn [m] (cond-> m (and (contains? (get m ticket) k) (not (:play? (get m ticket)))) (dissoc ticket))))) ticket)]
    (when (and (contains? found k) (not (:play? found)) (< (System/currentTimeMillis) (:until found))) found)))

(defn- send-large!
  "Answer with a large file, or the part that the request asks for."
  [^HttpExchange exchange {:keys [store oid]} headers]
  (let [answer (lfs-http/handle {:store (constantly store)} (str "objects/" oid) (git-server/ring-request exchange))]
    (git-server/answer! exchange (update answer :headers merge (when (#{200 206} (:status answer)) headers)))))

(defn- play-file!
  "Video and sound for the player of the page, which asks for one part after another.
   Each time the person has to be signed in and able to read the file still."
  [{:keys [tickets] :as host} ^HttpExchange exchange ticket]
  (let [now (System/currentTimeMillis)
        {:keys [token file until play?]} (get @tickets ticket)
        found (when (and play? (< now until))
                (when-let [{:keys [actor]} (active host token)] (ops/fetch host actor file)))
        mime (when-let [[_ extension] (re-find #"\.(\w+)$" (str (:path found)))] (playable (str/lower-case extension)))]
    (if (and (:store found) mime)
      (do (swap! tickets (fn [m] (cond-> m (get m ticket) (assoc-in [ticket :until] (+ now play-ms)))))
          (send-large! exchange found {"Content-Type" mime "Cache-Control" "no-store"}))
      (reply! exchange 404 {}))))

(defn- receive-file! [{:keys [uploads] :as host} ^HttpExchange exchange ticket]
  (let [{:keys [token upload size]} (once! host ticket :upload)
        actor (when upload (:actor (active host token)))]
    (cond
      (nil? actor) (reply! exchange 404 {})
      (not= (str size) (.getFirst (.getRequestHeaders exchange) "Content-Length")) (reply! exchange 400 {:error :invalid})
      (not (.tryAcquire ^java.util.concurrent.Semaphore uploads)) (reply! exchange 200 {:error :busy})
      :else (try (reply! exchange 200 (ops/upload! host actor upload (.getRequestBody exchange) size
                                                         #(= actor (:actor (active host token)))))
                 (finally (.release ^java.util.concurrent.Semaphore uploads))))))

(defn- take-file! [host ^HttpExchange exchange ticket]
  (let [{:keys [token file]} (once! host ticket :file)
        {:keys [base64 store] :as found} (when file
                                           (when-let [{:keys [actor]} (active host token)] (ops/fetch host actor file)))]
    (cond
      base64 (do (.set (.getResponseHeaders exchange) "Content-Disposition" "attachment")
                 (respond! exchange 200 "application/octet-stream" (.decode (java.util.Base64/getDecoder) ^String base64)))
      store (send-large! exchange found {"Content-Disposition" "attachment"})
      :else (reply! exchange 404 {}))))

(defn- reviewed! [{:keys [fence reviewers] :as host} token actor uri data]
  (let [grant? (= uri "/mcp-client")
        prepare #(when (= actor (:actor (active host token)))
                   (if grant? (client/grant-plan host actor data) (mail/review-plan host actor data)))
        finish (if grant? (partial client/issue! host) (constantly {:reviewed true}))]
    ;; Unpaired accounts retain the existing account-managed MCP workflow.
    ;; A missing or failed device on a paired account must never fall back.
    (if (and grant? (not (contains? reviewers actor)))
      (locking fence (if-let [plan (prepare)] (finish plan) {:error :denied}))
      (review/decide! host actor prepare finish))))

(defn- connect! [{:keys [origin] :as host} ^HttpExchange exchange token actor data connector prefix]
  (try
    (if (and connector origin (= origin (.getFirst (.getRequestHeaders exchange) "Origin")))
      (let [{:keys [cookie] :as result}
            ((:change! connector) actor #(= actor (:actor (active host token))) data)]
        (when cookie
          (.set (.getResponseHeaders exchange) "Set-Cookie"
                (str "__Host-simmis-" prefix "=" cookie "; Secure; HttpOnly; Path=/; SameSite=Lax; Max-Age=300")))
        (dissoc result :cookie))
      {:error :denied})
    (catch Exception _ {:error :denied})))

(defn- callback! [finish! ^HttpExchange exchange prefix]
  (let [cookie (some->> (.getFirst (.getRequestHeaders exchange) "Cookie")
                        (re-find (re-pattern (str "(?:^|; *)__Host-simmis-" prefix "=([0-9a-f-]{36})(?:;|$)"))) second)
        ok? (finish! cookie (.getRawQuery (.getRequestURI exchange)))]
    (doto (.getResponseHeaders exchange)
      (.set "Referrer-Policy" "no-referrer")
      (.set "Content-Security-Policy" "default-src 'none'")
      (.set "Location" (str "/" prefix (if ok? "/connected" "/failed"))))
    (respond! exchange 303 "text/plain" (byte-array 0))))

(defn- observation-pool []
  (let [workers 8 capacity 128
        readers (Semaphore. workers true)
        observers (Semaphore. capacity)
        refused (atom 0)]
    {:readers readers :observers observers :refused refused
     :stats (fn [] {:active (- workers (.availablePermits readers))
                    :queued (.getQueueLength readers)
                    :occupied (- capacity (.availablePermits observers))
                    :refused @refused})}))

(defn- api! [{:keys [organization fence sessions] :as host} ^HttpExchange exchange uri]
  (let [token (.getFirst (.getRequestHeaders exchange) "Authorization")
        limited? (and (= "/mcp" uri) (contains? @(:clients host) token))
        signed-in (:actor (get @sessions token))
        data (payload exchange (and (#{"/command" "/mcp" "/file-mirror"} uri) (active host token)))
        calendar-request (case uri "/observe" (:activity data) "/command" data nil)
        overview? (and (= uri "/observe") (= :calendar-overview (:op calendar-request)))
        calendar? (and (:calendars host) (or overview? (= :calendar (:op calendar-request))))
        version #(cond-> {:directory (ops/directory-version host)
                           :access (some->> signed-in parse-uuid (organization/access-revision @organization))}
                   calendar?
                   (assoc :schedule (let [version! (get-in host [:calendars :version])]
                                      (if overview?
                                        (mapv version! (when (vector? (:rooms calendar-request))
                                                         (:rooms calendar-request)))
                                        (version! (:room calendar-request)))))
                   (= uri "/observe")
                   (assoc :chats (chat-versions host signed-in data)
                          :mirror-grants (when-let [items (get-in host [:external-accounts :selections])]
                                           (mapv (juxt :id :revision) (items signed-in)))
                          :controlled (controlled-mail/observations host signed-in data)
                          :room-pages (controlled-mail/room-pages host signed-in data)
                          :external (connections/projections host signed-in data)
                          :private (when (:mail host)
                                     (mail/snapshot-revisions host signed-in (:browsers data)))))
        cut (volatile! nil)
        run (fn [actor mcp]
              (case uri
                "/meeting" (attendance/presence! (:leases host) (:signal! host) token actor
                                                 (call-membership host actor (:room data))
                                                 (:meeting host) (get (access/people host) actor) data)
                "/screen" (sharing/control! host token actor (partial call-membership host) data)
                "/preview" (excerpt/read-target (partial ops/invoke! host actor) data)
                "/ticket" (ticket! host token data)
                "/mcp-client" (client/change! host actor data)
                "/reset-link" (offer-reset! host actor data)
                "/google/connect" (connect! host exchange token actor data (:gmail-connector host) "google")
                "/mail-connection" (mail/change! host actor data)
                "/mail-reply" (if (#{:suggest :discard-suggestion} (:action data))
                                (controlled-mail/suggest! host actor data)
                                (mail/rehearse-reply! host actor data))
                "/github-connection" (credentials/change! host actor data)
                "/command" (if (= :discuss-conversation (:op data))
                             (controlled-mail/discuss! host actor (dissoc data :op))
                             (ops/invoke! host actor (:op data) (dissoc data :op)))
                "/mcp" (mcp/handle! mcp data)
                {:error :invalid}))
        pack (fn [result]
               ;; Serialize before the final policy check. Never hold the
               ;; admission monitor during a potentially blocking socket write.
               (let [result (if calendar?
                              (room-calendar/at-delivery result
                                (if (= uri "/observe") [:activity :data :schedule] [:schedule])
                                (System/currentTimeMillis))
                              result)
                     [mime body] (if (and (= uri "/file-mirror") (bytes? (:download result)))
                                   ["application/octet-stream" (:download result)]
                                   (encode exchange result))]
                 [result mime body]))
        send! (fn [[result mime body]]
                 (case (locking fence
                         (if limited?
                           (if-let [{:keys [path]} (client/current host token)]
                             (if (and @cut (not= @cut (files/state ((:file-conn host) (:memory path)))))
                               :changed :ok)
                             :expired)
                           (cond (not (active host token)) :expired
                                 (and (= uri "/file-mirror") (or (:page result) (:head result) (:shared-view result))
                                      (not ((get-in host [:mirrors :current?]) signed-in data result))) :changed
                                 (and @cut (not= @cut (version))) :changed
                                 :else :ok)))
                   :ok (respond! exchange 200 mime body)
                   :changed (reply! exchange 200
                                    (if (= uri "/mcp")
                                      {:jsonrpc "2.0" :id (:id data)
                                       :error {:code -32000 :message "Directory changed"}}
                                      {:error :changed}))
                   :expired (reply! exchange 401 {:error :signed-out})))
        respond (comp send! pack)]
    (cond
      (not (map? data)) (reply! exchange 400 {:error :invalid})
      ;; Same limit as the layout. Apply it to external sources as well.
      (and (= uri "/observe") (> (count (requested-rooms data)) 3))
      (reply! exchange 400 {:error :invalid})
      (#{"/login" "/join" "/reset"} uri)
      (let [{:keys [error] :as result} (if (and (= uri "/login") (not (json? exchange)) (remember? host exchange))
                                         (browser-login! host exchange data)
                                         (login! host (client-address host exchange) uri data))]
        (reply! exchange (case error nil 200 :limit 429 :busy 503 :password 400 401) result))
      (= uri "/forgot")
      (let [{:keys [error] :as result} (forgotten! host (client-address host exchange) data)]
        (reply! exchange (case error nil 200 :limit 429 :unavailable 503 400) result))
      limited?
      (respond
        (locking fence
          (when-let [{:keys [mcp path]} (client/current host token)]
            ;; A relay can reconnect during a grant. Each handshake starts a
            ;; new protocol session without changing the grant or its expiry.
            (let [session (if (or (nil? mcp) (= "initialize" (:method data))) (mcp/limited host path) mcp)]
              (swap! (:clients host) update token #(-> % (update :calls inc)
                                                       (assoc :mcp session :last-use (System/currentTimeMillis))))
              (when (and (= "tools/call" (:method data)) (= "simmis_files" (get-in data [:params :name])))
                (vreset! cut (files/state ((:file-conn host) (:memory path)))))
              (mcp/handle! session data)))))
      (not (active host token)) (reply! exchange 401 {:error :signed-out})
      (#{"/file-import" "/file-mirror"} uri)
      (respond (if-let [change! (get-in host [(if (= uri "/file-import") :imports :mirrors) :change!])]
                 (change! signed-in #(= signed-in (:actor (active host token))) data)
                 {:error :denied}))
      (and (= uri "/room-calendar") (= :copy-event (:action data)))
      (respond (calendar-delivery/change! host signed-in #(= signed-in (:actor (active host token))) data))
      (= uri "/room-calendar")
      (respond (if-let [change! (get-in host [:calendars :change!])]
                 (change! signed-in #(= signed-in (:actor (active host token))) data)
                 {:error :denied}))
      (= uri "/connections")
      (respond (connect! host exchange token signed-in data (:external-accounts host) "connections"))
      (= uri "/conversation-source")
      (respond (connections/change! host signed-in data #(= signed-in (:actor (active host token)))))
      (= uri "/mail-send")
      (respond (mail-delivery/change! host signed-in #(= signed-in (:actor (active host token))) data))
      (= uri "/mail-sync")
      (respond (mail-sync/change! host signed-in #(= signed-in (:actor (active host token))) data))
      (= uri "/link-card")
      ;; Only what somebody wrote in a message that this person can read. The site can take its time, so this is outside the fence.
      (let [{:keys [room message link]} data
            named? (and (:link-card host) (string? link) (parse-uuid (str message))
                        (locking fence (some-> (get (ops/words host signed-in room [message]) message) links/in-text (->> (some #{link})))))]
        (respond (if named? ((:link-card host) link) {:error :invalid})))
      (= uri "/google/refresh")
      (respond (google/refresh! host signed-in #(= signed-in (:actor (active host token))) data))
      (= uri "/google/share")
      (respond (controlled-mail/share! host signed-in #(= signed-in (:actor (active host token))) data))
      (= uri "/google/verify")
      (respond (controlled-mail/check-once! host signed-in #(= signed-in (:actor (active host token))) data))
      (or (= uri "/mail-review") (and (= uri "/mcp-client") (= "grant" (:action data))))
      (respond (reviewed! host token signed-in uri data))
      (= uri "/logout")
      (do (locking fence
            (sign-out! host exchange token)
            (when-let [sweep! (get-in host [:gmail-connector :sweep!])] (sweep!)))
          (channel/invalidate! (stream-of host signed-in))
          (reply! exchange 200 {}))
      (= uri "/password")
      (let [{:keys [error] :as result} (change-password! host (client-address host exchange) token signed-in data)]
        (reply! exchange (if error 400 200) result))
      (= uri "/observe")
      ;; Idle subscriptions do not occupy the ready queue. Bound that queue
      ;; through the write. Only the smaller pool may assemble and encode a
      ;; view, and it never waits for a socket or holds admission during I/O.
      (let [cursor (:cursor (channel/observe! (stream-of host signed-in) (:cursor data) 20000 (constantly {})))
            {:keys [^Semaphore observers ^Semaphore readers refused]} (:observation-pool host)]
        (if-not (.tryAcquire observers)
          (do (swap! refused inc) (reply! exchange 503 {:error :busy}))
          (try
            (ops/prepare-views! host signed-in (concat (take 3 (when (map? (:browsers data)) (vals (:browsers data))))
                                                     (take 16 (when (map? (:rail data)) (vals (:rail data))))))
            (connections/prepare! host signed-in data)
            (when-let [prepare! (get-in host [:mirrors :prepare!])] (prepare! signed-in))
            (.acquire readers)
            (send!
              (try
                (pack (when-let [session (active host token)]
                        (let [directory (ops/prepare-directory (assoc host ::ops/roster (:roster session)) signed-in)
                              prepared (assoc host ::ops/prepared directory)
                              result (locking fence
                                       (when-let [{:keys [actor]} (active host token)]
                                         (vreset! cut (version))
                                         (snapshot prepared actor data cursor @cut)))]
                          (channel/compact signed-in (:view-heads data)
                                           (when result (render-snapshot host signed-in result))))))
                (finally (.release readers))))
            (finally (.release observers)))))
      (= uri "/transcribe")
      (respond
        (writing-down/write! host
                             (fn [op args]
                               (locking fence
                                 (if-let [{:keys [actor]} (active host token)]
                                   (ops/invoke! host actor op args)
                                   {:error :denied})))
                             data))
      ;; These enter the fence by themselves, where they check and publish.
      (case uri "/command" (ops/slow? (:op data) data) "/mcp" (mcp/slow? data) false)
      (respond
        (when-let [{:keys [actor mcp]} (locking fence
                                         (vreset! cut (version))
                                         (active host token))]
          (run actor mcp)))
      :else
      (respond
        (ops/with-completions!
          (fn []
            (locking fence
              (when-let [{:keys [actor mcp]} (active host token)]
                ;; Time alone can expire a schedule while the journal is being read.
                (when calendar? (vreset! cut (version)))
                (let [result (run actor mcp)]
                  (when-not @cut (vreset! cut (version)))
                  result))))
          (if (= uri "/mcp")
            {:jsonrpc "2.0" :id (:id data) :error {:code -32000 :message "Room unavailable"}}
            {:error :unavailable}))))))

(defn- world-source
  "Make a live ticket's source. Read the repository outside the host fence
   and check that the same session is still active before returning files."
  [{:keys [fence] :as host} token actor file]
  (let [target (select-keys file [:room :memory :generation :path])
        proposed (when (contains? file :playtest) (delay (ops/playtest-source host actor file)))]
    (fn []
      (try
        (let [pair (when proposed (@proposed))]
          (locking fence
            (when (= actor (:actor (active host token)))
              (let [source (if proposed
                             pair
                             (let [{:keys [document]} (ops/invoke! host actor :files target)]
                               (when (string? (:text document))
                                 {:key ((juxt :room :memory :generation :path) target) :text (:text document)})))]
                (when source (assoc source :person (get (access/people host) actor "Someone")))))))
        (catch clojure.lang.ExceptionInfo e
          (when-not (:reason (ex-data e)) (throw e)))))))

(defn- preview-assets
  "An unsaved scene can name media at the revision open in the editor.
   The published world still follows the live rules."
  [host actor file {:keys [revision declarations]}]
  (when (and (string? revision) (string? declarations)
             (string? (:path file)) (str/ends-with? (:path file) ".model.clj"))
    (let [target (assoc (select-keys file [:room :memory :generation]) :revision revision :download true)]
      (assets/bundle
       (str/replace (:path file) #"\.model\.clj$" "") declarations
       (fn [path]
         (when-let [encoded (get-in (ops/invoke! host actor :files (assoc target :path path)) [:document :base64])]
           (.decode (java.util.Base64/getDecoder) ^String encoded)))))))

(defn- world! [{:keys [live fence] :as host} ^HttpExchange exchange]
  (let [token (.getFirst (.getRequestHeaders exchange) "Authorization")
        {:keys [file viewer preview]} (payload exchange false)
        actor (:actor (active host token))]
    (cond
      (not actor) (reply! exchange 401 {:error :signed-out})
      (not (and (map? file) (string? viewer) (<= 8 (count viewer) 64))) (reply! exchange 400 {:error :invalid})
      :else
      (let [source (world-source host token actor file)
            {:keys [key code load-assets]} (source)
            media (if (contains? file :playtest)
                    (when load-assets
                      (try (load-assets)
                           (catch clojure.lang.ExceptionInfo e
                             (if (:reason (ex-data e)) ::unavailable (throw e)))))
                    (when preview (locking fence (preview-assets host actor file preview))))]
        (cond
          (not= actor (locking fence (:actor (active host token)))) (reply! exchange 401 {:error :signed-out})
          (= ::unavailable media) (reply! exchange 404 {})
          (:problem media) (reply! exchange 200 {:problem (:problem media)})
          key (if-let [ticket (live/ticket! @live key {:viewer viewer :actor actor :source source})]
                (reply! exchange 200 (cond-> ticket code (assoc :code code) media (assoc :assets (:items media))))
                (reply! exchange 409 {}))
          media (reply! exchange 200 {:assets (:items media)})
          :else (reply! exchange 404 {}))))))

(defn- local-narrator [speech]
  ;; The Dvergr speech chain tries hosted services first. Do not offer
  ;; local-only narration if the host could route microphone audio there.
  ;; A key of Fireworks in OPENAI_API_KEY is for models, and never used for speech.
  (when (or speech
            (and (not (System/getenv "GROQ_API_KEY"))
                 (str/starts-with? (or (System/getenv "OPENAI_API_KEY") "fw_") "fw_")
                 (some-> (System/getenv "DVERGR_WHISPER_SCRIPT") io/file .isFile)))
    (let [slot (java.util.concurrent.Semaphore. 1)]
      (fn [stream]
        (if-not (.tryAcquire slot 90 java.util.concurrent.TimeUnit/SECONDS)
          {:error :busy}
          (try
            (let [audio (.readNBytes ^java.io.InputStream stream 4194305)]
              (if (<= 1 (alength audio) 4194304)
                {:text (if speech
                         (not-empty (str/join " " (map :text (speech/sentences speech audio :now? true))))
                         (stt/transcribe {:mime "audio/webm" :bytes audio}))}
                {:error :limit}))
            (finally (.release slot))))))))

(defn- file-transcriber
  "One file at a time, in stretches, so the page says when."
  [speech]
  (let [slot (java.util.concurrent.Semaphore. 1)]
    (fn [bytes]
      (if speech
        ;; It puts everything in line itself.
        {:chunks (speech/paragraphs (speech/sentences speech bytes))}
      (if-not (.tryAcquire slot)
        {:error :busy}
        (try (stt/transcribe {:bytes bytes :chunk {:max-bytes 4194304 :seconds 120}})
             (finally (.release slot))))))))

(defn- file-notification! [host ^HttpExchange exchange handler provider method]
  (let [response
        (try
          (let [body (.readNBytes (.getRequestBody exchange) 65537)
                headers (.getRequestHeaders exchange)]
            (when (<= (alength body) 65536)
              (handler {:method method :query (.getRawQuery (.getRequestURI exchange))
                        :header (fn [name] (.getFirst headers name))
                        :body body})))
          (catch Exception _ nil))]
    (when-let [subjects (:subjects response)]
      ((get-in host [:mirrors :sync :notify!]) provider subjects))
    (.set (.getResponseHeaders exchange) "X-Content-Type-Options" "nosniff")
    (respond! exchange (if response 200 400) "text/plain"
              (.getBytes ^String (or (:challenge response) "") "UTF-8"))))

(defn- handle! [host ^HttpExchange exchange]
  (let [uri (.getPath (.getRequestURI exchange))
        method (.getRequestMethod exchange)
        event (some #(when (and (:notification %) (= uri (str "/connections/events/" (name (:provider %))))) %)
                    (:account-offers host))
        headers (.getRequestHeaders exchange)
        local (str "127.0.0.1:" (.getPort (.getLocalAddress exchange)))
        ;; Any other name is refused, so a hostile page cannot reach this
        ;; server by rebinding its own.
        origin (get {local (str "http://" local) (:authority host) (:origin host)}
                    (.getFirst headers "Host"))
        ;; What asks for these is no browser, and may know this server under any name
        [status text] (when (and (:health host) (= method "GET"))
                        ((:health host) uri (.getFirst headers "Authorization")))]
    (try
      (cond
        status (respond! exchange status "text/plain; charset=utf-8" (.getBytes ^String text StandardCharsets/UTF_8))
        ;; The transcriber too
        (and (:hear! host) (= method "POST") (str/starts-with? uri meeting/speech-path))
        (respond! exchange ((:hear! host) uri #(json/read-value (.readNBytes (.getRequestBody exchange) 65536) json/keyword-keys-object-mapper))
                  "text/plain" (byte-array 0))
        (nil? origin) (reply! exchange 403 {})
        (and event (= origin (:origin host)) (#{"GET" "POST"} method))
        (file-notification! host exchange (:notification event) (:provider event) method)
        (and (= method "GET") (:gmail-connector host) (= origin (:origin host))
             (= uri "/google/callback"))
        (callback! (:finish! (:gmail-connector host)) exchange "google")
        (and (= method "GET") (:external-accounts host) (= origin (:origin host))
             (re-matches #"/connections/callback/[a-z-]+" uri))
        (callback! (partial (:finish! (:external-accounts host)) uri) exchange "connections")
        (and (= method "GET") (:external-accounts host) (#{"/connections/connected" "/connections/failed"} uri))
        (respond! exchange 200 "text/plain; charset=utf-8"
                  (.getBytes (if (= uri "/connections/connected")
                               "Account connected. Close this tab and return to Personal settings."
                               "Sign-in failed or expired. Return to Personal settings and try again.")
                             StandardCharsets/UTF_8))
        (and (= method "GET") (:gmail-connector host) (#{"/google/connected" "/google/failed"} uri))
        (respond! exchange 200 "text/plain; charset=utf-8"
                  (.getBytes (if (= uri "/google/connected")
                               "Google access confirmed. Close this tab and return to your private Memory."
                               "Google access failed or expired. Return to Settings and try again.")
                             StandardCharsets/UTF_8))
        ;; Git sends no Origin. A browser does with every push, and must not make
        ;; one with a password that it remembered.
        (str/starts-with? uri (str git-server/prefix "/"))
        (if (.getFirst headers "Origin")
          (reply! exchange 403 {})
          (git-server/exchange! (:git-handler host) exchange origin))
        (and (= method "GET") (str/starts-with? uri "/file/"))
        (take-file! host exchange (subs uri 6))
        (and (= method "GET") (str/starts-with? uri "/play/"))
        (play-file! host exchange (subs uri 6))
        (and (= method "POST") (str/starts-with? uri "/upload/")
             (= origin (.getFirst headers "Origin"))
             (= "application/octet-stream" (.getFirst headers "Content-Type")))
        (receive-file! host exchange (subs uri 8))
        (= method "GET")
        (if-let [[mime path] (asset uri)]
          (let [file (io/file path)]
            (doseq [[name value] (policies uri)] (.set (.getResponseHeaders exchange) name value))
            (if (.isFile file)
              (if-let [meta-tag (when (= uri "/")
                                  (str "<meta name=\"simmis-build\" content=\"" (:build host) "\">"
                                       (cond
                                         (and (:dev-login host) (= origin (str "http://" local)))
                                         (str "<meta name=\"dev-login\" content=\"" (:token (:dev-login host)) "\">")
                                         (remember? host exchange)
                                         (str "<meta name=\"simmis-remember\" content=\""
                                              (if (browser-key exchange) "resume" "offer") "\">"))))]
                (respond! exchange 200 mime
                          (.getBytes (str/replace-first (slurp file :encoding "UTF-8") "<head>"
                                                        (str "<head>" meta-tag))
                                     StandardCharsets/UTF_8))
                (respond! exchange 200 mime (Files/readAllBytes (.toPath file))))
              (reply! exchange 404 {})))
          (reply! exchange 404 {}))
        (and (= method "POST") (= origin (.getFirst headers "Origin"))
             (or (and (= uri "/screen/picture") (= "image/jpeg" (.getFirst headers "Content-Type")))
                 (and (= uri "/screen/video") (= "video/webm" (.getFirst headers "Content-Type")))
                 (and (= uri "/screen/sound") (:narrate host) (= "audio/webm" (.getFirst headers "Content-Type")))))
        (reply! exchange 200
                (sharing/receive! host (.getFirst headers "Authorization") #(:actor (active host %))
                                  (partial call-membership host) (.getFirst headers "X-Share")
                                  (case uri "/screen/picture" :picture "/screen/video" :video :sound) (.getRequestBody exchange)
                                  (into {} (for [[k name] {:part "X-Part" :piece "X-Piece" :age "X-Age" :length "X-Length"}]
                                             [k (some-> (.getFirst headers name) parse-long)]))))
        (and (= method "POST") (= uri "/screen/watch") (= origin (.getFirst headers "Origin"))
             (= "application/edn" (.getFirst headers "Content-Type")))
        (let [data (payload exchange false)
              file (locking (:fence host)
                     (when-let [{:keys [actor]} (active host (.getFirst headers "Authorization"))]
                       (ops/screen-video host actor data)))]
          (if file (send-file! exchange "video/webm" file)
              (reply! exchange 404 {})))
        (and (= method "POST") (= uri "/narration") (:narrate host)
             (= origin (.getFirst headers "Origin"))
             (= "audio/webm" (.getFirst headers "Content-Type")))
        (let [token (.getFirst headers "Authorization")]
          (if-not (active host token)
            (reply! exchange 401 {})
            (let [result ((:narrate host) (.getRequestBody exchange))]
              (if (active host token) (reply! exchange 200 result) (reply! exchange 401 {})))))
        (and (= method "POST") (= "/world" uri)
             (= origin (.getFirst headers "Origin"))
             (= "application/edn" (.getFirst headers "Content-Type")))
        (world! host exchange)
        (and (= method "POST")
             (= origin (.getFirst headers "Origin"))
             (if (json? exchange) (contains? #{"/login" "/logout" "/mcp" "/mcp-client"} uri)
               (and (not= uri "/mcp") (= "application/edn" (.getFirst headers "Content-Type")))))
        (api! host exchange uri)
        :else (reply! exchange 403 {}))
      (catch java.io.IOException _ nil)
      (catch InterruptedException _ (.interrupt (Thread/currentThread)))
      (catch Exception e
        (log/error ::request "A request failed" {:path (re-find #"^/[a-z-]*" uri) :reason (class e)})
        (reply! exchange 500 {:error :unavailable}))
      (finally (.close exchange)))))

(defn- build
  "Names the program that browsers get, or nil without one. An open page compares it with its own."
  []
  (let [file (io/file (second (asset "/js/app.js")))]
    (when (.isFile file)
      (subs (.formatHex (java.util.HexFormat/of)
                        (.digest (java.security.MessageDigest/getInstance "SHA-256") (Files/readAllBytes (.toPath file)))) 0 16))))

(defn- serve-ready! [host port ready!]
  (with-open [executor (Executors/newVirtualThreadPerTaskExecutor)]
    (let [host (assoc host :build (build) :clients (atom {}) :links (atom {}) :tickets (atom {}) :uploads (java.util.concurrent.Semaphore. 4) :git-handler (git-server/handler host))
          ;; A container has a network of its own, where only its proxy reaches this.
          listen (or (System/getenv "SIMMIS_LISTEN") "127.0.0.1")
          server (HttpServer/create (InetSocketAddress. ^String listen (int port)) 32)
          ;; Opens when somebody first runs a scene.
          live (delay (live/open! listen
                                  (or (:live-port host) (some-> (System/getenv "SIMMIS_LIVE_PORT") parse-long)
                                      (inc (.getPort (.getAddress server))))
                                  (or (:live-url host) (System/getenv "SIMMIS_LIVE_URL"))
                                  (:worlds host)))
          host (connections/start! host executor)
          host (mail-sync/start! host executor)
          host (mirror-sync/start! host executor)
          host (assoc host :delivery (mail-delivery/service host))
          host (cond-> host
                 (:account-mail host)
                 (assoc-in [:account-mail :origin] (or (:origin host) (str "http://127.0.0.1:" (.getPort (.getAddress server))))))
          host (cond-> (assoc host :live live ::ops/people (atom nil)
                              :observation-pool (or (:observation-pool host) (observation-pool)))
                 (:google host) (assoc :gmail-connector (google/service host (:google host)))
                 (and (:google host) (some :share (mapcat val (get-in host [:mail :sources]))))
                 (assoc :controlled-mail {:registry? true :approvals (atom {}) :now (get-in host [:google :now])}))]
      (when (camera/available?) (reset! world-tools/camera (partial camera/picture scene-file)))
      (.setExecutor server executor)
      (.createContext server "/" (reify HttpHandler (handle [_ request] (handle! host request))))
      (.start server)
      (try
        (ready! (.getPort (.getAddress server)))
        (finally
          (when-let [stop! (get-in host [:mirrors :sync :stop!])] (stop!))
          (when-let [stop! (get-in host [:mail-sync :stop!])] (stop!))
          (connections/stop! host)
          (reset! (:sessions host) {})
          (run! channel/invalidate! (vals @(:streams host)))
          (when (realized? live) (live/close! @live))
          (.stop server 0)
          (.shutdownNow executor))))))

(defn serve! [{:keys [streams room-calendars] :as host} port ready!]
  (let [wake! #(run! channel/invalidate! (vals @streams))
        calendar-owners (set (keep #(get-in % [:connection :person]) (mapcat vals (vals room-calendars))))
        mirror-listener (atom nil)
        wake-person! #(some-> (get @streams %) channel/invalidate!)
        changed! (fn [actor]
                   (if (calendar-owners actor) (wake!) (wake-person! actor))
                   (when-let [notify! @mirror-listener] (notify! actor)))
        host (assoc host :reviewing (atom #{}) :wake! wake-person!)
        host (assoc host :external-accounts
                    (external/service (assoc host :wake! changed!)
                                      (:private-root host) (:credential-key host) (:account-offers host)))
        host (assoc host :imports (file-import/service host) :mirrors (file-mirror/service host))]
    (reset! mirror-listener (get-in host [:mirrors :account-changed!]))
    (if (or (seq room-calendars) (some #(= :calendar-read (:permission %)) (:account-offers host)))
      (let [calendars (room-calendar/service host room-calendars google-calendar/from-file wake!
                                             #(System/currentTimeMillis))]
        (with-open [service (:service calendars)]
          ;; Bind only the gap calculation for Runs, never desktop-events.
          (let [reader (:calendar-gaps host)]
            (reset! reader (:gaps calendars))
            (try (serve-ready! (assoc host :calendars calendars :room-events (:events calendars)) port ready!)
                 (finally (reset! reader nil))))))
      (serve-ready! host port ready!))))

(defn- setting
  "An EDN environment variable, checked."
  [name valid? expected]
  (when-let [value (some-> (System/getenv name) edn/read-string)]
    (when-not (valid? value) (throw (ex-info (str name " must be " expected) {})))
    value))

(defn- dollars [name]
  (some-> (setting name #(and (number? %) (<= 0 % 1000000)) "an amount in US dollars, such as 100")
          (* 1000000) long))

(defn- options
  "Which models this instance offers, and the credit a new one starts with.
   Nobody can use a paid model without credit."
  []
  {:luna? (= "1" (System/getenv "SIMMIS_LUNA"))
   :room-dispatch? (= "1" (System/getenv "SIMMIS_ROOM_DISPATCH"))
   :models (models/configured (System/getenv "SIMMIS_MODELS"))
   :preferences (setting "SIMMIS_AGENT_MODELS"
                         #(and (map? %) (every? (set agents/personas) (keys %)) (every? string? (vals %)))
                         "a map from persona to model")
   :credit (dollars "SIMMIS_START_CREDIT")
   :allowance (dollars "SIMMIS_START_ALLOWANCE")})

(defn- keep-programs!
  "Run the programs of rooms in gVisor, where they go on after a command, if SIMMIS_MACHINES has what
   `ableger.dvergr/open!` takes, and the directory of `:images` (deploy/add-image.sh). Return sampling and shutdown hooks."
  []
  (if-let [options (setting "SIMMIS_MACHINES" #(and (map? %) (every? string? (map % [:runsc :store :cgroup])))
                            "a map with the paths :runsc, :store and :cgroup")]
    (let [open! (or (try (requiring-resolve 'ableger.dvergr/open!) (catch java.io.FileNotFoundException _))
                    (throw (ex-info "SIMMIS_MACHINES needs the Ableger library, see the alias :machines" {})))
          {:keys [close!] :as keeper} (open! (dissoc options :images))]
      (programs/keep-in! (assoc keeper :images (:images options)))
      {:close! (fn [] (programs/keep-in! nil) (close!))
       :pool-stats (:pool keeper) :machine-group (:cgroup options)})
    {:close! (fn [])}))

(defn- address
  "The public address, when a proxy serves this instance under another name."
  []
  (when-let [url (System/getenv "SIMMIS_URL")]
    (let [uri (java.net.URI. url)]
      (when-not (and (= "https" (.getScheme uri)) (.getHost uri) (#{"" "/"} (.getPath uri))
                     (nil? (.getQuery uri)) (nil? (.getUserInfo uri)))
        (throw (ex-info "SIMMIS_URL must be an https address without a path" {})))
      {:authority (.getAuthority uri) :origin (str "https://" (.getAuthority uri))})))

(defn- dev-login [{:keys [email]} address]
  (when (= "1" (System/getenv "SIMMIS_DEV_AUTOLOGIN"))
    (when address
      (throw (ex-info "SIMMIS_DEV_AUTOLOGIN would let anyone who opens SIMMIS_URL in as an admin. Unset one of them." {})))
    (when-not (and email (str/ends-with? email ".invalid"))
      (throw (ex-info "Auto-login requires a fictional local account" {})))
    (println "Development auto-login enabled. Anyone on this computer can use the local admin account.")
    {:email email :token (str (random-uuid))}))

(defn -main [path port]
  (let [file (io/file path "account.edn")
        account (when (.isFile file) (edn/read-string (slurp file)))
        credential-key (credentials/load-key (System/getenv "SIMMIS_CREDENTIAL_KEY_FILE"))
        organization (organization/open!)
        invitation (accounts/ensure-admin! organization account)
        id (str (organization/id @organization))
        reviewers (when-let [config (System/getenv "SIMMIS_REVIEW_SOCKET")]
                    (review/reviewers organization (edn/read-string config)))
        issue (meeting/issuer #(System/getenv %) id)
        speech-secret (when issue (meeting/speech-secret #(System/getenv %)))
        {:keys [luna? models] :as options} (options)
        address (address)
        metrics-token (health/token)
        dev-login (dev-login account address)
        streams (atom {})
        stop (promise)
        closed (promise)
        observer (health/observe! metrics-token (System/getenv "SIMMIS_DIAGNOSTICS_DIR"))
        machines (try (keep-programs!) (catch Throwable t ((:stop! observer)) (throw t)))]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. ^Runnable (fn [] (deliver stop true) @closed)))
    (try
      ;; Dvergr treats a manually populated registry as complete. Discover native
      ;; providers before the first room registers its rehearsal model.
      (when (or luna? (seq models))
        (providers/ensure-initialized!)
        (models/keep-prices-current!))
      (doseq [provider (models/unreachable (System/getenv "SIMMIS_MODELS"))]
        (println (str "SIMMIS_MODELS allows " provider ", but this server has no access to it. None of its models are offered.")))
      (git-sync/with-service (git-sync/configured)
        (fn [git]
          (instance/with-instance path
            (assoc options :organization organization
                   :wake! (fn [actor] (some-> (get @streams actor) channel/invalidate!)))
            (fn [instance]
              (let [instance (assoc instance :git-sync (assoc git :credential-key credential-key))
                    inbox (when issue (not-empty (System/getenv "SIMMIS_TRANSCRIPTS_DIR")))
                    recordings (when issue (not-empty (System/getenv "SIMMIS_RECORDINGS_DIR")))
                    leases (atom {})
                    speech (speech/address (System/getenv "SIMMIS_SPEECH_URL"))
                    narrate (local-narrator speech)
                    sessions (atom {})
                    observations (observation-pool)
                    signal! (partial ops/call-presence! instance)
                    session-host (assoc instance :sessions sessions)
                    attending? (fn [{:keys [actor room session membership]}]
                                 (and (= actor (:actor (active session-host session)))
                                      (= membership (call-membership instance actor room))))
                    sharing {:shares (atom {}) :share-screen! (partial ops/share-screen! instance)
                             :save-picture! (partial screens/save-picture! (:screens instance))
                             :add-video! (partial screens/add-video! (:screens instance))
                             :add-speech! (partial screens/add-speech! (:screens instance))}
                    checked (atom 0)
                    expire! #(locking (:fence instance)
                               (sharing/expire! sharing attending?)
                               (let [now (System/currentTimeMillis)]
                                 (when (< 3600000 (- now @checked))
                                   (reset! checked now)
                                   (screens/expire! (:screens instance) now)))
                               (when issue (attendance/expire! leases signal! attending?)))
                    receive! (partial ops/receive-meeting! instance (partial meeting/conference-id id))
                    hear! (when speech-secret
                            (meeting/listener speech-secret (partial ops/hear! instance (partial meeting/conference-id id))))
                    calendars (setting "SIMMIS_ROOM_CALENDARS" map? "a map of room IDs to calendars")]
                (with-open [mailbox (mail/service instance (setting "SIMMIS_MAIL_SOURCES" map? "a map of person IDs to vectors of private mail sources")
                                                  #(some-> (get @streams %) channel/invalidate!))
                            watcher (meeting/watch! inbox receive! expire! recordings
                                                    (partial ops/receive-recording! instance (partial meeting/conference-id id)))]
                  (serve! (merge instance address sharing
                                 {:reviewers reviewers :mail mailbox
                                  :mail-root path :mail-key credential-key :organization-id id
                                  :private-root path :credential-key credential-key
                                  :file-imports (setting "SIMMIS_FILE_IMPORTS" vector? "a vector of source mappings")
                                  :account-offers (connectors/offers (System/getenv "SIMMIS_CONNECTORS_FILE"))
                                  :channels (let [cfg (setting "SIMMIS_SLACK" #(or (map? %) (and (vector? %) (every? map? %)))
                                                                    "a public channel or vector of public channels")]
                                              (mapv #(slack/configuration reviewers %) (if (map? cfg) [cfg] cfg)))
                                  :telegram-stores (telegram-store/stores path (or credential-key
                                                                    (credentials/load-key (System/getenv "SIMMIS_TELEGRAM_KEY_FILE"))) id)
                                  :link-card (link-card/cards)
                                  :telegram-files {:fetch media/fetch :send! media/send!}
                                  :google (google/configuration (:origin address) (System/getenv "SIMMIS_GMAIL_OAUTH_FILE"))
                                  :room-calendars calendars :meeting issue :narrate narrate :transcribe-file (when narrate (file-transcriber speech)) :captions? (some? inbox) :records-calls? (some? recordings) :hear! hear!
                                  :account-mail (account-mail/service (io/file path "account-mail") (account-mail/configuration (not-empty (System/getenv "SIMMIS_SMTP_FILE"))))
                                  :limiter (accounts/limiter) :dev-login dev-login
                                  :leases leases :signal! signal! :sessions sessions :streams streams
                                  :observation-pool observations
                                  :health (health/service path {:observation-stats (:stats observations)
                                                               :diagnostic-stats (:stats observer)
                                                               :machine-group (:machine-group machines)
                                                               :pool-stats (:pool-stats machines)
                                                               :dispatch-stats (:dispatch-stats instance)
                                                               :sessions sessions :streams streams :desks (:desks instance)} metrics-token)})
                          (parse-long port)
                          (fn [bound]
                            (let [local (str "http://127.0.0.1:" bound)]
                              (when invitation
                                (println (str "Set the admin's password at " (or (:origin address) local) "/#join=" invitation)))
                              (println (str "Simmis desktop ready at " local "/")))
                            (flush)
                            @stop))))))))
      (println "Simmis desktop closed")
      (flush)
      (finally
        (try ((:close! machines))
             (finally
               (try ((:stop! observer))
                    (finally (deliver closed true)))))))))
