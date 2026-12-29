(ns is.simm.desktop.server-test
  "Sign-in, invitations and sessions over HTTP, against a real instance."
  (:require [clojure.core.async]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [datahike.api :as d]
            [jsonista.core :as json]
            [dvergr.system.db :as system]
            [dvergr.channels.telegram :as bot]
            [is.simm.desktop.slack :as slack]
            [is.simm.desktop.telegram-connection :as telegram-connection]
            [is.simm.desktop.telegram-store :as telegram-store]
            [is.simm.desktop.accounts :as accounts]
            [is.simm.desktop.controlled-mail :as controlled]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.google-connection :as connection]
            [is.simm.desktop.health :as health]
            [is.simm.desktop.instance :as instance]
            [is.simm.desktop.large :as large]
            is.simm.desktop.live-test
            is.simm.desktop.camera-test
            is.simm.desktop.room-calendar-test
            is.simm.desktop.drive-import-test
            [is.simm.desktop.mail :as mail]
            [is.simm.desktop.mail-sync :as sync]
            [is.simm.desktop.mail-delivery :as mail-delivery]
            [is.simm.desktop.mail-format :as fmt]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.server :as server]
            [is.simm.desktop.conversation-source :as source]
            [is.simm.desktop.telegram :as telegram]
            [is.simm.desktop.telegram-ask :as telegram-ask]
            [is.simm.desktop.trusted-review :as review]
            [is.simm.desktop.sync.channel :as channel]
            [replikativ.logging :as log]
            [taoensso.trove :as trove])
  (:import [java.net URI StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers]))

(def ^:private client (delay (HttpClient/newHttpClient)))

(defn- request! [port path token data & [origin]]
  (let [builder (doto (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path)))
                  (.header "Content-Type" "application/edn")
                  (.header "Origin" (or origin (str "http://127.0.0.1:" port)))
                  (.POST (HttpRequest$BodyPublishers/ofString (pr-str data))))
        _ (when token (.header builder "Authorization" (str "Bearer " token)))
        reply (.send ^HttpClient @client (.build builder) (HttpResponse$BodyHandlers/ofString))]
    (assoc (let [body (edn/read-string (.body reply))] (if (map? body) body {:body body}))
           :status (.statusCode reply))))

(defn- fetch!
  "What Git asks first, with this token as the password."
  [port address token & headers]
  (let [builder (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port address "/info/refs?service=git-upload-pack")))]
    (doseq [[k v] (partition 2 headers)] (.header builder k v))
    (when token
      (.header builder "Authorization" (str "Basic " (.encodeToString (java.util.Base64/getEncoder) (.getBytes (str "me:" token))))))
    (let [reply (.send ^HttpClient @client (.build builder) (HttpResponse$BodyHandlers/ofString))]
      [(.statusCode reply) (.body reply)])))

(def ^:private measuring-token (apply str (repeat 32 "m")))

(defn- with-server [f & [extra]]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory "simmis-server-" (make-array java.nio.file.attribute.FileAttribute 0)))
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (d/create-database config)
      (let [conn (d/connect config) streams (atom {})]
        (try
          (d/transact conn system/schema)
          (organization/install! conn)
          (is (nil? (accounts/ensure-admin! conn {:email "Ada@example.invalid" :name "Ada" :password "correct horse"})))
          (is (nil? (accounts/ensure-admin! conn {:email "other@example.invalid" :name "Eve" :password "second admin"})))
          (instance/with-instance root
            (merge {:organization conn :wake! #(some-> (get @streams %) channel/invalidate!)}
                   (select-keys extra [:credit :allowance]))
            (fn [host]
              (with-open [mailbox (mail/service host (when-let [sources (:mail-sources extra)] (sources conn))
                                                #(some-> (get @streams %) channel/invalidate!))]
                (when-let [running (:test-host extra)]
                  (reset! running (assoc host :mail mailbox :controlled-mail (:controlled-mail extra))))
                (doseq [exercise (remove nil? [f (:again extra)])]
                  (server/serve! (assoc (merge host extra) :mail mailbox :sessions (atom {}) :streams streams
                                      :reviewers (when-let [setup (:review-setup extra)] (setup conn))
                                      :channels (if-let [setup (:channels-setup extra)]
                                                  (setup conn)
                                                  (when-let [external (if-let [setup (:external-setup extra)]
                                                                        (setup conn) (:external extra))]
                                                    [external]))
                                      :telegram-stores (when-let [setup (:stores-setup extra)] (setup conn))
                                      :leases (atom {}) :limiter (accounts/limiter)
                                      :health (health/service root {:sessions (atom {}) :streams streams} measuring-token))
                               0 (fn [port] (exercise (partial request! port) port)))))))
          (finally (d/release conn) (d/delete-database config))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(defn- look!
  "Status and text of a path, asked for by something that is no browser."
  [port path & [token]]
  (let [builder (HttpRequest/newBuilder (URI. (str "http://localhost:" port path)))]
    (when token (.header builder "Authorization" (str "Bearer " token)))
    (let [reply (.send ^HttpClient @client (.build builder) (HttpResponse$BodyHandlers/ofString))]
      [(.statusCode reply) (.body reply)])))

(deftest health-and-measurements
  (with-server
    (fn [_ port]
      (testing "anybody may ask whether it works, under any name"
        (is (= [200 "live\n"] (look! port "/health/live")))
        (is (= [200 "ready\n"] (look! port "/health/ready"))))
      (testing "other paths still need the right name"
        (is (= 403 (first (look! port "/")))))
      (testing "measurements need the token"
        (is (= [401 ""] (look! port "/prometheus")))
        (is (= [401 ""] (look! port "/prometheus" (str measuring-token "m")))))
      (let [[status text] (look! port "/prometheus" measuring-token)]
        (is (= 200 status))
        (doseq [name ["simmis_disk_free_bytes" "simmis_sessions" "jvm_memory_used_bytes" "datahike_connections"]]
          (is (str/includes? text (str "\n" name)) name))
        (is (not (re-find #"(?i)\bada\b|correct horse" text)) "no names, though an id may have these letters"))))
  (testing "without a token there are no measurements"
    (is (= [404 ""] ((health/service "." {} nil) "/prometheus" "Bearer ")))))

(deftest warnings-are-counted-by-kind
  (let [written (atom []) before trove/*log-fn*
        text #(second ((health/service "." {:sessions (atom {}) :streams (atom {})} measuring-token) "/prometheus" (str "Bearer " measuring-token)))]
    (try
      (trove/set-log-fn! (fn [_ _ level id _] (swap! written conj [level id])))
      (let [end! (health/measure!)]
        (log/info ::quiet "Nothing") (log/warn ::odd "Ada wrote this" {:by "Ada"}) (log/error ::odd "Ada again")
        (end!))
      (log/error ::odd "After the end")
      (is (= [[:info ::quiet] [:warn ::odd] [:error ::odd] [:error ::odd]] @written) "all is still written")
      (is (= ["simmis_log_total{kind=\"is.simm.desktop.server-test/odd\",level=\"error\"} 1"
              "simmis_log_total{kind=\"is.simm.desktop.server-test/odd\",level=\"warn\"} 1"]
             (re-seq #"(?m)^simmis_log_total.*server-test.*$" (text))))
      (finally (trove/set-log-fn! before)))))

(deftest the-limit-of-memory-is-found
  (when (.exists (io/file "/sys/fs/cgroup/cgroup.controllers"))
    (is (= (io/file "/sys/fs/cgroup") (last (#'health/groups))))
    (let [[used limit] (#'health/memory)]
      ;; Without a limit there is nothing to say
      (is (or (nil? limit) (< 0 used (inc limit)))))))

(deftest a-server-that-cannot-write-is-not-ready
  (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :read}]
    (d/create-database config)
    (let [conn (d/connect config)]
      (try
        (is (health/ready? "."))
        (clojure.core.async/close! (:transaction-queue (:writer @(:wrapped-atom conn))))
        (is (not (health/ready? ".")))
        (finally (d/release conn) (d/delete-database config))))
    (is (health/ready? "."))))

(deftest large-files-and-tickets
  (with-server
    (fn [post port]
      (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            home (some #(when (:personal? %) %) (:directory (post "/observe" token {})))
            {:keys [id generation]} (first (:memories home))
            scope {:room (:id home) :memory id :generation generation}
            raw (byte-array (* 5 1024 1024) (byte 7))
            save! (fn [token path raw]
                    (post "/command" token
                          (merge scope {:op :save-file :command (str (random-uuid)) :path path
                                        :basis (:revision (post "/command" token (merge scope {:op :files :folder "/"})))
                                        :base64 (.encodeToString (java.util.Base64/getEncoder) raw)})))
            fetch (fn [ticket]
                    (let [reply (.send ^HttpClient @client
                                       (.build (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/file/" ticket))))
                                       (HttpResponse$BodyHandlers/ofByteArray))]
                      [(.statusCode reply) (.body reply)]))
            file (assoc scope :path "Scan.pdf")
            ticket! (fn [token file] (let [t (str (random-uuid))] [t (:status (post "/ticket" token {:ticket t :file file}))]))]
        (is (= 400 (:status (save! nil "Scan.pdf" raw))) "a stranger cannot send much")
        (is (:receipt (save! token "Scan.pdf" raw)))
        (is (= :limit (:error (save! token "Scan.docx" raw))) "Office files are unpacked, so they stay smaller")
        (testing "a ticket fetches one file once"
          (let [[t status] (ticket! token file) [code body] (fetch t)]
            (is (= [200 200] [status code]))
            (is (java.util.Arrays/equals ^bytes raw ^bytes body))
            (is (= 404 (first (fetch t))))))
        (is (= 404 (first (fetch (str (random-uuid))))))
        (is (= 401 (second (ticket! nil file))))
        (is (= 404 (first (fetch (first (ticket! token (assoc file :memory (str (random-uuid)))))))) "it grants nothing the person lacks")
        (testing "what is too large for the history goes beside it, and is played in parts"
          (let [video (byte-array (* 17 1024 1024)) _ (.nextBytes (java.util.Random. 1) video)
                size (alength video)
                head #(:revision (post "/command" token (merge scope {:op :files :folder "/"})))
                cmd (fn [path] (merge scope {:op :save-file :command (str (random-uuid)) :path path :basis (head) :create-only true}))
                ask (fn [token cmd size] (let [t (str (random-uuid))] [t (post "/ticket" token {:ticket t :upload cmd :size size})]))
                send! (fn [ticket ^bytes body]
                        (let [reply (.send ^HttpClient @client
                                           (.build (.POST (.header (.header (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port "/upload/" ticket)))
                                                                            "Origin" (str "http://127.0.0.1:" port))
                                                                   "Content-Type" "application/octet-stream")
                                                          (HttpRequest$BodyPublishers/ofByteArray body)))
                                           (HttpResponse$BodyHandlers/ofString))]
                          [(.statusCode reply) (edn/read-string (.body reply))]))
                get! (fn [path & [part]]
                       (let [reply (.send ^HttpClient @client
                                          (.build (cond-> (HttpRequest/newBuilder (URI. (str "http://127.0.0.1:" port path))) part (.header "Range" (str "bytes=" part))))
                                          (HttpResponse$BodyHandlers/ofByteArray))]
                         {:status (.statusCode reply) :body (.body reply) :header #(.orElse (.firstValue (.headers reply) %) nil)}))
                watch (assoc scope :path "Calls/Team.webm")
                play! (fn [token] (let [t (str (random-uuid))] (post "/ticket" token {:ticket t :file watch :play true}) (str "/play/" t)))]
            (is (= :limit (:error (second (ask token (cmd "Huge.webm") (* 3 1024 1024 1024))))) "refused before it is sent")
            (is (= :stale (:error (second (ask token (assoc (dissoc (cmd "Old.webm") :create-only) :basis (str (random-uuid))) 5)))))
            (is (= 401 (:status (second (ask nil (cmd "Calls/Team.webm") size)))))
            (is (:error (second (ask token (assoc (cmd "Calls/Team.webm") :memory (str (random-uuid))) size))))
            (let [[t] (ask token (cmd "Calls/Team.webm") size)]
              (is (= 400 (first (send! t (byte-array 5)))) "of the size that was asked for"))
            (let [command (cmd "Calls/Team.webm") [t] (ask token command size)
                  _ (is (:receipt (save! token "Meanwhile.pdf" (byte-array 9))))
                  [status reply] (send! t video)]
              (is (= [200 "Calls/Team.webm"] [status (get-in reply [:receipt :path])]) (str "onto what was saved meanwhile " (:error reply)))
              (let [again (fn [command raw] (second (send! (first (ask token command (alength ^bytes raw))) raw)))
                    other (doto (aclone video) (aset 7 (byte (if (= 1 (aget video 7)) 2 1))))]
                (is (= (:receipt reply) (:receipt (again command video))) "sent again, it is the first result")
                (is (= :conflict (:error (again (assoc command :path "Other.webm") video))) "for this file only")
                (is (= :conflict (:error (again command other))) "also of the same size"))
            (is (= :limit (:error (second (ask token (cmd "Huge.xlsx") size)))) "Office files are read")
            (testing "who signs out meanwhile saves nothing"
              (let [other (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                    [t] (ask other (cmd "Late.webm") size) stored large/put!]
                (with-redefs [large/put! (fn [& args] (post "/logout" other {}) (apply stored args))]
                  (is (= :denied (:error (second (send! t video))))))))
              (is (= 404 (first (send! t (byte-array 5))))))
            (testing "what an admin decides about erasing is answered with a receipt"
              (let [command (cmd "Gone.webm") [t] (ask token command 9) _ (send! t (byte-array 9 (byte 3)))
                    asked (post "/command" token (merge scope {:op :ask-erasure :command (str (random-uuid)) :path "Gone.webm" :revision (head)}))
                    decide #(post "/command" token {:op :decide-erasure :command (str (random-uuid)) :erasure (get-in asked [:receipt :id]) :decision %})]
                (is (= ["refused" :decided] [(get-in (decide "refused") [:receipt :decision]) (:error (decide "approved"))]))))
            (is (= [{:path "Calls/Team.webm" :size size}] (:files (post "/command" token (merge scope {:op :files :folder "Calls"})))))
            (is (= {:binary true :size size} (select-keys (:document (post "/command" token (assoc watch :op :files))) [:binary :size :state])))
            (let [address (play! token)]
              (let [{:keys [status body header]} (get! address "10-19")]
                (is (= [206 "video/webm" (str "bytes 10-19/" size)] [status (header "content-type") (header "content-range")]))
                (is (java.util.Arrays/equals (java.util.Arrays/copyOfRange video 10 20) ^bytes body)))
              (is (java.util.Arrays/equals video ^bytes (:body (get! address))) "as often as the player asks")
              (is (= 404 (:status (get! (str/replace address "/play/" "/file/")))))
              (let [[t] (ticket! token watch) {:keys [status body header]} (get! (str "/file/" t))]
                (is (= [200 "attachment"] [status (header "content-disposition")]))
                (is (java.util.Arrays/equals video ^bytes body))
                (is (= 404 (:status (get! (str "/file/" t))))))
              (is (:receipt (post "/command" token (merge scope {:op :arrange-files :kind "hide" :command (str (random-uuid)) :basis (head) :files [{:path "Calls/Team.webm"}]}))))
              (is (= 404 (:status (get! address))) "hidden while it plays"))))
        (let [[t] (ticket! token file)]
          (post "/logout" token {})
          (is (= 404 (first (fetch t))) "it ends with the session"))))))

(deftest people-over-http
  (with-server
    (fn [post _]
      (let [login #(post "/login" nil {:email %1 :password %2})
            command (fn [token op args] (post "/command" token (merge {:op op :command (str (random-uuid))} args)))
            ada (login "ada@example.invalid " "correct horse")
            home #(some (fn [r] (when (:personal? r) (:id r))) (:directory (post "/observe" % {})))]
        (testing "signing in"
          (is (= ["Ada" 200] ((juxt :name :status) ada)))
          (is (= [:login 401] ((juxt :error :status) (login "ada@example.invalid" "wrong horse!"))))
          (is (= [:login 401] ((juxt :error :status) (login "nobody@example.invalid" "wrong horse!"))))
          (is (= 401 (:status (login "other@example.invalid" "second admin"))) "only an empty instance takes a first admin")
          (is (= 401 (:status (login nil nil))))
          (is (= 401 (:status (post "/observe" nil {}))))
          (is (= 401 (:status (post "/command" "forged" {:op :rooms}))))
          (is (= 403 (:status (post "/login" nil {} "https://elsewhere.invalid")))))
        (let [invite (command (:token ada) :add-person {:name "Kim" :email "kim@example.invalid"})
              secret (:invitation invite)
              kim-id (get-in invite [:receipt :id])
              join #(post "/join" nil {:invitation %1 :password %2})]
          (testing "an invitation works once, for whoever holds it"
            (is (= [:login 401] ((juxt :error :status) (login "kim@example.invalid" ""))))
            (is (= [:password 400] ((juxt :error :status) (join secret "short"))))
            (is (= [:invitation 401] ((juxt :error :status) (join "guess" "long enough password"))))
            (let [kim (join secret "long enough password")]
              (is (= ["Kim" kim-id 200] ((juxt :name :actor :status) kim)))
              (is (= :invitation (:error (join secret "another password"))))
              (is (= :joined (:error (command (:token ada) :invite {:person kim-id}))))
              (testing "each sees only their own room, whatever they ask for"
                (let [[a k] (map (comp home :token) [ada kim])]
                  (is (and a k (not= a k)))
                  (doseq [[who other] [[ada k] [kim a]]]
                    (is (= :denied (:error (command (:token who) :post {:room other :text "Hello"}))))
                    (is (nil? (get-in (post "/observe" (:token who) {:rooms [other]}) [:loaded other]))))))
              (testing "only admins see accounts"
                (is (re-find #"kim@example" (pr-str (:settings (post "/observe" (:token ada) {})))))
                (is (not (re-find #"@example" (pr-str (:settings (post "/observe" (:token kim) {})))))))
              (testing "changing a password ends the other sessions"
                (let [second-kim (login "kim@example.invalid" "long enough password")
                      change #(post "/password" (:token kim) {:current %1 :password %2})]
                  (is (= :login (:error (change "not this one" "a brand new password"))))
                  (is (= :password (:error (change "long enough password" "short"))))
                  (is (= 200 (:status (post "/observe" (:token second-kim) {}))))
                  (is (:changed (change "long enough password" "a brand new password")))
                  (is (= 401 (:status (post "/observe" (:token second-kim) {}))))
                  (is (= 200 (:status (post "/observe" (:token kim) {}))))
                  (is (= 401 (:status (login "kim@example.invalid" "long enough password"))))))
              (testing "suspension ends the session at once, and restoring does not revive it"
                (is (:receipt (command (:token ada) :set-status {:person kim-id :status "suspended"})))
                (is (= 401 (:status (post "/observe" (:token kim) {}))))
                (is (= 401 (:status (login "kim@example.invalid" "a brand new password"))))
                (is (:receipt (command (:token ada) :set-status {:person kim-id :status "active"})))
                (is (= 401 (:status (post "/observe" (:token kim) {}))))
                (is (= 200 (:status (login "kim@example.invalid" "a brand new password")))))
              (testing "signing out"
                (is (= 200 (:status (post "/logout" (:token ada) {}))))
                (is (= 401 (:status (post "/observe" (:token ada) {}))))))))))))

(deftest git-over-http
  (with-server
    (fn [post port]
      (let [{session :token} (post "/login" nil {:email "ada@example.invalid" :password "correct horse"})
            command (fn [op args] (post "/command" session (merge {:op op :command (str (random-uuid))} args)))
            {:keys [token receipt]} (command :create-token {:name "Laptop"})
            {:keys [id git]} (first (:memories (first (:directory (post "/observe" session {})))))]
        (is (str/ends-with? git (str (subs id 0 8) ".git")))
        (is (= 200 (first (fetch! port git token))))
        (is (= 401 (first (fetch! port git nil))))
        (is (= 401 (first (fetch! port git session))) "a session is not a token")
        (is (= 404 (first (fetch! port "/git/other-00000000.git" token))))
        (is (= 403 (first (fetch! port git token "Origin" (str "http://127.0.0.1:" port)))) "not from a page")
        (is (= 401 (:status (post "/observe" token {}))) "a token is not a session")
        (let [missing {:memory id :proposal (str (random-uuid))}]
          (is (= :missing (:error (post "/command" session (assoc missing :op :read-proposal)))))
          (is (= :denied (:error (post "/command" session {:op :read-proposal :memory (str (random-uuid)) :proposal id})))))
        (is (:receipt (command :revoke-token {:token (:id receipt)})))
        (is (= 401 (first (fetch! port git token))))))))

(deftest whole-numbers-of-json-can-be-stored
  (is (= [Long Long] (map class (vals (json/read-value "{\"microdollars\":64,\"megabytes\":5000000000}" server/mapper))))))

(deftest private-review-socket
  (when (= "Linux" (System/getProperty "os.name"))
    (let [dir (Files/createTempDirectory "review-" (make-array FileAttribute 0))
          path (.resolve dir "review.sock")
          prompt {:id (str (random-uuid)) :review {:label "One\ntwo"}}
          ask #(#'review/ask! path prompt)]
      (try
        (with-open [listener (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
                               (.bind (UnixDomainSocketAddress/of path)))]
          (Files/setPosixFilePermissions dir (PosixFilePermissions/fromString "rwxr-xr-x"))
          (is (nil? (ask)))
          (Files/setPosixFilePermissions dir (PosixFilePermissions/fromString "rwx------"))
          (let [peer (future
                       (with-open [socket (.accept listener)]
                         (let [request (json/read-value (.readAllBytes (Channels/newInputStream socket)) server/mapper)]
                           (.write (Channels/newOutputStream socket) (.getBytes ^String (:id request) "US-ASCII"))
                           request)))]
            (is (= (:id prompt) (ask)))
            (is (= prompt (deref peer 5000 :timeout)))))
        (finally (Files/deleteIfExists path) (Files/deleteIfExists dir))))))

(defn- paired [answer]
  (fn [conn]
    {(str (:id (organization/account @conn "ada@example.invalid"))) #(@answer %)}))

(deftest paired-client-grant
  (let [answer (atom (constantly nil))]
    (with-server
      (fn [post _]
        (let [login #(:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              owner (login)
              room (first (:directory (post "/observe" owner {})))
              memory (first (:memories room))
              path {:room (:id room) :memory (:id memory) :generation (:generation memory)}
              ask #(post "/mcp-client" owner %)
              grant (assoc path :action "grant" :label "Hermes" :minutes 15 :reference "ab01f012")
              clients #(-> (post "/mcp-client" % {:action "list"}) :clients)
              prior (atom nil)]
          (is (= :denied (:error (ask (dissoc grant :reference)))))
          (is (= :denied (:error (ask (assoc grant :confirmed true)))))
          (is (= :unavailable (:error (ask grant))))
          (reset! answer (fn [{:keys [id]}] (reset! prior id) ""))
          (is (= :declined (:error (ask grant))))
          (reset! answer (fn [_] @prior))
          (is (= :declined (:error (ask grant))))
          (reset! answer :id)
          (with-redefs [review/lifetime-ms 0]
            (is (= :changed (:error (ask grant)))))
          (is (empty? (clients owner)))
          (let [seen (atom nil)
                nested (atom nil)]
            (reset! answer (fn [prompt]
                             (reset! seen (:review prompt))
                             (reset! nested (ask grant))
                             (:id prompt)))
            (let [{:keys [token id]} (ask grant)]
              (is (= :denied (:error @nested)))
              (is (= {:action "mcp-read" :path path :label "Hermes" :minutes 15 :reference "ab01f012"
                      :room (:title room) :memory (:title memory)} @seen))
              (is (string? token))
              (is (= [id] (mapv :id (clients owner))))
              (is (= id (:revoked (ask {:action "revoke" :id id}))))))
          (reset! answer (fn [{:keys [id]}] (post "/logout" owner {}) id))
          (is (= 401 (:status (ask grant))))
          (is (empty? (clients (login))))))
      {:review-setup
       (fn [conn]
         (let [actor (str (:id (organization/account @conn "ada@example.invalid")))
               file (str "/tmp/" (random-uuid) "/review.sock")]
           (doseq [invalid [nil {} {actor "relative"} {(str (random-uuid)) file}
                            {actor file (str (random-uuid)) file}]]
             (is (thrown? clojure.lang.ExceptionInfo (review/reviewers conn invalid))))
           (reset! answer (get (review/reviewers conn {actor file}) actor))
           ((paired answer) conn)))})))

(deftest an-assistant-reads-one-memory-until-disconnected
  (with-server
    (fn [post port]
      (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            home (first (:directory (post "/observe" owner {})))
            {:keys [id generation]} (first (:memories home))
            path {:room (:id home) :memory id :generation generation}
            grant (assoc path :label "Hermes" :action "grant" :minutes 15)
            {token :token client-id :id} (post "/mcp-client" owner grant)
            rpc (fn [method params]
                  (let [origin (str "http://127.0.0.1:" port)
                        body (json/write-value-as-string {:jsonrpc "2.0" :id 1 :method method :params params})
                        request (-> (HttpRequest/newBuilder (URI. (str origin "/mcp")))
                                    (.header "Origin" origin)
                                    (.header "Content-Type" "application/json")
                                    (.header "Authorization" (str "Bearer " token))
                                    (.POST (HttpRequest$BodyPublishers/ofString body)) .build)
                        response (.send ^HttpClient @client request (HttpResponse$BodyHandlers/ofString))]
                    (assoc (json/read-value (.body response) server/mapper) :status (.statusCode response))))
            call #(rpc "tools/call" {:name %1 :arguments %2})
            result #(json/read-value (get-in % [:result :content 0 :text]) server/mapper)]
        (is (string? token))
        (is (some #(= path (select-keys % (keys path))) (:choices (post "/mcp-client" owner {:action "choices"}))))
        (is (= :denied (:error (post "/mcp-client" owner (update grant :generation inc)))))
        (is (= 401 (:status (post "/command" token {:op :rooms}))))
        (is (= 401 (:status (post "/mcp-client" token grant))))
        (is (:result (rpc "initialize" {:protocolVersion "2025-03-26" :clientInfo {:name "Test" :version "1"} :capabilities {}})))
        (rpc "notifications/initialized" {})
        (is (= #{"simmis_rooms" "simmis_files"} (set (map :name (get-in (rpc "tools/list" {}) [:result :tools])))))
        (is (= [(:id home)] (map :id (:directory (result (call "simmis_rooms" {}))))))
        (is (:error (call "simmis_ask-model" {})))
        (let [head (:revision (result (call "simmis_files" path)))
              file (assoc path :path "Assistant.md")]
          (is (string? head))
          (is (:receipt (post "/command" owner
                              (assoc file :op :save-file :command (str (random-uuid)) :basis head :text "Read this"))))
          (is (= {:error "changed"} (result (call "simmis_files" (assoc file :revision head)))))
          (is (= "Read this" (:text (result (call "simmis_files" file)))))
          (testing "publishing while encoding discards the stale answer and keeps the grant"
            (let [encode @#'server/encode
                  once (atom true)
                  before (:revision (result (call "simmis_files" path)))
                  changed (with-redefs [server/encode
                                        (fn [exchange value]
                                          (let [out (encode exchange value)]
                                            (when (and (:result value) (compare-and-set! once true false))
                                              (post "/command" owner
                                                    (assoc file :op :save-file :command (str (random-uuid))
                                                           :basis before :text "Second")))
                                            out))]
                            (call "simmis_files" file))]
              (is (= [200 -32000] [(:status changed) (get-in changed [:error :code])]))
              (is (= "Second" (:text (result (call "simmis_files" file)))))))
          (is (= {:error "denied"} (result (call "simmis_files" (assoc file :path "../Assistant.md"))))))
        (doseq [invalid [(update path :generation inc) (dissoc path :room) (assoc path :actor "owner")
                         (assoc path :memory (str (random-uuid)))]]
          (is (true? (get-in (call "simmis_files" invalid) [:result :isError]))))
        (testing "restarting the relay can negotiate again on the same grant"
          (is (:result (rpc "initialize" {:protocolVersion "2025-03-26" :clientInfo {:name "Test" :version "2"} :capabilities {}})))
          (rpc "notifications/initialized" {})
          (is (= [(:id home)] (map :id (:directory (result (call "simmis_rooms" {})))))))
        (is (= client-id (:id (first (:clients (post "/mcp-client" owner {:action "list"}))))))
        (is (= client-id (:revoked (post "/mcp-client" owner {:action "revoke" :id client-id}))))
        (is (= 401 (:status (rpc "tools/list" {}))))))))

(deftest what-an-mcp-call-may-hold
  (let [call (fn [name] (mcp/slow? {:method "tools/call" :params {:name name}}))]
    (is (call "simmis_read-proposal"))
    (is (call "simmis_decide-proposal"))
    (is (not-any? call ["simmis_rooms" "read-proposal" nil 7]))
    (is (not (mcp/slow? {:method "tools/list"})))))

(deftest a-password-changed-during-sign-in
  (with-server
    (fn [post _]
      (let [login #(post "/login" nil {:email "ada@example.invalid" :password %})
            token (:token (login "correct horse")) checked (promise) resume (promise)
            matches? accounts/matches?
            late (with-redefs [accounts/matches? (fn [password stored]
                                                   (let [ok (matches? password stored)]
                                                     (when-not (realized? checked) (deliver checked true) (deref resume 30000 nil))
                                                     ok))]
                   (let [late (future (login "correct horse"))]
                     (is (deref checked 30000 false))
                     (is (:changed (post "/password" token {:current "correct horse" :password "battery staple"})))
                     (deliver resume true)
                     @late))]
        (is (= [:login 401] ((juxt :error :status) late)))
        (is (= 200 (:status (login "battery staple"))))))))

(deftest a-browser-stays-signed-in-over-a-restart
  (let [running (atom nil)]
    (with-server
      (fn [_ _]
        (let [restarted #(assoc @running :origin "https://simmis.example" :authority "simmis.example"
                                :fence (Object.) :sessions (atom {}) :limiter (accounts/limiter))
              conn (:organization @running)
              ada {:email "ada@example.invalid" :password "correct horse"}
              eve {:email "eve@example.invalid" :password "second person"}
              invitation (organization/secret)
              _ (organization/change! conn (:id (organization/account @conn (:email ada)))
                  {:op :add-person :command (random-uuid) :name "Eve" :email (:email eve) :role :user
                   :id (random-uuid) :home (random-uuid) :memory (random-uuid)
                   :invite {:secret-hash (organization/digest invitation) :until (java.util.Date. Long/MAX_VALUE)}})
              _ (accounts/join! conn {:invitation invitation :password (:password eve)})
              browser (fn [& [site]]
                        (let [request (doto (com.sun.net.httpserver.Headers.) (.set "Host" (or site "simmis.example")))
                              response (com.sun.net.httpserver.Headers.)]
                          {:cookie #(.getFirst response "Set-Cookie")
                           :keep! #(.set request "Cookie" (first (str/split (.getFirst response "Set-Cookie") #";")))
                           :exchange (proxy [com.sun.net.httpserver.HttpExchange] []
                                       (getRequestHeaders [] request) (getResponseHeaders [] response))}))
              login! (fn [host {:keys [exchange]} data] (#'server/browser-login! host exchange data))
              signed-in? (fn [host {:keys [token]}] (some? (#'server/active host (str "Bearer " token))))
              remembered (fn [host] (let [b (browser)] (is (:token (login! host b (assoc ada :remember true)))) ((:keep! b)) b))]
          (testing "only under the public https address"
            (is (#'server/remember? (restarted) (:exchange (browser))))
            (is (not (#'server/remember? (assoc (restarted) :origin "http://simmis.example") (:exchange (browser)))))
            (is (not (#'server/remember? (restarted) (:exchange (browser "127.0.0.1:47295"))))))
          (testing "only when asked for"
            (let [b (browser)]
              (is (:token (login! (restarted) b ada)))
              (is (nil? ((:cookie b))))
              (is (= {:error :login} (login! (restarted) b {:resume true})))
              (is (= {:error :login} (login! (restarted) b (assoc ada :password "wrong" :remember true))))
              (is (nil? ((:cookie b))))))
          (testing "tabs share a session, and a restart ends only that"
            (let [host (restarted) b (remembered host) secret (second (re-find #"remember=([^;]+)" ((:cookie b))))
                  tab (login! host b {:resume true}) later (restarted) again (login! later b {:resume true})]
              (is (str/includes? ((:cookie b)) "; Secure; HttpOnly; Path=/; SameSite=Lax; Max-Age=2592000"))
              (is (= tab (login! host b {:resume true})))
              (is (= "Ada" (:name again)))
              (is (signed-in? later again))
              (is (not= (:token tab) (:token again)))
              (is (some? (organization/browser-account @conn (organization/digest secret))))
              (is (nil? (organization/browser-account @conn secret)) "a copy of the database signs nobody in")
              (testing "signing out ends it in every tab"
                (#'server/sign-out! later (:exchange b) (str "Bearer " (:token again)))
                (is (str/ends-with? ((:cookie b)) "Max-Age=0"))
                (is (not (signed-in? later again)))
                (is (= {:error :login} (login! (restarted) b {:resume true}))))))
          (testing "another sign-in on this browser replaces it"
            (let [host (restarted) b (remembered host)
                  old (doto (browser) (-> :exchange .getRequestHeaders
                                          (.set "Cookie" (.getFirst (.getRequestHeaders (:exchange b)) "Cookie"))))]
              (is (:token (login! host b eve)))
              (is (str/ends-with? ((:cookie b)) "Max-Age=0"))
              (is (= {:error :login} (login! host old {:resume true})))))
          (testing "it ends in time"
            (let [b (with-redefs [server/remember-seconds -1] (remembered (restarted)))]
              (is (= {:error :login} (login! (restarted) b {:resume true})))))
          (testing "a new password ends all of them"
            (let [host (restarted) b (remembered host) other (remembered host)
                  id (:id (organization/account @conn "ada@example.invalid"))]
              (is (:changed (accounts/change-password! conn (accounts/limiter) nil id {:current "correct horse" :password "battery staple"})))
              (is (nil? (organization/remember-browser! conn id "an old hash" "a hash" (java.util.Date. Long/MAX_VALUE))))
              (doseq [b [b other]] (is (= {:error :login} (login! (restarted) b {:resume true}))))))
          (testing "so does a suspension, for good"
            (let [b (browser)
                  id (:id (organization/account @conn (:email eve)))
                  by (:id (organization/account @conn "ada@example.invalid"))
                  status! #(organization/change! conn by {:op :set-status :command (random-uuid) :person id :status %})]
              (is (:token (login! (restarted) b (assoc eve :remember true))))
              ((:keep! b))
              (status! :suspended)
              (is (= {:error :login} (login! (restarted) b {:resume true})))
              (status! :active)
              (is (= {:error :login} (login! (restarted) b {:resume true})))))))
      {:test-host running})))

(deftest who-is-asking
  (let [address (fn [host from]
                  (#'server/client-address {:authority "simmis.example"}
                   (proxy [com.sun.net.httpserver.HttpExchange] []
                     (getRequestHeaders [] (doto (com.sun.net.httpserver.Headers.)
                                             (.add "Host" host) (.add "X-Forwarded-For" from))))))]
    (is (= "203.0.113.7" (address "simmis.example" "10.0.0.1, 203.0.113.7")) "only what the proxy itself saw")
    (is (nil? (address "127.0.0.1:47295" "203.0.113.7")) "nobody else is believed")
    (is (= (address "simmis.example" "2001:db8:1:2::1") (address "simmis.example" "2001:db8:1:2:ffff::9")))
    (is (not= (address "simmis.example" "2001:db8:1:2::1") (address "simmis.example" "2001:db8:1:3::1")))))

(deftest guessing-is-limited
  (let [limiter (accounts/limiter)
        [config elsewhere] (repeatedly 2 (fn [] {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}))]
    (d/create-database config)
    (d/create-database elsewhere)
    (let [conn (d/connect config) crowd (d/connect elsewhere)
          try! #(accounts/sign-in conn limiter %1 {:email %2 :password "anything at all"})
          errors #(frequencies (map :error (pmap (fn [_] (try! %1 %2)) (range %3))))]
      (try
        (doseq [c [conn crowd]] (d/transact c system/schema) (organization/install! c))
        (is (string? (accounts/ensure-admin! conn {:email "sam@example.invalid" :name "Sam"})) "no password gives an invitation")
        (is (= {:error :login} (try! "here" "sam@example.invalid")) "nobody signs in before joining")
        (testing "attempts made at once count as much as one after another"
          ;; Exercise concurrent admission independently of the hash queue's timeout.
          (with-redefs [accounts/matches? (constantly false)]
            (is (= {:login 9 :limit 6} (errors "here" "Sam@example.invalid" 15)))))
        (is (= {:error :login} (try! "here" "ada@example.invalid")) "other accounts are not affected")
        (is (= {:error :login} (try! "there" "sam@example.invalid")) "nor is the same person elsewhere")
        (testing "trying many accounts from one address is limited too"
          (is (= {:login 39 :limit 3} (frequencies (map #(:error (try! "here" (str % "@example.invalid"))) (range 42))))))
        (testing "but not signing in often"
          (organization/bootstrap! crowd {:id (random-uuid) :home (random-uuid) :memory (random-uuid) :name "Kim"
                                          :email "kim@example.invalid" :password-hash "stored"})
          (with-redefs [accounts/matches? (constantly true)]
            (is (every? :id (repeatedly 60 #(accounts/sign-in crowd limiter "office" {:email "kim@example.invalid" :password "x"}))))))
        (finally (run! d/release [conn crowd]) (run! d/delete-database [config elsewhere]))))))

(deftest a-calendar-is-read-through-the-selected-room
  (let [called (atom [])]
    (with-server
      (fn [post _]
        (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              home (:id (first (:directory (post "/observe" token {}))))
              calendar #(post "/command" token {:op :calendar :date "2026-04-02" :room %})]
          (is (= :denied (:error (calendar (str (random-uuid))))))
          (is (empty? @called))
          (is (= [{:title "Standup"}] (get-in (calendar home) [:schedule :events])))
          (is (= [[home "2026-04-02"]] @called))))
      {:room-events (fn [room interval]
                      (swap! called conj [room (:date interval)])
                      {:events [{:title "Standup"}]})})))

(def ^:private google-account (str (random-uuid)))

(defn- private-mail [file work]
  {:mail-sources
   (fn [conn]
     {(str (:id (organization/account @conn "ada@example.invalid")))
      [{:address "personal@example.invalid" :folder "INBOX" :provider "gmail" :google-account google-account :file (.getAbsolutePath file)}
       {:address "work@example.invalid" :folder "INBOX" :provider "briefkasten" :file (.getAbsolutePath work)}]})})

(def ^:private sample-mail
  {:address "personal@example.invalid" :folder "INBOX" :provider "gmail" :google-account google-account :observed 1000
   :messages (mapv (fn [id thread date text]
                     {:id id :thread thread :date date :from "Bob" :to "Ada" :subject "Review" :text text
                      :hidden "unprojected" :attachments [{:name "notes.txt" :data "SGk="}]})
                   ["b" "a" "c"] ["pair" "pair" "different"] [2000 1000 1500]
                   ["Later" "Private agenda" "Unrelated"])})

(deftest gmail-withdrawal-interrupts-a-stalled-response
  (let [owner (random-uuid)
        offer (assoc (select-keys sample-mail [:address :provider :folder :google-account]) :file "/unused")
        base {:fence (Object.) :organization (atom nil)}
        connection {:connected? true :generation 1 :revision (random-uuid)}
        limits {:now #(System/currentTimeMillis) :permitted? (constantly true) :max-age-ms 60000
                :expires-at (+ (System/currentTimeMillis) 120000) :purge-by (+ (System/currentTimeMillis) 130000)}]
    (with-open [service (mail/service base {(str owner) [offer]} identity)
                listener (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))]
      (.setSoTimeout listener 5000)
      (with-redefs [organization/mail-connection (fn [_ _ _] connection)]
        (let [folder (get-in service [:sources (str owner) 0 :id])
              source (#'controlled/gmail-authority (assoc base :mail service) owner folder ["b"] limits)
              origin (str "http://127.0.0.1:" (.getLocalPort listener))
              fetch (#'google/fixed-reader origin #"/profile" (constantly "fixture"))
              stopped (promise)
              pending (future ((:refresh! source)
                               (fn [& _]
                                 (try (fetch "/profile" {} 1024)
                                      (finally (deliver stopped true))))))]
          (try
            (with-open [peer (.accept listener)]
              (.setSoTimeout peer 5000)
              (let [reader (io/reader (.getInputStream peer))
                    out (.getOutputStream peer)]
                (is (str/starts-with? (.readLine reader) "GET /profile"))
                (loop []
                  (when (seq (.readLine reader)) (recur)))
                ;; A partial body keeps the real Google transport in I/O.
                (.write out (.getBytes "HTTP/1.1 200 OK\r\nContent-Length: 80\r\n\r\n{" "US-ASCII"))
                (.flush out)
                (is (nil? ((:current source) owner folder)))
                (is (= 1 (count @(:withdrawals service))))
                ((:withdraw! source))
                (is (false? (deref pending 5000 :timeout)))
                (is (true? (deref stopped 5000 false)))
                (is (= -1 (try (.read reader) (catch java.net.SocketException _ -1))))
                (is (empty? @(:withdrawals service)))
                (is (not ((:refresh! source) (constantly nil))))))
            (finally ((:withdraw! source)))))))))

(deftest gmail-withdrawal-is-final
  (let [owner (random-uuid)
        offer (assoc (select-keys sample-mail [:address :provider :folder :google-account])
                     :file "/unused")
        base {:fence (Object.) :organization (atom nil)}
        connection (atom {:connected? true :generation 1 :revision (random-uuid)})
        clock (atom 100000)
        limits {:now #(deref clock) :permitted? (constantly true) :max-age-ms 30000 :expires-at 500000 :purge-by 510000}
        rows [(first (:messages sample-mail))]
        cursors (atom [])
        reply {:messages rows :cursor "101"}
        verify (fn [_ source ids previous]
                 (is (not (Thread/holdsLock (:fence base))))
                 (is (= (dissoc offer :file) source))
                 (is (= ["b"] ids))
                 (swap! cursors conj previous)
                 reply)]
    (with-open [service (mail/service base {(str owner) [offer]} identity)]
      (with-redefs [organization/mail-connection (fn [_ _ _] @connection)]
        (let [folder (get-in service [:sources (str owner) 0 :id])
              host (assoc base :mail service)
              open #(#'controlled/gmail-authority host owner folder ["b"] limits)
              current #((:current %) owner folder)
              first-source (open)]
          (testing "the first verification expires without any published rows"
            (let [source (#'controlled/gmail-authority host owner folder ["b"] (assoc limits :max-age-ms 500))
                  entered (promise)
                  interrupted (promise)
                  pending (future ((:refresh! source)
                                   (fn [& _]
                                     (deliver entered true)
                                     (try (deref (promise) 10000 nil)
                                          (catch InterruptedException _ (deliver interrupted true)))
                                     reply)))]
              (is (true? (deref entered 5000 false)))
              (is (false? (deref pending 5000 :timeout)))
              (is (true? (deref interrupted 5000 false)))
              (is (nil? (current source)))
              (is (not ((:refresh! source) verify)))))
          (testing "stalled private reads do not delay removal of an idle snapshot"
            (let [entered (promise)
                  resume (promise)
                  removed (promise)
                  short (#'controlled/gmail-authority host owner folder ["b"] (assoc limits :max-age-ms 100))
                  active (:withdrawals service)]
              (.execute ^java.util.concurrent.Executor (:worker service)
                        ^Runnable (fn [] (deliver entered true) (deref resume 10000 nil)))
              (try
                (is (true? (deref entered 5000 false)))
                (add-watch active :idle (fn [_ _ before after]
                                           (when (and (seq before) (empty? after)) (deliver removed true))))
                (is ((:refresh! short) verify))
                (is (true? (deref removed 5000 false)))
                (is (nil? (current short)))
                (is (not ((:refresh! short) verify)))
                (finally
                  (remove-watch active :idle)
                  (deliver resume true)
                  (reset! cursors [])))))
          (is (nil? (current first-source)))
          (is (true? ((:refresh! first-source) verify)))
          (is (not (contains? (first (:messages (current first-source))) :attachments)))
          (is (nil? ((:current first-source) (random-uuid) folder)))
          (is (nil? ((:current first-source) owner (random-uuid))))
          (let [before (current first-source)]
            (swap! clock + 20000)
            (is ((:refresh! first-source) verify))
            (is (= [nil "101"] @cursors))
            (is (not-any? (current first-source) [:cursor :timer]))
            (is (= 1 (.size (.getQueue ^java.util.concurrent.ScheduledThreadPoolExecutor (:deadlines service)))))
            (swap! clock + 15000)
            (is (= (:authorization before) (:authorization (current first-source))))
            (is (< (:verified-at before) (:verified-at (current first-source))))
            (swap! (:approvals first-source) assoc (random-uuid) {:audience {:readers #{owner}}})
            (swap! clock + 15000)
            (is (nil? (current first-source)))
            (is (empty? @(:approvals first-source)))
            (is (not ((:refresh! first-source) verify)))
            (let [fresh (open)]
              (is ((:refresh! fresh) verify))
              (is (not= (:authorization before) (:authorization (current fresh))))))
          (doseq [lost [(fn [& _] (throw (ex-info "source unavailable" {})))
                        (constantly {:messages rows}) (constantly (assoc reply :messages []))
                        (constantly (assoc-in reply [:messages 0 :thread] "moved"))
                        (constantly (assoc-in reply [:messages 0 :text] "edit"))]]
            (let [source (open)]
              (is ((:refresh! source) verify))
              (is (false? ((:refresh! source) lost)))
              (is (nil? (current source)))
              (is (not ((:refresh! source) verify)))))
          (testing "withdrawal wins over a verification already in flight"
            (let [source (open)
                  entered (promise)
                  resume (promise)
                  pending (future ((:refresh! source) (fn [& _] (deliver entered true) (deref resume 5000 nil))))]
              (is (= true (deref entered 5000 false)))
              ((:withdraw! source))
              (deliver resume reply)
              (is (false? (deref pending 5000 :timeout)))
              (is (nil? (current source)))))
          (testing "a late reply cannot follow a replacement connection"
            (let [source (open)]
              (is (false? ((:refresh! source) (fn [& _]
                                                (swap! connection assoc :revision (random-uuid) :generation 3)
                                                reply))))
              (is (nil? (current source))))))))))

(defn- with-mail-organization [config owner room f]
  (let [new? (not (d/database-exists? config))]
    (when new? (d/create-database config))
    (let [conn (d/connect config)]
      (try
        (when new?
          (d/transact conn system/schema)
          (organization/install! conn)
          (organization/bootstrap! conn {:id owner :home (random-uuid) :memory (random-uuid)
                                         :name "Ada" :email "ada@example.invalid" :password-hash "set"})
          (organization/change! conn owner {:op :create-room :command (random-uuid) :title "Sales"
                                            :id room :memory (random-uuid)}))
        (let [host {:fence (Object.) :organization conn :reviewing (atom #{}) :reviewers {(str owner) :id}}
              offer (assoc (select-keys sample-mail [:address :provider :folder :google-account]) :file "/unused")]
          (with-open [mailbox (mail/service host {(str owner) [offer]} identity)]
            (let [folder (get-in mailbox [:sources (str owner) 0 :id])]
              (when new?
                (organization/change! conn owner {:op :select-mail :command (random-uuid)
                                                  :source folder :connect true}))
              (let [actor (str owner)
                    key [actor (str folder)]
                    snapshot (with-redefs [fmt/read-copy (fn [_] {:messages (fmt/validate offer sample-mail)
                                                                  :observed 1000 :partial? false})]
                               (mail/load-folder offer))]
                (swap! (:cache mailbox) assoc key {:snapshot snapshot :last-read (System/currentTimeMillis)
                                                   :connection (str (:revision (organization/mail-connection @conn owner folder)))})
                (f (assoc host :mail mailbox) folder)))))
        (finally (d/release conn))))))

(deftest wider-private-copy-keeps-the-room-review-limit
  (let [owner (random-uuid) actor (str owner) room (random-uuid)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (with-mail-organization config owner room
        (fn [{:keys [mail] :as host} folder]
          (let [key [actor (str folder)]
                path [:snapshot :threads]
                request {:memory (str folder) :generation 1 :conversations? true
                         :revision (get-in @(:cache mail) [key :snapshot :revision])
                         :preview {:room (str room) :scope :folder}}
                read! #(mail/observe host actor % nil)
                message (first (:messages sample-mail))]
            (swap! (:cache mail) assoc-in (into [key] path)
                   [(mapv #(assoc message :id (str %)) (range 51))])
            (let [full (read! request)]
              (is (= 51 (count (:messages full))))
              (is (false? (:can-review? full)))
              (is (nil? (mail/review-plan host actor {:request request :head (:head full)}))))
            (is (:can-review? (read! (assoc request :thread "pair" :preview {:room (str room) :message "3"})))))))
      (finally (d/delete-database config)))))

(deftest standing-private-mail-sync
  (let [owner (random-uuid) actor (str owner)
        root (.toFile (Files/createTempDirectory "sync" (make-array FileAttribute 0)))
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        now (atom 1000) copies (atom []) before (atom (fn [])) answer (atom (constantly ""))
        file (io/file root "stage")]
    (try
      (spit file (json/write-value-as-string sample-mail))
      (with-mail-organization config owner (random-uuid)
        (fn [host _]
          (let [offer (assoc (select-keys sample-mail [:address :provider :folder :google-account])
                             :file (str (io/file root "copy")) :window 150 :sync {:credential-file "/private"})
                h (assoc host :mail-root root :organization-id (random-uuid)
                         :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
                         :reviewers {actor #(@answer %)}
                         :refresh-mail! (fn [_ _ allowed? commit!]
                                          (is (allowed?))
                                          (@before)
                                          (commit! file #(swap! copies conj @now))
                                          {:partial true}))]
            (with-open [m (mail/service h {actor [offer]} identity)]
              (let [host (assoc h :mail m)
                    start #(assoc host :mail-sync (sync/service host (fn [] @now)))
                    id (str (get-in m [:sources actor 0 :id]))
                    tick #(get-in % [:mail-sync :tasks [actor id] :tick!])
                    status #(first (mail/settings % actor))
                    initial (start)
                    change #(sync/change! %1 actor (constantly true) %2)]
                (is (:changed (mail/change! host actor {:selection id :connect true})))
                (let [request (select-keys (status initial) [:selection :revision])]
                  (is (= :declined (:error (change initial request))))
                  (is (empty? @copies))
                  (reset! answer (fn [p]
                                   (is (= "mail-sync-v1" (get-in p [:review :action])))
                                   (is (= 150 (get-in p [:review :limit])))
                                   (:id p)))
                  (is (:changed (change initial request)))
                  ((tick initial))
                  (is (= [1000] @copies))
                  (is (true? (get-in (status initial) [:sync :partial])))
                  (is (not (str/includes? (pr-str (status initial)) "/private")))
                  ((get-in initial [:mail-sync :stop!]))
                  (let [bad (assoc host :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array (repeat 32 1)) "AES"))
                        locked (assoc bad :mail-sync (sync/service bad #(deref now)))]
                    (is (get-in (status locked) [:sync :locked?]))
                    (is (= :denied (:error (change locked request))))
                    ((tick locked)))
                  (let [restarted (start)
                        stop (assoc request :stop (get-in (status restarted) [:sync :id]))]
                    ((tick restarted))
                    (is (= [1000] @copies))
                    (swap! now + sync/interval)
                    ((tick restarted))
                    (is (= [1000 @now] @copies))
                    (reset! before #(is (:changed (change restarted stop))))
                    (swap! now + sync/interval)
                    ((tick restarted))
                    (is (= 2 (count @copies)))
                    (is (= {} (:sync (status restarted))))
                    (is (:changed (change restarted request)))
                    (is (= :changed (:error (change restarted stop))))
                    (swap! now + sync/lifetime)
                    ((tick restarted))
                    (is (= {} (:sync (status restarted))))
                    (is (:changed (change restarted request)))
                    (is (:changed (mail/change! host actor (assoc request :connect false))))
                    ((tick restarted))
                    (is (= 2 (count @copies)))
                    (testing "changing the approved window and back cannot revive a schedule"
                      (let [fresh (select-keys (status restarted) [:selection :revision])]
                        (is (:changed (mail/change! host actor (assoc fresh :connect true)))))
                      (is (:changed (change restarted (select-keys (status restarted) [:selection :revision]))))
                      ((get-in restarted [:mail-sync :stop!]))
                      (doseq [size [120 150]]
                        (with-open [next-mail (mail/service h {actor [(assoc offer :window size)]} identity)]
                          (let [next-host (assoc h :mail next-mail)
                                next-host (assoc next-host :mail-sync (sync/service next-host #(deref now)))]
                            (is (= id (:selection (status next-host))))
                            (is (false? (:connected? (status next-host))))
                            (is (nil? (get-in (status next-host) [:sync :id])))
                            ((get-in next-host [:mail-sync :stop!])))))))))))))
      (finally
        (d/delete-database config)
        (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest private-delivery-through-the-desktop
  (when (Boolean/getBoolean "simmis.test.room-mail")
    (let [root (.toFile (Files/createTempDirectory "mail-desktop" (make-array FileAttribute 0)))
          file (io/file root "copy.json")
          source (assoc (select-keys sample-mail [:address :folder :provider :google-account])
                        :file (.getAbsolutePath file) :sync {:credential-file "/read"}
                        :delivery {:via :gmail :credential-file "/send"})
          reviews (atom [])
          submitted (atom [])]
      (try
        (spit file (json/write-value-as-string sample-mail))
        (with-server
          (fn [post port]
            (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                  item #(first (get-in (post "/observe" owner {}) [:settings :personal :mail]))]
              (is (:changed (post "/mail-connection" owner (assoc (select-keys (item) [:selection :revision]) :connect true))))
              (is (= :gmail (get-in (item) [:delivery :via])))
              (let [{:keys [exit err]} (shell/sh "node" "test/mail-reply.cjs" (str port) "delivery")]
                (is (zero? exit) err))
              (is (= ["mail-send-v1"] (mapv :action @reviews)))
              (is (= [["personal@example.invalid" "sam@example.invalid" "Final text"]]
                     (mapv (juxt :from :to :text) @submitted)))
              (is (= @reviews @submitted))
              (is (= :accepted (get-in (item) [:delivery :outcome])))))
          {:mail-sources (fn [conn] {(str (:id (organization/account @conn "ada@example.invalid"))) [source]})
           :mail-root root :organization-id (random-uuid)
           :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
           :review-setup (paired (atom (fn [{:keys [review id]}] (swap! reviews conj review) id)))
           :prepare-send! (fn [_ _ envelope allowed?]
                            (when (allowed?) (fn [] (swap! submitted conj envelope) true)))})
        (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true)))))))

(deftest reviewed-private-mail-delivery
  (let [owner (random-uuid) actor (str owner)
        root (.toFile (Files/createTempDirectory "mail-send" (make-array FileAttribute 0)))
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        sending (atom nil) sends (atom []) check! (atom (fn [])) result (atom false) answer (atom (constantly ""))]
    (try
      (with-mail-organization config owner (random-uuid)
        (fn [{:keys [mail organization] :as host} id]
          (let [selection (str id)
                k [actor selection]
                offer (assoc (get-in mail [:sources actor 0]) :sync {:credential-file "/read"}
                             :delivery {:via :gmail :credential-file "/send"})
                h (assoc host :mail (assoc-in mail [:sources actor 0] offer)
                         :mail-root root :organization-id (random-uuid)
                         :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
                         :reviewers {actor #(@answer %)}
                         :mail-sync {:tasks {k {:prepare true}}}
                         :prepare-send! (fn [_ target envelope allowed?]
                                          (is (= "a" (:id target)))
                                          (is (allowed?))
                                          (@check!)
                                          (fn [] (when @sending (@sending)) (swap! sends conj envelope) @result)))
                start #(assoc h :delivery (mail-delivery/service h))
                host (start)
                status #(get-in (first (mail/settings % actor)) [:delivery])
                request {:memory selection :generation 1 :thread "pair" :conversations? true
                         :revision (get-in @(:cache mail) [k :snapshot :revision])}
                call (fn [action]
                       {:action action :request request :message "a"
                        :basis (get-in @(:cache mail) [k :replies "a" :version])})
                draft! #(do (is (:changed (mail/rehearse-reply! host actor (call :edit))))
                            (is (:changed (mail/rehearse-reply! host actor
                                          (assoc (call :review) :to "bob@example.invalid" :text "Hi Sam")))))
                send! #(mail-delivery/change! %1 actor (constantly true) %2)]
            (is (some? (organization/mail-connection @organization owner id)))
            (draft!)
            (is (= :declined (:error (send! host (call :send)))))
            (reset! answer (fn [{:keys [id review]}]
                             (is (= ["mail-send-v1" "bob@example.invalid" "Hi Sam"]
                                    ((juxt :action :to :text) review)))
                             id))
            (reset! check! #(is (:changed (mail/rehearse-reply! host actor (call :edit)))))
            (is (= :unavailable (:error (send! host (call :send)))))
            (is (empty? @sends))
            (reset! check! (fn []))
            (is (:changed (mail/rehearse-reply! host actor (call :discard))))
            (draft!)
            (let [attempt (call :send)]
              (let [broken (assoc-in (start) [:delivery k :write!] (fn [_] (throw (java.io.IOException.))))]
                (is (= :unavailable (:error (send! broken attempt))))
                (is (= :locked (:outcome (status broken))))
                (is (= attempt (call :send)))
                (is (empty? @sends)))
              (reset! sending #(is (= :sending (:outcome (status host)))))
              (is (= :unknown (:error (send! host attempt))))
              (reset! sending nil)
              (is (= :denied (:error (send! host attempt))))
              (is (= 1 (count @sends)))
              (let [again (start)]
                (is (= :unknown (:outcome (status again))))
                (is (not (str/includes? (pr-str (status again)) "Hi Sam")))
                (draft!)
                (is (= :denied (:error (send! again (call :send)))))
                (reset! answer :id)
                (is (:changed (send! again {:action :resolve :attempt (:basis attempt) :selection selection})))
                (reset! result true)
                (let [last-send (call :send)]
                  (is (:accepted (send! again last-send)))
                  (is (= :denied (:error (send! again last-send))))
                  (is (= :accepted (:outcome (status (start)))))
                  (is (= 2 (count @sends)))))))))
      (finally
        (d/delete-database config)
        (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(defn- google-fixture [response calls]
  {:client-id "synthetic.apps.googleusercontent.com"
   :now #(System/currentTimeMillis)
   :exchange! (fn [params] (swap! calls conj params) @response)
   :reader (fn [token]
             (is (= "synthetic-access" token))
             (fn [path _ _]
               (swap! calls conj path)
               (json/write-value-as-bytes
                (case path
                  "/v1/userinfo" {:sub "synthetic-account" :email_verified true :email (:address sample-mail)}
                  "/gmail/v1/users/me/profile" {:emailAddress (:address sample-mail)}
                  ("/gmail/v1/users/me/messages/a" "/gmail/v1/users/me/messages/b") {}))))
   :verify! (fn [fetch allowed? source ids cursor]
              (is (allowed?))
              (is (= ["a"] ids))
              (is (nil? cursor))
              (is (= "INBOX" (:folder source)))
              (fetch "/gmail/v1/users/me/messages/a" {} 100)
              {:cursor "123" :messages [(second (:messages sample-mail))]})})

(def ^:private google-response
  {:access_token "synthetic-access" :expires_in 3600 :token_type "Bearer"
   :scope "openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/gmail.readonly"})

(deftest google-access-is-bound-to-the-connected-account
  (let [owner (random-uuid) actor (str owner)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}
        now (atom 100000) calls (atom []) response (atom google-response)
        active (atom true)
        provider (assoc (google-fixture response calls) :now #(deref now))]
    (try
      (with-mail-organization config owner (random-uuid)
        (fn [{:keys [fence organization mail] :as host} folder]
          (let [{:keys [current finish! change! sweep!]} (connection/service host provider)
                selection {:selection (str folder) :action :connect
                           :revision (str (:revision (organization/mail-connection @organization owner folder)))}
                change #(locking fence (change! actor (fn [] @active) %))
                start #(let [{:keys [url cookie]} (change selection)]
                         [cookie (str "code=synthetic&state=" (second (re-find #"[?&]state=([^&]+)" url)))])
                complete #(apply finish! %)]
            (is (thrown? Exception (change (assoc selection :scope "send"))))
            (is (thrown? Exception (change (assoc selection :revision "old"))))
            (let [[cookie query :as attempt] (start)]
              (is (false? (finish! "wrong" query)))
              (is (false? (finish! cookie (str query "&code=other"))))
              (is (false? (finish! cookie (str query "&state=other"))))
              (is (false? (finish! cookie (str query "&error=access_denied"))))
              (is (false? (complete attempt)))
              (is (empty? @calls)))
            (let [old (start) attempt (start)]
              (is (false? (complete old)))
              (swap! now + 300000)
              (is (false? (complete attempt)))
              (is (empty? @calls)))
            (doseq [patch [{:scope nil} {:scope "openid email"}
                           {:scope (str (:scope google-response) " https://www.googleapis.com/auth/gmail.send")}
                           {:expires_in 0} {:token_type "other"} {:refresh_token "unrequested"}]]
              (reset! response (merge google-response patch))
              (is (false? (complete (start))))
              (is (nil? (current owner folder))))
            (is (every? map? @calls) "no identity requests without the exact scopes")
            (reset! response google-response)
            (is (false? (complete (start))) "a different subject at the same address")
            (is (nil? (current owner folder)))
            (with-redefs [google/gmail-account (fn [_ _] google-account)]
              (let [attempt (start)]
                (is (true? (complete attempt)))
                (is (false? (complete attempt)))
                (is (= (+ @now 900000) (:expires-at (current owner folder))))
                (is (nil? (current (random-uuid) folder)))
                (is (nil? (current owner (random-uuid))))
                (swap! now + 900000)
                (sweep!)
                (is (empty? @(:withdrawals mail)))
                (is (nil? (current owner folder))))
              (reset! response (assoc google-response :expires_in 3))
              (is (complete (start)))
              (is (= (+ @now 3000) (:expires-at (current owner folder))))
              (reset! active false)
              (is (nil? (current owner folder)))
              (reset! active true)
              (is (nil? (current owner folder)))
              (is (complete (start)))
              (is (:changed (change (assoc selection :action :remove))))
              (is (nil? (current owner folder))))
            (testing "disconnect during account checks wins even if the provider responds late"
              (let [entered (promise) release (promise)]
                (with-redefs [google/gmail-account (fn [_ _] (deliver entered true) (deref release 5000 nil) google-account)]
                  (let [attempt (start)
                        result (future (complete attempt))]
                    (is (= true (deref entered 5000 nil)))
                    (is (false? (complete attempt)))
                    (locking fence
                      (is (:changed (mail/change! host actor (assoc (dissoc selection :action) :connect false)))))
                    (deliver release true)
                    (is (false? (deref result 5000 nil)))
                    (is (nil? (current owner folder)))
                    (is (empty? @(:withdrawals mail))))))))))
      (finally (d/delete-database config)))))

(defn- proxy-request
  "Use the configured public Host and Origin through a loopback test proxy."
  [port path headers data]
  (with-open [socket (java.net.Socket. "127.0.0.1" (int port))]
    (.setSoTimeout socket 10000)
    (let [body (if data (pr-str data) "")
          request (str (if data "POST " "GET ") path " HTTP/1.1\r\nHost: desk.invalid\r\nConnection: close\r\n"
                       "Content-Type: application/edn\r\nContent-Length: " (count body) "\r\n"
                       headers "\r\n\r\n" body)]
      (.write (.getOutputStream socket) (.getBytes request "UTF-8"))
      (str/split (slurp (.getInputStream socket)) #"\r\n\r\n" 2))))

(defn- exercise-gmail-sharing! [post port owner room data read! answer]
  (let [ask #(post "/google/share" owner %)
        prompts (atom [])
        approve (fn [{:keys [id review]}] (swap! prompts conj review) id)
        command #(post "/command" owner (assoc % :command (str (random-uuid))))
        invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
        kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
        member #(command {:op % :room room :person (get-in invite [:receipt :id])})
        latest {:room room :conversations true}
        page #(get-in (post "/observe" kim {:windows {"tab" %}}) [:room-mail :panes "tab"])
        rows #(:rows (page latest))
        preview (fn [choice]
                  (let [request (assoc-in (:request data) [:preview] (assoc choice :room room))
                        request (cond-> request (:scope choice) (dissoc :thread))]
                    {:request request :head (:head (read! request))}))]
    (reset! answer approve)
    (is (= :denied (:error (ask (preview {:scope :folder})))))
    (is (= :denied (:error (ask (preview {:message "a" :audience :members})))))
    (is (empty? @prompts))
    (reset! answer (fn [p] (if (= "gmail-prepare-v1" (get-in p [:review :action])) (:id p) "")))
    (is (= :declined (:error (ask data))))
    (reset! answer (fn [p]
                     (when (= "gmail-share-v1" (get-in p [:review :action]))
                       (is (:receipt (member :add-member))))
                     (:id p)))
    (is (= :changed (:error (ask data))))
    (is (nil? (rows)))
    (is (= :denied (:error (ask data))))
    (reset! answer approve)
    (if (Boolean/getBoolean "simmis.test.room-mail")
      (let [{:keys [exit err]} (shell/sh "node" "test/gmail-share.cjs" (str port))]
        (is (zero? exit) err))
      (is (:shared (ask (preview {:message "a"})))))
    (is (= ["gmail-prepare-v1" "gmail-share-v1"] (mapv :action @prompts)))
    (is (apply = (map :pair @prompts)))
    (is (= ["Private agenda"] (mapv :text (:messages (last @prompts)))))
    (is (= 2 (count (:readers (last @prompts)))))
    (is (= [1] (mapv :count (rows))))
    (let [path (assoc latest :selection (:selection (first (rows))))]
      (is (= ["Private agenda"] (mapv :text (:messages (page path)))))
      (is (:shared (ask (preview {:whole-thread? true}))))
      (is (= [2 1] (mapv :count (rows))))
      (is (:receipt (command {:op :link-memory :mode "detach" :destination room :memory (get-in path [:selection :memory])})))
      (is (nil? (page path)))
      (is (= [2] (mapv :count (rows))))
      (is (:receipt (member :remove-member)))
      (is (:receipt (member :add-member)))
      (is (nil? (rows))))))

(deftest google-check-through-a-private-preview
  (let [answer (atom (constantly "")) calls (atom [])
        file (java.io.File/createTempFile "gmail-pilot" ".json")
        provider (assoc (google-fixture (atom google-response) calls)
                        :verify! (fn [fetch allowed? _ ids _]
                                   (let [messages (zipmap (map :id (:messages sample-mail)) (:messages sample-mail))]
                                     (doseq [id ids]
                                       (is (allowed?))
                                       (fetch (str "/gmail/v1/users/me/messages/" id) {} 100))
                                     {:cursor "123" :messages (mapv messages ids)})))
        account (google/gmail-account ((:reader provider) "synthetic-access") (:address sample-mail))]
    (reset! calls [])
    (try
      (spit file (json/write-value-as-string (assoc sample-mail :google-account account)))
      (with-server
        (fn [post port]
          (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                settings #(first (get-in (post "/observe" owner {}) [:settings :personal :mail]))
                select! #(post "/mail-connection" owner (assoc (select-keys (settings) [:selection :revision]) :connect %))
                begin #(proxy-request port "/google/connect"
                                      (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " owner)
                                      (assoc (select-keys (settings) [:selection :revision]) :action :connect))]
            (is (:changed (select! true)))
            (is (= {} (:google (settings))))
            (is (= :denied (:error (post "/google/connect" owner (assoc (settings) :action :connect)))))
            (let [[headers body] (begin)
                  cookie (second (re-find #"(__Host-simmis-google=[a-f0-9-]+);" headers))
                  url (:url (edn/read-string body))
                  state (second (re-find #"[?&]state=([^&]+)" url))
                  callback #(first (proxy-request port (str "/google/callback?code=one&state=" state)
                                                  (str "Cookie: " %) nil))]
              (is (str/includes? headers "Secure; HttpOnly; Path=/; SameSite=Lax; Max-Age=300"))
              (is (str/starts-with? url "https://accounts.google.com/o/oauth2/v2/auth?"))
              (is (str/includes? url "code_challenge_method=S256"))
              (is (str/includes? (callback "none") "/google/failed"))
              (is (empty? @calls))
              (is (str/includes? (callback cookie) "/google/connected"))
              (is (str/includes? (callback cookie) "/google/failed"))
              (is (= 3 (count @calls)))
              (let [{:keys [code_verifier redirect_uri]} (first @calls)
                    challenge (.encodeToString (.withoutPadding (java.util.Base64/getUrlEncoder))
                                               (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                        (.getBytes ^String code_verifier "UTF-8")))]
                (is (= "https://desk.invalid/google/callback" redirect_uri))
                (is (str/includes? url (str "code_challenge=" challenge)))
                (is (not (str/includes? url code_verifier)))))
            (let [{:keys [selection generation google]} (settings)
                  room (str (random-uuid))
                  request {:memory selection :generation generation :conversations? true}
                  read! #(get-in (post "/observe" owner {:browsers {"p" %}}) [:browsers "p" :data])
                  revision (loop [n 60]
                             (if-let [r (:revision (read! request))] r
                               (when (pos? n) (Thread/sleep 20) (recur (dec n)))))
                  _ (is (= room (get-in (post "/command" owner {:op :create-room :title "Team" :command room}) [:receipt :id])))
                  preview (assoc request :revision revision :thread "pair" :preview {:message "a" :room room})
                  data {:request preview :head (:head (read! preview))}
                  verify #(post "/google/verify" owner (assoc data :head (:head (read! preview))))]
              (is (pos-int? (:until google)))
              (is (= :denied (:error (post "/google/refresh" owner (select-keys (settings) [:selection :revision])))))
              (is (not (str/includes? (pr-str (post "/observe" owner {})) "synthetic-access")))
              (is (= :declined (:error (verify))))
              (is (= 3 (count @calls)))
              (reset! answer (fn [prompt]
                               (is (= "gmail-check-once-v1" (get-in prompt [:review :action])))
                               (:id prompt)))
              (is (= {:verified true :status 200} (verify)))
              (is (= "/gmail/v1/users/me/messages/a" (last @calls)))
              (is (= 4 (count @calls)))
              (is (:share google))
              (exercise-gmail-sharing! post port owner room data read! answer)
              (testing "ending access during trusted review leaves the private copy connected"
                (reset! answer (fn [prompt]
                                 (let [[_ result] (proxy-request port "/google/connect"
                                                                 (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " owner)
                                                                 (assoc (select-keys (settings) [:selection :revision])
                                                                        :action :remove))]
                                   (is (:changed (edn/read-string result))))
                                 (:id prompt)))
                (is (= :changed (:error (verify))))
                (is (= {} (:google (settings))))
                (is (:connected? (settings))))
              (is (:changed (select! false)))
              (is (:changed (select! true)))
              (is (= {} (:google (settings))))
              (is (= :denied (:error (verify))))
              (is (= 9 (count @calls))))))
        {:review-setup (paired answer) :google provider :origin "https://desk.invalid" :authority "desk.invalid"
         :mail-sources (fn [conn]
                         {(str (:id (organization/account @conn "ada@example.invalid")))
                          [(assoc (select-keys sample-mail [:address :folder :provider])
                                  :google-account account :share true :file (str file))]})})
      (finally (io/delete-file file)))))

(deftest refresh-a-private-gmail-copy
  (let [answer (atom (constantly "")) calls (atom [])
        file (java.io.File/createTempFile "private-mail" ".json")
        staged (java.io.File/createTempFile "stage-mail" ".json")
        before-move (atom (fn []))
        provider (assoc (google-fixture (atom google-response) calls)
                        :refresh! (fn [fetch source output commit!]
                                    (is (= (str file) output))
                                    (is (= "INBOX" (:folder source)))
                                    (is (= 120 (:window source)))
                                    (fetch "/gmail/v1/users/me/messages/a" {} 100)
                                    (spit staged (json/write-value-as-string (assoc source :messages [] :observed 2000)))
                                    (@before-move)
                                    (commit! staged #(spit file (slurp staged)))
                                    {:count 0 :partial false}))
        account (google/gmail-account ((:reader provider) "synthetic-access") (:address sample-mail))
        original (json/write-value-as-string (assoc sample-mail :google-account account))]
    (try
      (spit file original)
      (with-server
        (fn [post port]
          (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                invite (post "/command" owner {:op :add-person :command (str (random-uuid))
                                               :role "admin" :name "Eve" :email "other@example.invalid"})
                other (:token (post "/join" nil {:invitation (:invitation invite) :password "second admin"}))
                settings #(first (get-in (post "/observe" owner {}) [:settings :personal :mail]))
                target #(select-keys (settings) [:selection :revision])
                connect #(post "/mail-connection" owner (assoc (target) :connect %))
                refresh #(post "/google/refresh" owner (target))]
            (is (:changed (connect true)))
            (is (= :denied (:error (refresh))))
            (let [[headers body] (proxy-request port "/google/connect"
                                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " owner)
                                                (assoc (target) :action :connect))
                  cookie (second (re-find #"(__Host-simmis-google=[a-f0-9-]+);" headers))
                  state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
              (is (str/includes? (first (proxy-request port (str "/google/callback?code=one&state=" state)
                                                       (str "Cookie: " cookie) nil)) "/google/connected")))
            (is (true? (get-in (settings) [:google :refresh])))
            (is (not (str/includes? (str (settings)) (str file))))
            (reset! calls [])
            (is (= :denied (:error (post "/google/refresh" other (target)))))
            (doseq [patch [{:revision "old"} {:window 200} {:account true} {:file "/unused"}]]
              (is (= :denied (:error (post "/google/refresh" owner (merge (target) patch))))))
            (is (= :declined (:error (refresh))))
            (is (empty? @calls))
            (is (= original (slurp file)))
            (reset! answer (fn [{:keys [id review]}]
                             (is (= {:action "gmail-refresh-v1" :storage "private-plaintext-file" :limit 120
                                     :source (assoc (select-keys sample-mail [:address :provider :folder]) :window 120)} review))
                             id))
            (let [{:keys [selection generation]} (settings)
                  request {:memory selection :generation generation :conversations? true}
                  read! #(get-in (post "/observe" owner {:browsers {"p" request}}) [:browsers "p" :data])]
              (is (= 1000 (loop [n 100]
                             (or (:observed (read!)) (when (pos? n) (Thread/sleep 20) (recur (dec n)))))))
              (is (= {:count 0 :partial false :status 200} (refresh)))
              (is (= ["/gmail/v1/users/me/messages/a"] @calls))
              (is (= 2000 (:observed (read!))))
              (is (= [] (:rows (read!)))))
            (when (Boolean/getBoolean "simmis.test.room-mail")
              (let [{:keys [exit err]} (shell/sh "node" "test/gmail-refresh.cjs" (str port))]
                (is (zero? exit) err)))
            (testing "disconnect after staging prevents replacement"
              (spit file original)
              (reset! before-move #(is (:changed (connect false))))
              (is (= :unavailable (:error (refresh))))
              (is (= original (slurp file)))
              (is (not (:connected? (settings)))))))
        {:review-setup (paired answer) :google provider :origin "https://desk.invalid" :authority "desk.invalid"
         :mail-sources (fn [conn]
                         {(str (:id (organization/account @conn "ada@example.invalid")))
                          [(assoc (select-keys sample-mail [:address :folder :provider])
                                  :google-account account :file (str file) :refresh true :window 120)]})})
      (finally (io/delete-file file) (io/delete-file staged)))))

(defn- mail-grant []
  {:revision (random-uuid) :google-account google-account :permissions #{:gmail-read :mailbox-history}
   :max-age-ms 60000 :expires-at 300000 :purge-by 310000})

(defn- verification-request [host owner folder room]
  (let [actor (str owner)
        request {:memory (str folder) :generation 1 :conversations? true :thread "pair"
                 :revision (get-in @(:cache (:mail host)) [[actor (str folder)] :snapshot :revision])
                 :preview {:room (str room) :message "a"}}
        preview (mail/observe host actor request nil)]
    (is (not (contains? preview :selection)))
    {:request request :head (:head preview)}))

(deftest gmail-room-checks-follow-only-an-approved-selection
  (let [owner (random-uuid) actor (str owner) room (random-uuid)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (with-mail-organization config owner room
        (fn [base folder]
          (let [clock (atom 100000)
                grant (mail-grant)
                approvals (atom {})
                calls (atom [])
                checked (promise)
                row (second (:messages sample-mail))
                connector {:now #(deref clock) :current (fn [_ _] grant)
                           :verify! (fn [_ allowed? _ ids cursor]
                                      (is (allowed?))
                                      (swap! calls conj [ids cursor])
                                      (when cursor (deliver checked true))
                                      {:messages [(cond-> row cursor (assoc :text "Changed"))] :cursor "123"})}
                host (assoc base :gmail-connector connector
                            :controlled-mail {:registry? true :approvals approvals :now (:now connector)})
                enabled (assoc-in host [:mail :sources actor 0 :share] true)
                data (verification-request host owner folder room)
                share #(controlled/share! % actor (constantly true) data)]
            (is (= {:error :denied} (share host)))
            (is (empty? @calls))
            (is (= {:shared true} (share enabled)))
            (is (= 1 (count @approvals)))
            (swap! clock + 30000)
            (is (true? (deref checked 5000 false)))
            (loop [n 100]
              (when (and (pos? n) (seq @approvals)) (Thread/sleep 10) (recur (dec n))))
            (is (= [[["a"] nil] [["a"] "123"]] @calls))
            (is (empty? @approvals))
            (testing "a slow attachment write cannot report expired text as shared"
              (let [change! organization/change!]
                (with-redefs [organization/change!
                              (fn [conn person cmd]
                                (let [result (change! conn person cmd)]
                                  (when (= :attach-conversation (:op cmd)) (swap! clock + 60000))
                                  result))]
                  (is (= {:error :changed} (share enabled)))))
              (is (empty? @approvals)))
            (is (empty? @(get-in host [:mail :withdrawals]))))))
      (finally (d/delete-database config)))))

(deftest independent-gmail-selections-during-refresh
  (let [owner (random-uuid) actor (str owner) room (random-uuid)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (with-mail-organization config owner room
        (fn [{:keys [fence organization] :as base} folder]
          (let [clock (atom 100000)
                approvals (atom {})
                entered (promise) interrupted (promise) release (promise)
                failure (atom :unavailable)
                messages (zipmap (map :id (:messages sample-mail)) (:messages sample-mail))
                provider (assoc (google-fixture (atom google-response) (atom []))
                                :now #(deref clock)
                                :reader (fn [_]
                                          (fn [id _ _]
                                            (case id
                                              "a" (google/check false @failure)
                                              "b" (do (deliver entered true)
                                                      (try (deref release 10000 false)
                                                           (catch InterruptedException _
                                                             (deliver interrupted true)
                                                             (google/check false :unavailable)))))))
                                :verify! (fn [fetch _ _ ids cursor]
                                           (when cursor (fetch (first ids) {} 100))
                                           {:messages (mapv messages ids) :cursor "123"}))
                {:keys [change! finish! current] :as connector} (connection/service base provider)
                host (-> base (assoc-in [:mail :sources actor 0 :share] true)
                         (assoc :gmail-connector connector
                                :controlled-mail {:registry? true :approvals approvals :now (:now connector)}))
                {:keys [cookie url]} (locking fence
                                       (change! actor (constantly true)
                                                {:action :connect :selection (str folder)
                                                 :revision (str (:revision (organization/mail-connection @organization owner folder)))}))
                share (fn [id]
                        (let [request (assoc-in (:request (verification-request host owner folder room)) [:preview :message] id)
                              data {:request request :head (:head (mail/observe host actor request nil))}]
                          (controlled/share! host actor (constantly true) data)))]
            (with-redefs [google/gmail-account (fn [_ _] google-account)]
              (is (finish! cookie (str "code=test&state=" (second (re-find #"[?&]state=([^&]+)" url))))))
            (is (:shared (share "a")))
            (is (:shared (share "b")))
            (let [b (some (fn [[id item]] (when (= ["b"] (get-in item [:manifest :ids])) id)) @approvals)]
              (try
                (swap! clock + 30000)
                (is (true? (deref entered 5000 false)))
                (loop [n 100]
                  (when (and (pos? n) (> (count @approvals) 1)) (Thread/sleep 20) (recur (dec n))))
                (is (= #{b} (set (keys @approvals))))
                (locking fence
                  (organization/change! organization owner {:op :detach :room room :memory b :command (random-uuid)}))
                (is (true? (deref interrupted 5000 false)))
                (is (empty? @approvals))
                (is (some? (current owner folder)))
                (finally (deliver release true))))
            (reset! failure :grant-denied)
            (is (:shared (share "a")))
            (swap! clock + 30000)
            (loop [n 150]
              (when (and (pos? n) (current owner folder)) (Thread/sleep 20) (recur (dec n))))
            (is (nil? (current owner folder)))
            (is (empty? @approvals)))))
      (finally (d/delete-database config)))))

(deftest gmail-reads-need-a-separate-decision
  (let [owner (random-uuid)
        room (random-uuid)
        config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (try
      (with-mail-organization config owner room
        (fn [{:keys [organization] :as base} folder]
          (let [grant (mail-grant)
                current (atom grant)
                asked (atom [])
                answer (atom (constantly nil))
                calls (atom [])
                row (second (:messages sample-mail))
                verified (atom row)
                probe (atom nil)
                connector {:now (constantly 100000)
                           :current (fn [person id] (when (= [person id] [owner folder]) @current))
                           :verify! (fn [revision allowed? _ ids cursor]
                                      (is (not (Thread/holdsLock (:fence base))))
                                      (is (allowed?))
                                      (swap! calls conj [revision ids cursor])
                                      (when @probe (@probe allowed?))
                                      {:messages [@verified] :cursor "123"})}
                host (assoc base :gmail-connector connector
                            :reviewers {(str owner) (fn [p] (swap! asked conj (:review p)) (@answer p))})
                data (verification-request host owner folder room)
                authorize #(controlled/authorize-gmail! host owner data)
                confirm #(controlled/confirm! (assoc host :controlled-mail %1) owner folder %2 "pair" {:message "a"})
                denied {:error :denied}]
            (is (= denied (controlled/authorize-gmail! base owner data)))
            (is (= denied (controlled/authorize-gmail! host owner (assoc data :ids ["b"]))))
            (is (= denied (controlled/authorize-gmail! host owner (assoc data :head "old"))))
            (doseq [invalid [nil (assoc grant :google-account (str (random-uuid)))
                             (assoc grant :permissions #{:gmail-read}) (update grant :permissions conj :send)
                             (dissoc grant :revision) (assoc grant :expires-at 100000)
                             (assoc grant :purge-by 200000) (assoc grant :max-age-ms 0)]]
              (reset! current invalid)
              (is (= denied (authorize))))
            (is (empty? @asked))
            (reset! current grant)
            (is (= {:error :unavailable} (authorize)))
            (reset! answer (constantly ""))
            (is (= {:error :declined} (authorize)))
            (let [display (first @asked)]
              (is (= "gmail-verify-v1" (:action display)))
              (is (= [:account-identity :selected-raw-messages :mailbox-wide-change-metadata] (:reads display)))
              (is (false? (:shares display)))
              (is (= ["Private agenda"] (mapv :text (:messages display))))
              (is (not (str/includes? (pr-str display) google-account)))
              (is (= (select-keys grant [:max-age-ms :expires-at :purge-by]) (:limits display))))
            (reset! answer (fn [p] (swap! current assoc :revision (random-uuid)) (:id p)))
            (is (= {:error :changed} (authorize)))
            (reset! current grant)
            (reset! answer :id)
            (let [source (authorize)
                  other (random-uuid)]
              (is (empty? @calls))
              (is (= denied (confirm source room)))
              (is ((:refresh! source)))
              (is (= [[(:revision grant) ["a"] nil]] @calls))
              (is (empty? @(:approvals source)))
              (organization/change! organization owner {:op :create-room :command (random-uuid) :title "Other"
                                                        :id other :memory (random-uuid)})
              (is (= denied (confirm source other)))
              (is (= denied (controlled/confirm! (assoc host :controlled-mail source)
                                                owner folder room "pair" {:whole-thread? true})))
              (is (string? (:memory (confirm source room))))
              (is (= "mail-share" (:action (last @asked))))
              (reset! probe (fn [allowed?]
                              (reset! current nil)
                              (is (not (allowed?)))))
              (is (false? ((:refresh! source))))
              (is (empty? @(:approvals source)))
              (reset! current grant)
              (is (nil? ((:current source) owner folder)))
              (is (not ((:refresh! source)))))
            (reset! probe nil)
            (reset! verified (assoc row :text "Replaced before first read"))
            (is (false? ((:refresh! (authorize)))))
            (reset! verified row)
            (let [source (authorize)]
              (is ((:refresh! source)))
              (swap! current update :expires-at dec)
              (is (nil? ((:current source) owner folder)))
              (is (not ((:refresh! source)))))
            (let [source (authorize)
                  person (random-uuid)
                  request (fn [op fields]
                            (organization/change! organization owner
                              (assoc fields :op op :command (random-uuid))))]
              (is ((:refresh! source)))
              (is (:memory (confirm source room)))
              (request :add-person {:id person :name "Kim" :role :user :email "kim@example.invalid"
                                    :home (random-uuid) :memory (random-uuid) :password-hash "set"})
              (request :add-member {:room room :person person})
              (request :remove-member {:room room :person person})
              (is (not ((:refresh! source))))
              (is (empty? @(:approvals source)))))))
      (finally (d/delete-database config)))))

(deftest controlled-mail-stops-with-the-mailbox
  (let [owner (random-uuid)
        room (random-uuid)
        root (.toFile (Files/createTempDirectory "mail-restart" (make-array FileAttribute 0)))
        config {:store {:backend :file :path (str (io/file root "organization")) :id (random-uuid)}
                :schema-flexibility :write}
        verify (atom (constantly {:messages [(second (:messages sample-mail))] :cursor "123"}))
        connector {:now (constantly 100000) :current (constantly (mail-grant))
                   :verify! (fn [& args] (apply @verify args))}
        open (fn [host folder]
               (controlled/authorize-gmail! (assoc host :gmail-connector connector)
                                            owner (verification-request host owner folder room)))
        read! (fn [host path head]
                (get (controlled/observations host (str owner) {:browsers {"tab" path} :heads {"tab" head}}) "tab"))
        approve #(controlled/confirm! %1 owner %2 room "pair" {:message "a"})
        run (partial with-mail-organization config owner room)]
    (try
      (let [[path head]
            (run (fn [{:keys [mail] :as host} folder]
                   (let [source (open host folder)
                         host (assoc host :controlled-mail source)
                         _ (is ((:refresh! source)))
                         path (approve host folder)
                         result (read! host path nil)
                         entered (promise)
                         resume (promise)
                         original @verify
                         _ (reset! verify (fn [& args] (deliver entered true) @resume (apply original args)))
                         pending (future ((:refresh! source)))]
                     (try
                       (is (= ["Private agenda"] (mapv :text (:messages result))))
                       (is (= true (deref entered 5000 false)))
                       (is (not (contains? ((:current source) owner folder) :task)))
                       (.close ^java.io.Closeable mail)
                       (is (false? (deref pending 5000 :timeout)))
                       (is (empty? @(:approvals source)))
                       (is (empty? @(:withdrawals mail)))
                       (is (nil? ((:current source) owner folder)))
                       (is (= {:error :denied} (read! host path (:head result))))
                       (is (= {:error :denied} (open host folder)))
                       (finally (reset! verify original) (deliver resume true)))
                     (is (not ((:refresh! source))))
                     [path (:head result)])))]
        (run (fn [{:keys [organization fence] :as host} folder]
               (let [source (open host folder)
                     host (assoc host :controlled-mail source)]
                 (is (d/entity @organization [:simmis.audit/id (parse-uuid (:memory path))]))
                 (is ((:refresh! source)))
                 (is (= {:error :denied} (read! host path head)))
                 (let [fresh (approve host folder)
                       second-source (open host folder)]
                   (is (not= path fresh))
                   (is (:messages (read! host fresh nil)))
                   (is (= {:error :denied} (read! host path nil)))
                   (let [entered (promise)
                         stopped (promise)
                         _ (reset! verify (fn [& _]
                                            (deliver entered true)
                                            (try (deref (promise) 10000 nil)
                                                 (finally (deliver stopped true)))))
                         pending (future ((:refresh! second-source)))]
                     (is (true? (deref entered 5000 false)))
                     (locking fence
                       (is (:changed (mail/change! host (str owner)
                                       (assoc (first (mail/settings host (str owner))) :connect false)))))
                     (is (false? (deref pending 5000 :timeout)))
                     (is (true? (deref stopped 5000 false))))
                   (is (empty? @(:approvals source)))
                   (is (empty? @(:withdrawals (:mail host))))
                   (is (= {:error :denied} (read! host fresh nil))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest controlled-mail-through-one-room
  (let [running (atom nil)
        time (atom 100000)
        copy (atom nil)
        approvals (atom {})
        folder (random-uuid)]
    (with-server
      (fn [post port]
        (let [{:keys [organization] :as host} @running
              owner (:id (organization/account @organization "ada@example.invalid"))
              ada (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              command #(post "/command" ada (assoc % :command (str (random-uuid))))
              admin-invite (command {:op :add-person :role "admin" :name "Eve" :email "other@example.invalid"})
              admin (:token (post "/join" nil {:invitation (:invitation admin-invite) :password "second admin"}))
              invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
              kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
              room (get-in (command {:op :create-room :title "Sales"}) [:receipt :id])
              other (get-in (command {:op :create-room :title "Other"}) [:receipt :id])
              member #(command {:op %1 :room %2 :person (get-in invite [:receipt :id])})
              connect! #(organization/change! organization owner
                          {:op :select-mail :command (random-uuid) :source folder :connect %1 :revision %2})
              connection (connect! true nil)
              initial {:generation 1 :connection connection :subject (random-uuid) :authorization (random-uuid)
                       :scope :folder :verified-at @time :max-age-ms 30000 :expires-at 300000 :purge-by 310000
                       :messages (:messages sample-mail)}
              answer (atom (constantly ""))
              writer (assoc host :reviewing (atom #{}) :reviewers {(str owner) #(@answer %)})
              approve #(controlled/confirm! writer owner folder (parse-uuid room) "pair" {:message "a"})
              observe #(post "/observe" %1 {:browsers {"tab" %2} :heads {"tab" %3}})
              data #(get-in % [:browsers "tab" :data])
              window (fn [token request] (post "/observe" token {:windows {"tab" request}}))
              latest {:room room :conversations true}
              open-mail #(assoc latest :selection (select-keys % [:memory :generation]))
              shared #(get-in % [:room-mail :panes "tab"])
              discuss #(assoc (dissoc % :conversations?) :op :discuss-conversation :command (str (random-uuid)))
              read! #(data (observe kim % nil))
              denied {:error :denied}]
          (is (string? admin))
          (is (:receipt (member :add-member room)))
          (is (:receipt (member :add-member other)))
          (reset! copy initial)
          (is (= {:error :declined} (approve)))
          (let [seen (atom nil)]
            (reset! answer (fn [{:keys [id review]}]
                             (reset! seen review)
                             (swap! copy assoc-in [:messages 1 :text] "Edited")
                             id))
            (is (= {:error :changed} (approve)))
            (is (= "mail-share" (:action @seen)))
            (is (= ["Ada" "Kim"] (mapv :name (:readers @seen))))
            (is (= ["Private agenda"] (mapv :text (:messages @seen))))
            (is (empty? @approvals)))
          (reset! answer :id)
          (testing "the deadline clears even an idle selection without a further request"
            (let [purged (promise)]
              (add-watch approvals :expiry
                         (fn [_ _ old new] (when (and (seq old) (empty? new)) (deliver purged true))))
              (reset! copy (assoc initial :expires-at (inc @time)))
              (let [expired (approve)]
                (is (string? (:memory expired)))
                (is (true? (deref purged 5000 false)))
                (is (= denied (read! expired))))
              (remove-watch approvals :expiry)))
          (reset! copy initial)
          (let [path (approve)
                id (:memory path)
                result (read! path)
                head (:head result)
                cached #(data (observe kim path head))
                link {:op :link-memory :destination room :memory id}
                file-path (dissoc path :conversations?)
                snapshot (post "/observe" kim {})]
            (is (= ["Private agenda"] (mapv :text (:messages result))))
            (is (= #{:text :subject :from :to :date :partial?} (set (keys (first (:messages result))))))
            (is (string? head))
            (is (= {:unchanged? true} (cached)))
            (is (not (str/includes? (pr-str snapshot) id)))
            (is (not (str/includes? (pr-str snapshot) "Private agenda")))
            (testing "only Conversations can discover current approved text, separately from native posts"
              (let [listing (window kim latest)
                    detail (window kim (open-mail path))
                    row (first (:rows (shared listing)))]
                (is (= {:selection (select-keys path [:memory :generation])
                        :from "Bob" :subject "Review" :date 1000 :count 1} row))
                (is (= 30000 (get-in listing [:room-mail :remaining-ms])))
                (is (not (str/includes? (pr-str listing) "Private agenda")))
                (is (not (str/includes? (pr-str (:pages detail)) "Private agenda")))
                (is (= (:messages result) (:messages (shared detail))))
                (is (false? (:owner? (shared detail))))
                (is (true? (:owner? (shared (window ada (open-mail path))))))
                (is (not (str/includes? (pr-str detail) "SGk=")))
                (is (not (str/includes? (pr-str detail) "Unrelated")))
                (is (nil? (shared (window admin latest))))
                (doseq [request [{:room room} (assoc latest :room other) (assoc latest :before id)
                                 (assoc (open-mail path) :room other)
                                 (update-in (open-mail path) [:selection :generation] inc)
                                 (assoc-in (open-mail path) [:selection :thread] "pair")]]
                  (is (nil? (shared (window kim request)))))))
            (is (not (str/includes? (pr-str @approvals) "Private agenda")))
            (is (= #{:room :command :op}
                   (set (keys (edn/read-string (:simmis.audit/request
                                                (d/entity @organization [:simmis.audit/id (parse-uuid id)])))))))
            (is (= denied (data (observe admin path head))))
            (is (= denied (get-in (post "/observe" kim {:rail {"tab" (assoc path :folder "/")}})
                                  [:browsers "tab" :data])))
            (is (:error (command {:op :attach-conversation :room room})))
            (doseq [bad [(assoc path :room other) (assoc path :memory (str folder)) (update path :generation inc)
                         (assoc path :thread "pair") (assoc path :query "Private") (assoc path :preview {})]]
              (is (= denied (read! bad))))
            (is (:error (post "/command" kim (assoc file-path :op :files :folder "/"))))
            (is (= :denied (:error (post "/mcp-client" kim (assoc file-path :action "grant" :label "Agent" :minutes 1)))))
            (is (:error (command (assoc link :mode "default"))))
            (is (:error (command (assoc link :mode "attach" :permission "write"))))
            (testing "unreviewed mail cannot affect the visible projection or head"
              (swap! copy assoc-in [:messages 0 :text] "Hidden change")
              (is (= result (read! path)))
              (is (= {:unchanged? true} (cached))))
            (testing "the source must vouch for identity, freshness, policy and the exact reviewed message"
              (doseq [bad [nil (dissoc initial :purge-by) (dissoc initial :subject)
                           (assoc initial :verified-at 70000) (assoc initial :verified-at 100001)
                           (assoc initial :authorization (random-uuid)) (assoc initial :subject (random-uuid))
                           (assoc initial :connection (random-uuid)) (assoc initial :scope :account)
                           (assoc-in initial [:messages 1 :text] "Edited") (assoc-in initial [:messages 1 :thread] "Moved")
                           (update initial :messages subvec 2)]]
                (reset! copy bad)
                (is (= denied (cached)))))
            (reset! copy initial)
            (testing "expiry while encoding a room list or open selection discards the entire reply"
              (let [encode @#'server/encode]
                (doseq [request [latest (open-mail path)]]
                  (reset! time 100000)
                  (let [reply (with-redefs [server/encode
                                            (fn [exchange value]
                                              (let [out (encode exchange value)]
                                                (when (shared value) (reset! time 130000))
                                                out))]
                                (window kim request))]
                    (is (= :changed (:error reply)))
                    (is (nil? (:room-mail reply)))))))
            (reset! time 100000)
            (testing "expiry during encoding discards the response, including a cache hit"
              (let [encode @#'server/encode
                    expire (fn [exchange value]
                             (let [out (encode exchange value)]
                               (when (data value) (reset! time 300000))
                               out))]
                (doseq [prior [nil head]]
                  (reset! time 100000)
                  (let [reply (with-redefs [server/encode expire] (observe kim path prior))]
                    (is (= :changed (:error reply)))
                    (is (not (:browsers reply)))))))
            (reset! time 100000)
            (is (:receipt (command (assoc link :mode "detach"))))
            (is (nil? (shared (window kim latest))))
            (is (nil? (shared (window kim (open-mail path)))))
            (is (= :denied (:error (post "/command" kim (discuss path)))))
            (is (= denied (cached)))
            (let [new-path (approve)]
              (is (not= path new-path))
              (is (= denied (read! path)))
              (is (:messages (read! new-path)))
              (let [encode @#'server/encode
                    reply (with-redefs [server/encode
                                        (fn [exchange value]
                                          (let [out (encode exchange value)]
                                            (when (:messages (data value))
                                              (member :remove-member room)
                                              (member :add-member room))
                                            out))]
                            (observe kim new-path nil))]
                (is (= :changed (:error reply)))
                (is (not (:browsers reply))))
              (is (= denied (read! new-path)))
              (is (nil? (shared (window kim latest)))))
            (when (Boolean/getBoolean "simmis.test.room-mail")
              (let [shown (approve)
                    {:keys [exit err]} (shell/sh "node" "test/room-mail.cjs" (str port))]
                (is (zero? exit) err)
                (is (= denied (read! shown)))))
            (let [renewed (approve)
                  cmd (discuss renewed)
                  start! #(post "/command" %1 %2)]
              (is (:messages (read! renewed)))
              (is (= :denied (:error (start! admin cmd))))
              (is (= :denied (:error (start! kim (assoc cmd :room other)))))
              (is (= :denied (:error (start! kim (update cmd :generation inc)))))
              (is (= :invalid (:error (start! kim (assoc cmd :text "@guide read this")))))
              (let [binding (conversation/discussion-key room (:memory renewed) (:generation renewed))]
                (is (nil? (shared (window kim {:room room :thread (str (conversation/discussion-root binding))})))))
              (let [result (start! kim cmd)
                    root (get-in result [:receipt :thread])
                    thread {:room room :thread root}
                    local #(get-in (window kim thread) [:pages "tab" :data])]
                (is (string? root))
                (is (= result (start! kim cmd)))
                (is (= root (get-in (start! ada (discuss renewed)) [:receipt :thread])))
                (is (= (select-keys renewed [:memory :generation]) (:selection (shared (window kim thread)))))
                (is (= "Discussion of shared mail" (get-in (local) [:root :text])))
                (is (not (str/includes? (pr-str (local)) "Private agenda")))
                (is (:receipt (start! kim {:op :post :room room :command (str (random-uuid))
                                           :reply root :text "Check first"})))
                (connect! true (connect! false connection))
                (is (= denied (read! renewed)))
                (is (= :denied (:error (start! kim cmd))))
                (is (nil? (shared (window kim thread))))
                (is (= ["Check first"] (mapv :text (:chat (local))))))))))
      {:test-host running
       :controlled-mail {:now #(deref time) :approvals approvals
                         :current (fn [_ id] (when (= folder id) @copy))}})))

(deftest refresh-discards-an-invalid-or-idle-copy
  (let [file (java.io.File/createTempFile "mail-refresh" ".json")
        actor (str (random-uuid))
        config {actor [(assoc (select-keys sample-mail [:address :provider :folder :google-account]) :file (str file))]}
        host {:fence (Object.) :organization (atom nil)}
        revision (random-uuid)
        wakes (atom [])]
    (try
      (spit file (json/write-value-as-string sample-mail))
      (testing "an ambiguous offer cannot be configured twice"
        (is (thrown? Exception (mail/service host (update config actor into (config actor)) identity))))
      (testing "a writable copy belongs to exactly one offer"
        (is (thrown? Exception (mail/service host (assoc config (str (random-uuid))
                                                         [(assoc (first (config actor)) :refresh true)]) identity))))
      (with-open [service (mail/service host config #(swap! wakes conj %))]
        (let [host (assoc host :mail service)
              source (str (get-in service [:sources actor 0 :id]))
              k [actor source]
              request {:memory source :generation 1 :conversations? true}
              refresh #(#'mail/refresh! host k)
              read-copy #(mail/observe host actor request nil)]
          (with-redefs [organization/mail-connection (fn [_ _ _] {:connected? true :revision revision :generation 1})]
            (swap! (:cache service) assoc k {:connection (str revision) :last-read (System/currentTimeMillis)})
            (refresh)
            (is (= 2 (count (:rows (read-copy)))))
            (refresh)
            (is (= [actor] @wakes))
            (let [{:keys [head revision]} (read-copy)
                  detail (assoc request :thread "pair" :revision revision)]
              (spit file (json/write-value-as-string (assoc sample-mail :observed 2000)))
              (refresh)
              (let [fresh (mail/observe host actor detail head)]
                (is (= 2000 (:observed fresh)))
                (is (= revision (:revision fresh)))
                (is (not= head (:head fresh)))
                (is (= 2 (count (:messages fresh)))))
              (spit file (json/write-value-as-string (update sample-mail :messages pop)))
              (refresh)
              (is (= {:error :changed} (mail/observe host actor detail head))))
            (spit file (json/write-value-as-string (assoc sample-mail :google-account (str (random-uuid)))))
            (refresh)
            (is (= {:error :unavailable} (read-copy)))
            (spit file "{}")
            (refresh)
            (is (= {:error :unavailable} (read-copy)))
            (is (= (repeat 4 actor) @wakes))
            (testing "a disk read racing a newer publication cannot restore the old copy"
              (spit file (json/write-value-as-string sample-mail))
              (let [latest (mail/load-folder (first (config actor)))]
                (with-redefs [mail/load-folder (fn [_] (mail/published! service k latest) nil)]
                  (refresh))
                (is (= 1000 (:observed (read-copy))))))
            (swap! (:cache service) assoc-in [k :last-read] 0)
            (refresh)
            (is (empty? @(:cache service))))))
      (finally (io/delete-file file)))))

(deftest a-mail-account-copy-is-a-distinct-source
  (let [actor (str (random-uuid))
        account (-> sample-mail (dissoc :folder) (assoc :account true :partial true))
        file (java.io.File/createTempFile "mail-account" ".json")
        offer #(assoc (select-keys % [:address :provider :account :folder :google-account]) :file (str file))
        host {:fence (Object.) :organization (atom nil)}
        revision (random-uuid)]
    (try
      (spit file (json/write-value-as-string account))
      (is (thrown? Exception (mail/load-folder (offer sample-mail))))
      (with-open [service (mail/service host {actor [(offer sample-mail) (offer account)]} identity)]
        (with-redefs [organization/mail-connection (fn [_ _ _] {:connected? true :revision revision :generation 1})]
          (let [host (assoc host :mail service)
                [folder copy] (mail/memories (mail/settings host actor))
                k [actor (:id copy)]
                read! #(mail/observe host actor (merge {:memory (:id copy) :generation 1 :conversations? true} %) nil)]
            (is (not= (:id folder) (:id copy)))
            (is (not (str/includes? (pr-str (mail/settings host actor)) google-account)))
            (with-open [other (mail/service host {actor [(assoc (offer account) :google-account (str (random-uuid)))]} identity)]
              (is (not= (:id copy) (str (get-in other [:sources actor 0 :id])))))
            (is (:account? copy))
            (swap! (:cache service) assoc k {:connection (str revision) :last-read (System/currentTimeMillis)})
            (#'mail/refresh! host k)
            (let [scope {:revision (:revision (read! {})) :preview {:scope :account}}
                  preview (read! scope)]
              (is (= 3 (count (:messages preview))))
              (is (:partial? preview))
              (is (= :denied (:error (read! (assoc scope :preview {:scope :folder})))))))))
      (finally (io/delete-file file)))))

(defn- check-private-preview [post owner other member-id detail answer]
  (testing "private review names the current audience without giving it access"
    (let [response [:browsers "tab" :data]
          observe #(post "/observe" %1 {:browsers {"tab" %2}})
          read-mail #(get-in (observe owner %) response)
          room (str (random-uuid))
          create {:op :create-room :title "Sales" :command room}
          member {:room room :person member-id}
          change! #(post "/command" owner (assoc member :op % :command (str (random-uuid))))
          single (assoc detail :preview {:message "a"})
          for-room (assoc-in single [:preview :room] room)
          whole (assoc detail :preview {:whole-thread? true :room room})
          with-head #(get-in (post "/observe" owner {:browsers {"tab" for-room}
                                                    :heads {"tab" %}}) response)
          visible (select-keys (first (:messages (read-mail detail)))
                               [:subject :from :to :date :text :partial?])]
      (is (= [visible] (:messages (read-mail single))))
      (is (nil? (:readers (read-mail single))))
      (is (= :denied (:error (read-mail for-room))))
      (is (= room (get-in (post "/command" owner create) [:receipt :id])))
      (let [alone (read-mail for-room)]
        (is (= ["Ada"] (mapv :name (:readers alone))))
        (is (= {:unchanged? true} (with-head (:head alone))))
        (is (:receipt (change! :add-member)))
        (let [together (with-head (:head alone))]
          (is (= ["Ada" "Kim"] (mapv :name (:readers together))))
          (is (every? #(= #{:name :handle :owner?} (set (keys %))) (:readers together)))
          (is (= [visible] (:messages together)))
          (is (= :fixed (:audience together)))
          (let [folder (-> detail (dissoc :thread) (assoc :preview {:scope :folder :room room}))
                fixed (read-mail folder)
                members (assoc-in folder [:preview :audience] :members)
                standing (get-in (post "/observe" owner {:browsers {"tab" members}
                                                         :heads {"tab" (:head fixed)}}) response)]
            (is (= :members (:audience standing)))
            (is (not= (:head fixed) (:head standing)))
            (is (= (:messages fixed) (:messages standing)))
            (is (= ["Private agenda" "Later" "Unrelated"] (mapv :text (:messages standing))))
            (is (not-any? #(some % [:id :thread :attachments]) (:messages standing)))
            (is (= :denied (get-in (observe other members) (conj response :error))))
            (testing "the terminal receives the host projection and cannot publish it"
              (let [review {:request members :head (:head standing)}
                    submit #(post "/mail-review" owner %)
                    prompt (atom nil)]
                (is (true? (:can-review? standing)))
                (reset! answer (fn [p] (reset! prompt p) (:id p)))
                (is (= :denied (:error (submit (assoc review :approved true)))))
                (is (= :denied (:error (submit (assoc review :request folder)))))
                (is (= :denied (:error (post "/mail-review" other review))))
                (is (nil? @prompt))
                (is (= {:status 200 :reviewed true} (submit review)))
                (is (= (select-keys standing [:audience :readers :messages])
                       (select-keys (:review @prompt) [:audience :readers :messages])))
                (is (= "mail-rehearsal" (get-in @prompt [:review :action])))
                (is (= :folder (get-in @prompt [:review :scope])))
                (is (not (re-find #"notes.txt|SGk=|unprojected" (pr-str @prompt))))
                (is (= :denied (get-in (observe other members) (conj response :error))))
                (reset! answer (fn [p] (change! :remove-member) (change! :add-member) (:id p)))
                (is (= :changed (:error (submit review))))
                (is (= (:head standing) (:head (read-mail members))))))
            (doseq [bad [(assoc folder :query "agenda") (assoc folder :thread "pair")
                         (assoc-in folder [:preview :scope] :account)
                         (assoc-in folder [:preview :audience] :all)
                         (assoc-in folder [:preview :future?] true)
                         (assoc whole :thread false)]]
              (is (= :denied (:error (read-mail bad)))))
            (is (= :changed (:error (read-mail (assoc folder :revision "old"))))))
          (is (= ["Private agenda" "Later"] (mapv :text (:messages (read-mail whole)))))
          (is (= :denied (get-in (observe other whole) (conj response :error))))
          (is (not (str/includes? (pr-str (post "/observe" other {})) "Private agenda")))
          (is (= :changed (:error (read-mail (assoc whole :revision "old")))))
          (doseq [bad [nil {} {:message "c"} {:message "a" :whole-thread? true}
                       {:whole-thread? false} {:message "a" :room 42}
                       {:message "a" :readers []} {:message "a" :publish true}]]
            (is (= :denied (:error (read-mail (assoc detail :preview bad))))))
          (is (= :denied (:error (read-mail (dissoc whole :thread)))))
          (testing "an audience change during encoding discards even a cached preview"
            (let [encode @#'server/encode
                  reply (with-redefs [server/encode
                                      (fn [exchange value]
                                        (let [out (encode exchange value)]
                                          (when (get-in value (conj response :unchanged?))
                                            (change! :remove-member))
                                          out))]
                          (post "/observe" owner {:browsers {"tab" for-room}
                                                  :heads {"tab" (:head together)}}))]
              (is (= :changed (:error reply)))
              (is (nil? (:browsers reply)))
              (is (= ["Ada"] (mapv :name (:readers (with-head (:head together)))))))))))))

(defn- founders [run!]
  (let [running (atom nil)
        clock (atom (System/currentTimeMillis))
        answer (atom :id)
        group {:bot 3377 :chat -991133 :admin 8899 :title "Founders group" :handle "@FoundersBot"
               :now #(max @clock (System/currentTimeMillis)) :expires (+ @clock 1800000)}
        room (str (random-uuid))
        external (assoc (telegram/rehearsal group) :room (parse-uuid room))]
    (with-server
      (fn [post port]
        (let [host (assoc @running :external external :reviewing (atom #{}))
              actor (str (:id (organization/account @(:organization host) "ada@example.invalid")))
              ada (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              command #(post "/command" ada (assoc % :command (str (random-uuid))))
              invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
              kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
              _ (is (= room (get-in (post "/command" ada {:op :create-room :command room :title "Founders"}) [:receipt :id])))
              member #(command {:op % :room room :person (get-in invite [:receipt :id])})
              _ (member :add-member)
              challenge (telegram/begin! host (parse-uuid actor) (parse-uuid room))
              sam {:id 8899 :is_bot false :first_name "Sam"}
              chat {:id -991133 :type "supergroup"}
              proof {:update_id 10 :message {:chat chat :from sam :text (str "/pair " challenge)}}
              match! #(telegram/confirm-group! host 3377 %)
              attach! (fn [ask]
                        (reset! answer ask)
                        (let [offer (get-in (post "/observe" ada {:rooms [room]}) [:external :rooms room])]
                          (dissoc (post "/conversation-source" ada
                                        {:action :attach :mode :mirror :path (select-keys offer [:room :version])})
                                  :status)))
              event {:update_id 11 :message {:chat chat :from sam :text "Meet on Tuesday?"
                                             :message_id 961 :message_thread_id 55 :date (quot @clock 1000)}}]
          (run! {:post post :port port :host host :ada ada :kim kim :room room :member member :clock clock
                 :event event :match! match! :proof proof :attach! attach! :command command})))
      {:test-host running :external external :review-setup (paired answer)})))

(deftest one-telegram-group-three-displays
  (founders
   (fn [{:keys [post port host ada kim room member event match! proof attach! command]}]
     (let [receive! #(telegram/receive! host 3377 %)
           page #(post "/observe" % {:rooms [room]})
           view #(get-in (page ada) [:external :rooms room])
           apply! #(post "/conversation-source" %1 %2)
           path #(select-keys (view) [:room :memory :generation :version])
           display #(assoc {:path (path) :action :display} :mode %)
           submit #(hash-map :path (path) :action :simulate :command (str (random-uuid)) :text "Works for me" :reply %)
           messages #(:messages (view))
           seen (atom nil)]
       (is (nil? (view)))
       (is (nil? (receive! event)))
       (is (= :denied (:error (attach! :id))))
       (is (nil? (match! (assoc-in proof [:message :chat :id] -77))))
       (is (nil? (match! (assoc-in proof [:message :from :id] 123))))
       (is (nil? (match! (assoc-in proof [:message :text] "/pair guessed"))))
       (is (match! proof))
       (is (nil? (match! proof)))
       (is (= :declined (:error (attach! (constantly "")))))
       (is (:offer? (view)))
       (is (nil? (:messages (view))))
       (is (nil? (get-in (page kim) [:external :rooms room])))
       (let [attachment (attach! (fn [{:keys [id review]}] (reset! seen review) id))]
         (is (string? (:memory attachment)))
         (is (= :mirror (:mode @seen)))
         (is (= #{"Ada" "Kim"} (set (map :name (:readers @seen)))))
         (is (= :denied (:error (attach! :id))))
         (is (= :mirror (:mode (view))))
         (is (nil? (:external (post "/observe" ada {}))))
         (is (not (:owner? (get-in (page kim) [:external :rooms room]))))
         (is (= :denied (:error (apply! kim (display :separate)))))
         (is (nil? (telegram/receive! host 44 event)))
         (doseq [other [(assoc event :update_id 10)
                        (assoc-in event [:message :chat :id] -22)
                        (assoc-in event [:message :from :is_bot] true)
                        (assoc-in event [:message :business_connection_id] "other")]]
           (is (nil? (receive! other))))
         (is (receive! event))
         (is (nil? (receive! event)))
         (let [first-id (:id (first (messages)))
               edit (fn [id text] {:update_id id :edited_message (assoc (:message event) :text text)})]
           (is (nil? (receive! (assoc-in (edit 12 "Unknown") [:edited_message :message_id] 963))))
           (is (nil? (receive! (assoc-in (edit 12 "Changed sender") [:edited_message :from :id] 123))))
           (is (receive! (edit 13 "Meet on Wednesday?")))
           (is (nil? (receive! (edit 12 "Older edit"))))
           (is (= [first-id] (mapv :id (messages))))
           (is (receive! {:update_id 14 :message (assoc (:message event) :reply_to_message (:message event)
                                                        :message_id 962 :text "@guide [Open](https://example.invalid)")}))
           (let [[a b] (messages)]
             (is (:edited? a))
             (is (= first-id (:reply b)))
             (is (and (:topic a) (= (:topic a) (:topic b))))
             (is (not (str/includes? (pr-str (view)) "-991133"))))
           (is (empty? (get-in (page ada) [:loaded room :chat])))
           (is (not (str/includes? (pr-str (dissoc (page ada) :external)) "Wednesday")))
           (let [send (submit first-id)
                 first-result (apply! kim send)]
             (is (:simulated first-result))
             (is (= first-result (apply! kim send)))
             (is (= :conflict (:error (apply! kim (assoc send :text "Changed")))))
             (is (= :conflict (:error (apply! ada send))))
             (is (= :invalid (:error (apply! ada (assoc (submit nil) :chat -2)))))
             (is (= :invalid (:error (apply! ada (submit "another group")))))
             (is (= 3 (count (messages))))
             (is (= first-id (:reply (last (messages)))))
             (is (= (:topic (first (messages))) (:topic (last (messages)))))
             (doseq [mode [:separate :interleaved]]
               (is (:changed (apply! ada (display mode))))
               (is (= mode (:mode (get-in (page kim) [:external :rooms room]))))
               (is (= :denied (:error (apply! ada (submit nil))))))
             (is (:changed (apply! ada (display :mirror))))
             (is (= :denied (:error (apply! kim send))))
             (is (= attachment (dissoc (path) :version)))))
         (is (:receipt (command {:op :post :room room :text "Internal only"})))
         (is (not (str/includes? (pr-str (view)) "Internal only")))
         (when (Boolean/getBoolean "simmis.test.room-mail")
           (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port))]
             (is (zero? exit) err)))
         (let [send (submit nil)
               encode @#'server/encode
               result (with-redefs [server/encode
                                    (fn [exchange value]
                                      (let [out (encode exchange value)]
                                        (when (:external value)
                                          (member :remove-member)
                                          (member :add-member))
                                        out))]
                        (page ada))]
           (is (= :changed (:error result)))
           (is (nil? (:external result)))
           (is (nil? (view)))
           (is (= :denied (:error (apply! ada send))))
           (is (nil? (receive! (assoc event :update_id 15)))))
         (is (= "Internal only" (get-in (page ada) [:loaded room :chat 0 :text]))))))))

(defn- with-telegram-offer [run!]
  (founders
   (fn [{:keys [host match! proof event] :as scenario}]
     (let [state (get-in host [:external :state])]
       (match! proof)
       ;; Model Sam writing after approval, never as part of the room post.
       (add-watch state ::first-message
                  (fn [_ _ before after]
                    (when (and (= :matched (:phase before)) (= :bound (:phase after)))
                      (remove-watch state ::first-message)
                      (telegram/receive! host 3377 event))))
       (run! scenario)))))

(defn try-telegram!
  "Interactive loopback demo of the same synthetic group as the browser test."
  []
  (when (System/getenv "SIMMIS_LISTEN")
    (throw (ex-info "Unset SIMMIS_LISTEN to run this local demo" {})))
  (with-telegram-offer
    (fn [{:keys [host port event]}]
      (println (str "Open http://127.0.0.1:" port " and sign in as ada@example.invalid with correct horse."))
      (println "Attach the simulated Telegram group in Founders. Type as Sam here. A blank line stops the demo.")
      (flush)
      (loop [n 12]
        (let [line (read-line)]
          (when-not (str/blank? line)
            (when-not (telegram/receive! host 3377
                         {:update_id n :message (assoc (:message event) :message_id (+ 950 n)
                                                      :text line :date (quot (System/currentTimeMillis) 1000))})
              (println "This group cannot receive that message. Check the attachment and its limits."))
            (recur (inc n))))))))

(deftest telegram-attachment-ends-with-the-grant
  (with-telegram-offer
    (fn [{:keys [host port post ada kim room command attach! event]}]
      (let [view #(get-in (post "/observe" % {:rooms [room]}) [:external :rooms room])
            offer (view ada)
            request {:action :attach :mode :separate :path (select-keys offer [:room :version])}]
        (is (:offer? offer))
        (is (= :denied (:error (post "/conversation-source" kim request))))
        (is (= :denied (:error (post "/conversation-source" ada (assoc request :mode :unknown)))))
        (if (Boolean/getBoolean "simmis.test.room-mail")
          (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "attach")]
            (is (zero? exit) err))
          (let [{:keys [memory]} (attach! :id)]
            (is (= "Meet on Tuesday?" (get-in (view kim) [:messages 0 :text])))
            (is (:receipt (command {:op :link-memory :mode "detach" :destination room :memory memory})))))
        (is (nil? (view kim)))
        (is (nil? (view ada)))
        (is (nil? (telegram/receive! host 3377 (assoc event :update_id 20))))
        (is (= :denied (:error (post "/conversation-source" ada request))))))))

(deftest telegram-stops-at-source-expiry
  (with-telegram-offer
    (fn [{:keys [host post ada room clock attach! event]}]
      (let [view #(get-in (post "/observe" ada {:rooms [room]}) [:external :rooms room])]
        (is (:memory (attach! :id)))
        (let [path (select-keys (view) [:room :memory :generation :version])]
          (is (= "Meet on Tuesday?" (get-in (view) [:messages 0 :text])))
          (reset! clock (get-in host [:external :expires]))
          (is (nil? (view)))
          (is (nil? (telegram/receive! host 3377 (-> event (assoc :update_id 12)
                                                      (assoc-in [:message :message_id] 962)))))
          (is (= :denied (:error (post "/conversation-source" ada
                                       {:path path :action :simulate :command (str (random-uuid))
                                        :text "Too late" :reply nil})))))))))

(defn- await-group [view pred & [tries]]
  (loop [left (or tries 80)]
    (let [v (view)]
      ;; A concurrent update can return :changed without a group projection.
      ;; Absence must never pass a withdrawal check or count as an empty group.
      (cond
        (and v (pred v)) v
        (zero? left) (throw (ex-info "Timed out waiting for group state" {}))
        :else (do (Thread/sleep 40) (recur (dec left)))))))

(deftest a-reviewed-slack-channel
  (let [file (java.io.File/createTempFile "slack" ".txt")
        room (str (random-uuid))
        config {:room room :channel "C123" :workspace "T123" :token-file (.getAbsolutePath file)}
        now (atom 1700000000000)
        block (atom nil)
        external (atom nil)
        team (atom "T123")
        channel (atom {:name "founders" :id "C123" :is_channel true :is_member true
                       :context_team_id "T123" :shared_team_ids ["T123"] :is_frozen false
                       :pending_shared [] :pending_connected_team_ids []
                       :is_private false :is_archived false :is_shared false})
        row {:type "message" :user "U123" :ts "1699999999.000123" :text "Ready on Friday"}
        history (atom [row (assoc row :thread_ts "1699999998.000015" :text "Thread only")
                       (assoc row :files [{:id "F123"}] :text "File")
                       (assoc row :subtype "thread_broadcast") (assoc row :bot_id "B123")
                       (assoc row :ts "1699800000.000000" :text "Old")])
        calls (atom []) review (atom nil) approve? (atom false)
        answer (atom (fn [prompt] (reset! review (:review prompt)) (if @approve? (:id prompt) "")))
        api (fn [token method]
              (when (= "xoxb-fixture-token-only" token)
                (swap! calls conj method)
                (cond
                  (= method "auth.test") {:ok true :team_id @team :bot_id "B123"}
                  (= method "conversations.info?channel=C123") {:ok true :channel @channel}
                  (str/starts-with? method "conversations.history?channel=C123&limit=15&oldest=")
                  (do (when-let [[started release] @block]
                        (deliver started true)
                        (deref release 10000 nil))
                      {:ok true :messages @history}))))
        reads #(count (filter (fn [method] (str/starts-with? method "conversations.history")) @calls))]
    (try
      (Files/setPosixFilePermissions (.toPath file) (PosixFilePermissions/fromString "rw-------"))
      (spit file "xoxb-fixture-token-only")
      (is (thrown? clojure.lang.ExceptionInfo (slack/configuration nil config)))
      (with-server
        (fn [post port]
          (let [ada (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                command #(post "/command" ada (assoc % :command (str (random-uuid))))
                invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
                other (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
                see #(post "/observe" % {:rooms [room]})
                view #(get-in (see ada) [:external :rooms room])
                call! #(post "/conversation-source" %1 %2)
                request #(assoc % :path (select-keys (view) [:room :version :memory :generation]))
                pair #(call! ada (request {:action :pair}))
                attach #(call! ada (request {:action :attach :mode :mirror}))]
            (is (= room (get-in (post "/command" ada {:op :create-room :command room :title "Founders"}) [:receipt :id])))
            (is (:receipt (command {:op :add-member :room room :person (get-in invite [:receipt :id])})))
            (is (= :ready (:phase (view))))
            (is (nil? (:external (see other))))
            (is (= :denied (:error (call! other (request {:action :pair})))))
            (is (empty? @calls))
            (reset! team "T999")
            (is (= :unavailable (:error (pair))))
            (reset! team "T123")
            (let [original @channel]
              (doseq [change [{:is_private true} {:is_shared true} {:is_archived true} {:is_ext_shared true}
                              {:context_team_id "T999"} {:shared_team_ids ["T123" "T999"]}
                              {:pending_connected_team_ids ["T999"]} {:is_frozen true}]]
                (reset! channel (merge original change))
                (is (= :unavailable (:error (pair)))))
              (reset! channel original))
            (is (:changed (pair)))
            (is (= :declined (:error (attach))))
            (is (= ["slack-read-v1" "T123" "C123" "B123"] ((juxt :action :workspace :channel :bot-id) @review)))
            (is (= 2 (count (:readers @review))))
            (is (zero? (reads)))
            (is (:changed (call! ada (request {:action :cancel}))))
            (reset! approve? true)
            (if (Boolean/getBoolean "simmis.test.room-mail")
              (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "slack")]
                (is (zero? exit) err))
              (do (is (:changed (pair))) (is (:memory (attach)))))
            (let [current (await-group view #(seq (:messages %)))
                  rows (:messages current)]
              (is (= :mirror (:mode current)))
              (is (= ["Ready on Friday"] (mapv :text rows)))
              (is (= rows (get-in (see other) [:external :rooms room :messages])))
              (is (nil? (:share-command current)))
              (is (not (str/includes? (pr-str current) "fixture-token")))
              (is (not (str/includes? (pr-str (dissoc (see other) :external)) "Ready on Friday")))
              (doseq [action [:simulate :send :suggest :review]]
                (is (:error (call! ada (request {:action action :text "No"})))))
              (is (:error (call! other (request {:action :display :mode :interleaved}))))
              (doseq [mode [:separate :interleaved :mirror]]
                (is (:changed (call! ada (request {:action :display :mode mode}))))
                (is (= mode (:mode (view)))))
              (is (= 1 (reads)))
              (reset! history [(assoc row :edited {:ts "1700000002.000111"} :text "Ready on Monday")])
              (swap! now + 66000)
              (let [edit (first (:messages (await-group view #(get-in % [:messages 0 :edited?]))))]
                (is (= "Ready on Monday" (:text edit)))
                (is (= (:id (first rows)) (:id edit))))
              (reset! history [])
              (swap! now + 66000)
              (is (:memory (await-group view #(empty? (:messages %)))))
              (swap! channel assoc :is_member false)
              (swap! now + 66000)
              (is (= :failed (:reason (await-group view #(= :ready (:phase %))))))
              (is (nil? (:external (see other))))
              (is (= 3 (reads)))
              (swap! channel assoc :is_member true)
              ;; Membership may change after preflight while history is in flight.
              (let [started (promise) release (promise)]
                (reset! history [row])
                (reset! block [started release])
                (is (:changed (pair)))
                (is (:memory (attach)))
                (is (true? (deref started 5000 false)))
                (swap! channel assoc :is_member false)
                (deliver release true)
                (is (= :failed (:reason (await-group view #(= :ready (:phase %))))))
                (is (nil? (:external (see other))))
                (swap! channel assoc :is_member true)
                (swap! now + 66000))
              ;; A stalled first history request cannot publish a stale window.
              (let [started (promise) release (promise)]
                (reset! block [started release])
                (is (:changed (pair)))
                (is (:memory (attach)))
                (try
                  (is (true? (deref started 5000 false)))
                  (swap! now + 91000)
                  (is (= :ended (:reason (await-group view #(= :ready (:phase %))))))
                  (finally (deliver release true))))
              ;; Revocation cannot wait for an in-flight provider call to finish.
              (let [started (promise) release (promise)]
                (reset! block [started release])
                (is (:changed (pair)))
                (is (:memory (attach)))
                (try
                  (is (true? (deref started 5000 false)))
                  (post "/logout" ada {})
                  (is (nil? (:external (see other))))
                  (is (= :ended (:reason (await-group #(deref (:state @external)) #(= :ready (:phase %))))))
                  (finally (deliver release true)))))))
        {:external-setup (fn [conn] (reset! external (assoc (slack/configuration ((paired answer) conn) config)
                                                            :request api :now #(deref now))))
         :review-setup (paired answer)})
      (finally (io/delete-file file true)))))

(deftest independent-telegram-pages
  (let [root (.toFile (Files/createTempDirectory "telegram-pages" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        org (random-uuid)
        open (:create (telegram-store/stores root key org))
        a (random-uuid) b (random-uuid)]
    (try
      (doseq [[room text] [[a "First"] [b "Second"]]]
        ((:write-page! (open room)) 1 [{:text text}]))
      (is (= [{:text "First"}] ((:read-page (open a)) 1)))
      (is (= [{:text "Second"}] ((:read-page (open b)) 1)))
      ((:write! (open a)) nil)
      (is (empty? ((:read-page (open a)) 1)))
      (is (= [{:text "Second"}] ((:read-page (open b)) 1)))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest independent-room-connections
  (let [root (.toFile (Files/createTempDirectory "connections" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        rooms (repeatedly 3 #(str (random-uuid)))
        [a b c] rooms
        damaged (str (random-uuid))
        bots {a 101 b 202}
        queues (zipmap (vals bots) (repeatedly #(java.util.concurrent.LinkedBlockingQueue.)))
        api (fn [token method _]
              (let [id (parse-long (first (str/split token #":")))]
                (case method
                  "getMe" {:id id :username (str "Team" id "Bot") :is_bot true :can_read_all_group_messages true}
                  "getWebhookInfo" {:url ""}
                  "getChatMember" {:status "member"}
                  "getChatAdministrators" [{:status "administrator" :user {:id 88}}]
                  "getUpdates" (or (.poll (queues id) 100 java.util.concurrent.TimeUnit/MILLISECONDS) []))))
        enqueue! (fn [id n text]
                   (.add (queues id) [{:update_id n :message {:message_id n :date (quot (System/currentTimeMillis) 1000)
                                                            :from {:id 88 :is_bot false :first_name "Sam"}
                                                            :chat {:id (- id) :title (str "Group " id) :type "supergroup"}
                                                            :text text}}]))
        login #(-> (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}) :token)
        seen (fn [post owner] (get-in (post "/observe" owner {:rooms (vec rooms)}) [:external :rooms]))
        path #(select-keys % [:room :version])
        texts #(mapv :text (:messages %))
        ready? #(and (= ["First"] (texts (get % a))) (= ["Second"] (texts (get % b)))
                     (= "Slack" (get-in % [c :provider])))]
    (try
      (spit (io/file root (str "telegram-" damaged ".sealed")) "unreadable")
      (with-redefs [bot/api-call api]
        (with-server
          (fn [post _]
            (let [owner (login post)
                  read! #(seen post owner)
                  call! #(post "/conversation-source" owner %)
                  connect! #(call! {:action :connect :room %1 :token (str %2 ":fixture_only_123456")
                                    :hours 24 :voice? false :assistant? false})]
              (doseq [room (conj (vec rooms) damaged)]
                (is (:receipt (post "/command" owner {:op :create-room :command room :title (str "Team " room)}))))
              (is (= :locked (get-in (post "/observe" owner {}) [:settings :connections damaged :phase])))
              (is (= :invalid (:error (connect! damaged 303))))
              (is (:changed (connect! a (bots a))))
              (is (= :changed (:error (connect! b (bots a)))))
              (is (:changed (connect! b (bots b))))
              (is (not (:changed (connect! c 303))))
              (doseq [[room id] bots]
                (let [waiting (await-group #(get (read!) room) :pair-command)]
                  (enqueue! id 1 (:pair-command waiting))
                  (let [matched (await-group #(get (read!) room) #(= :matched (:phase %)))]
                    (is (:memory (call! {:action :attach :mode :mirror :path (path matched)}))))
                  (enqueue! id 2 (str "/join@Team" id "Bot " (get-in (read!) [room :code])))
                  (enqueue! id 3 (if (= room a) "First" "Second"))))
              (let [all (await-group read! ready?)]
                (is (not= (get-in all [a :memory]) (get-in all [b :memory])))
                (is (= :denied (:error (call! {:action :disconnect :path (assoc (path (get all a)) :room b)}))))
                (is (= #{b} (set (keys (get-in (post "/observe" owner {:rooms [b]}) [:external :rooms]))))))))
          {:stores-setup #(telegram-store/stores root key (organization/id @%))
           :channels-setup #(vector (slack/configuration ((paired (atom :id)) %)
                                                         {:room c :workspace "T123" :channel "C123" :token-file "/unused"}))
           :again (fn [post _]
                    (let [owner (login post)
                          read! #(seen post owner)
                          all (await-group read! ready?)]
                      (is (:changed (post "/conversation-source" owner {:action :disconnect :path (path (get all a))})))
                      (is (nil? (get (read!) a)))
                      (is (= ["Second"] (texts (get (read!) b))))
                      (is (= :ready (get-in (read!) [c :phase])))
                      (is (not (.exists (io/file root (str "telegram-" a ".sealed")))))
                      (is (.exists (io/file root (str "telegram-" b ".sealed"))))))}))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest a-standing-telegram-mirror
  (let [root (.toFile (Files/createTempDirectory "group-test" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        room (str (random-uuid))
        token "3377:fixture_only_123456"
        queue (java.util.concurrent.LinkedBlockingQueue.)
        now (atom (System/currentTimeMillis))
        external (atom nil)
        calls (atom []) sent (atom []) suggested (atom [])
        connected (atom false) initialized (atom false) offline (atom false)
        state #(deref (:state @external))
        message (fn [id text] {:update_id id :message {:message_id id :date (quot @now 1000)
                                                        :from {:id 88 :is_bot false :first_name "Sam"}
                                                        :chat {:id -99 :title "Founders group" :type "supergroup"}
                                                        :text text}})
        api (fn [_ method params]
              (swap! calls conj method)
              (case method
                "getMe" {:id 3377 :username "FoundersBot" :is_bot true :can_read_all_group_messages true}
                "getWebhookInfo" {:url ""}
                "getChatMember" (if @offline (throw (ex-info "Offline" {})) {:status "member"})
                "getChatAdministrators" [{:status "administrator" :user {:id 88}}]
                "sendMessage" (do (swap! sent conj params)
                                  (when (= (:text params) "Uncertain") (throw (ex-info "Timeout" {})))
                                  {:message_id (+ 100 (count @sent)) :chat {:id -99}})
                "getUpdates"
                (let [{:keys [phase challenge share-code]} (state)]
                  (cond
                    (and (= :waiting phase) (compare-and-set! connected false true))
                    [(message 1 (str "/pair@FoundersBot " challenge))]
                    (and (= :bound phase) (compare-and-set! initialized false true))
                    [(message 2 "Before opting in")
                     (message 3 (str "/join@FoundersBot " share-code))
                     (assoc-in (message 4 "Bystander") [:message :from :id] 47)
                     (assoc-in (message 5 "Forwarded") [:message :forward_origin] {})
                     (message 6 "Coffee tomorrow?")]
                    :else (or (.poll queue 100 java.util.concurrent.TimeUnit/MILLISECONDS) [])))
                (throw (ex-info "Unexpected provider method" {}))))
        login #(-> (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}) :token)
        view (fn [post owner] (get-in (post "/observe" owner {:rooms [room]}) [:external :rooms room]))
        scope #(select-keys % [:room :version :memory :generation])
        again
        (fn [post _]
          (let [owner (login post)
                read! #(view post owner)
                status #(get-in (post "/observe" owner {}) [:settings :connections room])
                paused (await-group status #(= :paused (:phase %)))
                _ (is (= :paused (:phase paused)))
                _ (is (nil? (read!)))
                _ (reset! offline false)
                _ (is (:changed (post "/conversation-source" owner {:action :resume
                                                                    :path (select-keys paused [:room :version])})))
                seen (await-group read! :messages)
                call! #(post "/conversation-source" owner (assoc % :path (scope (read!))))
                rows #(mapv :text (:messages %))]
            (is (= :mirror (:mode seen)))
            (is (= 1 (:joined seen)))
            (is (= ["Coffee tomorrow?" "Sure"] (rows seen)))
            (is (= 1 (count @sent)))
            (is (= 6 (get-in (first @sent) [:reply_parameters :message_id])))
            (is (= -99 (:chat_id (first @sent))))
            (is (= :denied (:error (call! {:action :suggest :reply (get-in seen [:messages 0 :id])}))))
            (let [code (:code seen)
                  voice #(assoc-in (message % nil) [:message :voice] {:duration 2 :file_size 15 :file_id "sound"})]
              (.put queue [(message 6 "Redelivered") (voice 7) (message 8 (str "/voice@FoundersBot " code))
                           (voice 9) (message 10 (str "/draft@FoundersBot " code " Pick a time"))]))
            (let [v (await-group read! #(= 4 (count (:messages %))))
                  id (get-in v [:messages 3 :id])]
              (is (= ["Coffee tomorrow?" "Sure" "A voice note" "Pick a time"] (rows v)))
              (is (true? (:changed (call! {:action :suggest :reply id}))))
              (is (= ["Pick a time"] @suggested))
              (is (= "How about ten?" (get-in (read!) [:draft :text])))
              (let [draft (get-in (read!) [:draft :id])]
                (.put queue [{:update_id 11 :edited_message (:message (message 10 "Changed"))}])
                (is (nil? (get-in (await-group read! #(= "Changed" (last (rows %)))) [:draft :id])))
                (is (= :denied (:error (call! {:action :send :draft draft}))))))
            (testing "withdrawal during encoding discards the old view before it can reach the reader"
              (let [encode @#'server/encode
                    reply (with-redefs [server/encode
                                        (fn [exchange value]
                                          (let [out (encode exchange value)]
                                            (when (= 1 (get-in value [:external :rooms room :joined]))
                                              (.put queue [(message 12 "/forget@FoundersBot")
                                                           (message 13 "After withdrawal")])
                                              (await-group state #(= #{} (:members %))))
                                            out))]
                            (post "/observe" owner {:rooms [room]}))]
                (is (= :changed (:error reply)))
                (is (nil? (:external reply)))
                (is (= ["Sure"] (rows (await-group read! #(= 0 (:joined %))))))))
            (is (:changed (call! {:action :review :text "First"})))
            (let [draft (get-in (read!) [:draft :id])]
              (is (:changed (call! {:action :edit :draft draft})))
              (is (= :denied (:error (call! {:action :send :draft draft}))))
              (is (= :denied (:error (call! {:action :send :draft (get-in (read!) [:draft :id])}))))
              (is (:changed (call! {:action :review :draft (get-in (read!) [:draft :id]) :text "Uncertain"}))))
            (let [intent {:action :send :draft (get-in (read!) [:draft :id])}]
              (is (= :unknown (:error (call! intent))))
              (is (= :denied (:error (call! intent))))
              (is (= 2 (count @sent)))
              (is (= :unknown (:outcome (read!))))
              (is (= :denied (:error (call! {:action :resolve :attempt "stale"}))))
              (is (:changed (call! {:action :resolve :attempt (:attempt (read!))}))))
            (swap! now + 3600001)
            (is (empty? (:messages (read!))))
            (is (:changed (post "/conversation-source" owner {:action :disconnect
                                                              :path (select-keys (read!) [:room :version])})))
            (is (nil? (read!)))
            (is (not (.exists (io/file root (str "telegram-" room ".sealed")))))))]
    (try
      (with-redefs [bot/api-call api]
        (with-server
          (fn [post port]
            (let [owner (login post)
                  read! #(view post owner)
                  request {:action :connect :token token :room room :hours 1 :voice? true :assistant? true}
                  call! #(post "/conversation-source" owner %)]
              (is (= room (get-in (post "/command" owner {:op :create-room :command room :title "Founders"}) [:receipt :id])))
              (let [invite (post "/command" owner {:op :add-person :command (str (random-uuid))
                                                    :name "Kim" :email "kim@example.invalid"})
                    kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))]
                (is (string? kim))
                (is (:receipt (post "/command" owner {:op :add-member :command (str (random-uuid)) :room room
                                                      :person (get-in invite [:receipt :id])})))
                (is (= :invalid (:error (post "/conversation-source" kim request)))))
              (is (= :invalid (:error (call! (assoc request :room (str (random-uuid)))))))
              (is (empty? @calls))
              (is (= {:phase :empty :voice? true :assistant? true} (into {} (filter val) (get-in (post "/observe" owner {}) [:settings :connections room]))))
              (if (Boolean/getBoolean "simmis.test.room-mail")
                (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "mirror")]
                  (is (zero? exit) err))
                (do
                  (is (:changed (call! request)))
                  (let [matched (await-group read! #(= :matched (:phase %)))]
                    (is (:memory (call! {:action :attach :mode :mirror :path (scope matched)}))))
                  (let [s (await-group read! #(seq (:messages %)))]
                    (is (:changed (call! {:action :review :reply (get-in s [:messages 0 :id])
                                          :path (scope s) :text "Sure"})))
                    (is (:sent (call! {:action :send :path (scope s) :draft (get-in (read!) [:draft :id])}))))))
              (is (= ["Coffee tomorrow?" "Sure"] (mapv :text (:messages (read!)))))
              (let [kim (:token (post "/login" nil {:email "kim@example.invalid" :password "second member"}))
                    shared (view post kim)]
                (is (= ["Coffee tomorrow?" "Sure"] (mapv :text (:messages shared))))
                (is (not-any? #(contains? shared %) [:code :draft :token :admin]))
                (testing "the readers of the room see who connected it, and nothing to change it with"
                  (is (= {:phase :bound :by "Ada" :room room :handle "@FoundersBot"} (get-in (post "/observe" kim {}) [:settings :connections room]))))
                (testing "an admin outside the room sees no connection"
                  (let [eve (post "/command" owner {:op :add-person :command (str (random-uuid)) :name "Eve" :email "eve@example.invalid"})
                        eve-token (:token (post "/join" nil {:invitation (:invitation eve) :password "third member"}))
                        seen #(get-in (post "/observe" eve-token {}) [:settings :connections room])]
                    (is (nil? (seen)))
                    (is (:receipt (post "/command" owner {:op :set-role :command (str (random-uuid)) :person (get-in eve [:receipt :id]) :role "admin"})))
                    (is (nil? (seen)))))
                (is (= :denied (:error (post "/conversation-source" kim {:action :review :text "No" :path (scope shared)})))))
              (is (not (str/includes? (pr-str (post "/observe" owner {:rooms [room]})) token)))
              (let [saved (slurp (io/file root (str "telegram-" room ".sealed")))]
                (is (not (str/includes? saved token)))
                (is (not (str/includes? saved "Coffee tomorrow?"))))
              (post "/logout" owner {})
              (is (= :bound (:phase (state))))
              (reset! offline true)))
          {:again again
           :telegram-agent (fn [text] (swap! suggested conj text) "How about ten?")
           :telegram-audio (fn [_ _] (byte-array 15))
           :transcribe-file (fn [_] {:chunks [{:text "A voice note"}]})
           :stores-setup (fn [conn]
                           (let [capture #(reset! external (assoc % :now (fn [] @now)))]
                             (-> (telegram-store/stores root key (organization/id @conn))
                                 (update :create #(comp capture %))
                                 (update :saved #(mapv capture %)))))}))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest a-kept-telegram-history
  (let [root (.toFile (Files/createTempDirectory "history-test" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        room (str (random-uuid))
        token "3377:fixture_only_123456"
        queue (java.util.concurrent.LinkedBlockingQueue.)
        external (atom nil) group (atom -99) organization (atom nil)
        state #(deref (:state @external))
        ids (atom 0)
        message (fn [sender text & [id]]
                  (let [n (swap! ids inc)]
                    {:update_id n :message {:message_id (or id n) :date 1700000000
                                            :from {:id (if (= "Sam" sender) 88 47) :is_bot false :first_name sender}
                                            :chat {:id @group :title "Founders group" :type "supergroup"} :text text}}))
        paired (atom false)
        api (fn [_ method _]
              (case method
                "getMe" {:id 3377 :username "FoundersBot" :is_bot true :can_read_all_group_messages true}
                "getWebhookInfo" {:url ""}
                "getChatMember" {:status "member"}
                "getChatAdministrators" [{:status "administrator" :user {:id 88}}]
                "getUpdates" (if (and (= :waiting (:phase (state))) (compare-and-set! paired false true))
                               [(message "Sam" (str "/pair@FoundersBot " (:challenge (state))))]
                               (or (.poll queue 100 java.util.concurrent.TimeUnit/MILLISECONDS) []))))
        login (fn [post name password] (:token (post "/login" nil {:email (str name "@example.invalid") :password password})))
        look (fn [post person & [history]]
               (get-in (post "/observe" person {:rooms [room] :conversations {room history}}) [:external :rooms room]))
        texts #(mapv :text (:messages %))
        path #(select-keys % [:room :version])
        status (fn [post person] (get-in (post "/observe" person {}) [:settings :connections room]))
        act (fn [post person data] (post "/conversation-source" person (assoc data :path (path (status post person)))))
        page (fn [post person n] (texts (:history (look post person {:page n}))))
        found (fn [post person text] (texts (:history (look post person {:query text}))))
        again
        (fn [post _]
          (let [ada (login post "ada" "correct horse") kim (login post "kim" "second member")
                command #(post "/command" % (assoc %2 :command (str (random-uuid))))]
            (testing "after a restart without a bot the history can still be read, and the group goes on with the same bot only"
              (is (= {:phase :paused :token? false} (select-keys (status post ada) [:phase :token?])))
              (is (= ["Plan A, revised"] (found post kim "plan a")))
              (is (= :invalid (:error (act post ada {:action :resume}))))
              (is (= :invalid (:error (act post ada {:action :resume :token "4488:fixture_only_123456"}))))
              (is (= :denied (:error (act post kim {:action :resume :token token}))))
              (is (:changed (act post ada {:action :resume :token token})))
              (is (= :bound (:phase (await-group #(status post ada) #(= :bound (:phase %)))))))
            (testing "who withdraws disappears from every page, and is no longer shown"
              (is (seq (found post ada "from lee")))
              ;; Also when an old message is changed into the request.
              (.put queue [{:update_id (swap! ids inc) :edited_message (:message (message "Lee" "/forget@FoundersBot" (:from (first (:pages (state))) 2)))}
                           (message "Lee" "Afterwards, from Lee") (message "Sam" "Still here")])
              (is (= "Still here" (last (texts (await-group #(look post ada) #(= "Still here" (last (texts %))))))))
              (is (empty? (found post ada "from lee")))
              (is (= ["Plan A, revised"] (found post ada "plan a"))))
            (testing "the owner can do the same for somebody who asks"
              (let [row (first (:messages (:history (look post ada {:query "plan a"}))))
                    request {:action :erase-person :message (:id row) :page (:page row)}]
                (is (= 1 (:page row)))
                (is (= :denied (:error (act post kim request))))
                (is (:changed (act post ada request)))
                (is (empty? (found post ada "sam")))
                (is (= [] (texts (look post ada)) (page post ada 1)))))
            (testing "a new owner of the room, who has to be an admin, takes the history over"
              (let [person (some #(when (= "Kim" (:name %)) (:id %)) (get-in (post "/observe" ada {}) [:settings :people]))]
                (is (:receipt (command ada {:op :transfer :room room :person person})))
                (is (= :paused (:phase (await-group state #(= :paused (:phase %))))))
                (is (nil? (look post kim)))
                (is (= :denied (:error (act post kim {:action :take-over}))))
                (testing "and who handed the room on can no longer erase it"
                  (is (= :denied (:error (post "/conversation-source" ada {:action :erase :path {:room room :version (:version (state))}}))))
                  (is (nil? (:owner? (status post ada)))))
                (is (:receipt (command ada {:op :set-role :person person :role "admin"})))
                (is (true? (:stale? (status post kim))))
                (is (:changed (act post kim {:action :take-over})))
                (is (= 1 (:pages (look post kim)) (:pages (look post ada))))
                (is (= :denied (:error (act post ada {:action :erase}))))
                (is (false? (:token? (status post kim))))
                (testing "detaching it erases it, and nobody takes it over after that"
                  (is (:receipt (command kim {:op :link-memory :mode "detach" :destination room :memory (:memory (look post kim))})))
                  (is (not= true (:changed (act post kim {:action :take-over}))))
                  (await-group state #(= :empty (:phase %)))
                  (is (nil? (look post kim)))
                  (is (empty? (.listFiles root))))))))]
    (try
      (with-redefs [bot/api-call api]
        (with-server
          (fn [post port]
            (let [ada (login post "ada" "correct horse")
                  read! #(look post ada)
                  command #(post "/command" ada (assoc % :command (str (random-uuid))))
                  request {:action :connect :token token :room room :keep? true :voice? false :assistant? false}
                  after (fn [& messages]
                          (let [mark (str "Mark " (random-uuid))]
                            (.put queue (vec (concat messages [(message "Sam" mark)])))
                            (await-group read! #(= mark (last (texts %))))))]
              (is (:receipt (post "/command" ada {:op :create-room :command room :title "Founders"})))
              (is (= :invalid (:error (post "/conversation-source" ada (assoc request :hours 1)))))
              (is (:changed (post "/conversation-source" ada request)))
              (let [matched (await-group read! #(= :matched (:phase %)))]
                (is (true? (:keep? matched)))
                (is (:memory (post "/conversation-source" ada {:action :attach :mode :mirror :path (path matched)}))))
              (let [join (str "/join@FoundersBot " (:code (read!)))
                    first-id (+ 4 @ids)]
                (after (message "Lee" "Before joining, from Lee") (message "Sam" join) (message "Lee" join)
                       (message "Sam" "Plan A" first-id) (message "Lee" "Agreed, from Lee"))
                (dotimes [i 12] (apply after (for [n (range 20)] (message "Sam" (str "Note " i "-" n)))))
                (testing "older messages move into pages, where they are read and found"
                  (is (= 1 (:pages (read!))))
                  (is (= 155 (count (texts (read!)))))
                  (is (= ["Plan A" "Agreed, from Lee"] (vec (take 2 (page post ada 1)))))
                  (is (= 100 (count (page post ada 1))))
                  (is (nil? (:history (look post ada {:page 2}))))
                  (is (= ["Note 11-7" "Note 0-7"] (filterv #{"Note 11-7" "Note 0-7"} (found post ada "-7"))))
                  (is (empty? (found post ada "before joining"))))
                (testing "an old message can still be edited by who wrote it"
                  (after {:update_id (swap! ids inc) :edited_message (:message (message "Lee" "Not mine" first-id))}
                         {:update_id (swap! ids inc) :edited_message (:message (message "Sam" "Plan A, revised" first-id))})
                  (is (= "Plan A, revised" (first (page post ada 1))))))
              (testing "nothing can be read from the files"
                (let [files (filter #(.isFile %) (file-seq root))]
                  (is (= 2 (count files)))
                  (is (not-any? #(re-find #"Plan A|Note|fixture" (slurp %)) files))))
              (testing "whoever joins the room reads it, and the connection goes on"
                (let [invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
                      kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))]
                  (is (nil? (look post kim)))
                  (is (empty? (found post kim "plan")))
                  (is (:receipt (command {:op :add-member :room room :person (get-in invite [:receipt :id])})))
                  (is (= ["Plan A, revised"] (found post kim "plan a")))
                  (after)
                  (is (nil? (:code (look post kim))))))
              (when (Boolean/getBoolean "simmis.test.room-mail")
                (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "history")]
                  (is (zero? exit) err)))
              (testing "a group that becomes a supergroup goes on, and its new numbers do not touch what was there"
                (.put queue [(assoc-in (message "Sam" nil) [:message :migrate_to_chat_id] -1099)])
                (await-group state #(= -1099 (:chat %)))
                (reset! group -1099)
                (after (message "Sam" "A new start" 5))
                (is (= "Plan A, revised" (first (page post ada 1))))
                (let [old (some #(when (:moved? %) %) (:messages (read!)))]
                  (is (some? old))
                  (is (= :changed (:error (post "/conversation-source" ada {:action :review :text "Late" :reply (:id old)
                                                                            :path (select-keys (read!) [:room :version :memory :generation])}))))))
              (testing "what arrives while the bot is being disconnected is not kept, though the history can be read"
                (let [receive (fn [s]
                                (telegram/receive! {:external (assoc @external :bot 3377 :handle "@FoundersBot" :state (atom s) :write! identity)
                                                    :fence (Object.) :organization @organization :notify! (fn [])}
                                                   3377 (message "Sam" "Too late")))]
                  (is (true? (receive (state))))
                  (is (nil? (receive (dissoc (state) :online?))))))
              (testing "a bot that is removed stops, and the history stays"
                ;; Telegram sends it again, since nobody asked for a later update.
                (let [removal {:update_id (swap! ids inc) :my_chat_member {:chat {:id -1099} :new_chat_member {:status "left"}}}]
                  (.put queue [removal]) (.put queue [removal]))
                (is (= :removed (:reason (await-group #(status post ada) #(= :paused (:phase %))))))
                (is (false? (:online? (read!))))
                (is (= :denied (:error (post "/conversation-source" ada {:action :review :text "Hello" :path (select-keys (read!) [:room :version :memory :generation])}))))
                (is (:changed (act post ada {:action :resume})))
                (await-group read! :online?)
                (after))
              (testing "a disk that cannot be written stops the bot, and the history keeps its place"
                (let [write! (:write! @external) broken (atom true) s (state)
                      copy (assoc @external :state (atom s) :write! (fn [x] (if @broken (throw (ex-info "Full" {})) (write! x))))]
                  (is (thrown? clojure.lang.ExceptionInfo (source/pause! {:external copy :notify! (fn [])})))
                  (is (= [:paused (:rows s) (:pages s)] ((juxt :phase :rows :pages) @(:state copy))))))
              (testing "disconnecting takes the token away and keeps the history"
                (is (:changed (act post ada {:action :disconnect})))
                (is (nil? (:token (state))))
                (is (= ["Plan A, revised"] (found post ada "plan a"))))))
          {:again again
           :stores-setup (fn [conn]
                           (reset! organization conn)
                           (let [capture #(reset! external %)]
                             (-> (telegram-store/stores root key (organization/id @conn))
                                 (update :create #(comp capture %))
                                 (update :saved #(mapv capture %)))))}))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest asking-an-agent-from-telegram
  (let [root (.toFile (Files/createTempDirectory "asking-test" (make-array FileAttribute 0)))
        key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
        room (str (random-uuid))
        queue (java.util.concurrent.LinkedBlockingQueue.)
        external (atom nil) organization (atom nil) sent (atom []) broken (atom false) ids (atom 0) paired (atom false)
        state #(deref (:state @external))
        people {"Ada" 47 "Kim" 88 "Lee" 99}
        message (fn [sender text & [more]]
                  (let [n (swap! ids inc)]
                    {:update_id n :message (merge {:message_id n :date (quot (System/currentTimeMillis) 1000)
                                                   :from {:id (people sender) :is_bot false :first_name sender}
                                                   :chat {:id -99 :title "Founders group" :type "supergroup"} :text text} more)}))
        api (fn [_ method params]
              (case method
                "getMe" {:id 3377 :username "FoundersBot" :is_bot true :can_read_all_group_messages true}
                "getWebhookInfo" {:url ""}
                "getChatMember" {:status "member"}
                "getChatAdministrators" [{:status "administrator" :user {:id 47}}]
                "sendChatAction" true
                "sendMessage" (do (swap! sent conj params)
                                  (if @broken (throw (ex-info "No answer from Telegram" {}))
                                    {:message_id (+ 1000 (count @sent)) :chat {:id -99}}))
                "getUpdates" (if (and (= :waiting (:phase (state))) (compare-and-set! paired false true))
                               [(message "Ada" (str "/pair@FoundersBot " (:challenge (state))))]
                               (or (.poll queue 100 java.util.concurrent.TimeUnit/MILLISECONDS) []))))
        say! (fn [& messages] (.put queue (vec messages)))
        settled #(and (empty? (:asks (state))) (empty? (:sending (state))) (.isEmpty queue))]
    (try
      (with-redefs [bot/api-call api]
        (with-server
          (fn [post port]
            (let [login (fn [name password] (:token (post "/login" nil {:email (str name "@example.invalid") :password password})))
                  ada (login "ada" "correct horse")
                  command #(post "/command" % (assoc %2 :command (str (random-uuid))))
                  look #(get-in (post "/observe" % {:rooms [room]}) [:external :rooms room])
                  workspace #(get-in (post "/observe" % {:rooms [room]}) [:loaded room])
                  chat (comp :chat workspace)
                  act (fn [person data] (post "/conversation-source" person (assoc data :path (select-keys (look person) [:room :version]))))
                  link! (fn [person name]
                          (is (:changed (act person {:action :link})))
                          (let [code (get-in (look person) [:link :command])]
                            (say! (message name code))
                            (await-group #(look person) #(get-in % [:link :linked?]))
                            code))
                  answered (fn [n] (await-group #(count @sent) #(= n %) 400) (await-group settled true?) (last @sent))]
              (is (:receipt (post "/command" ada {:op :create-room :command room :title "Founders"})))
              (is (:changed (post "/conversation-source" ada {:action :connect :token "3377:fixture_only_123456" :room room
                                                              :keep? true :voice? false :assistant? false})))
              (let [matched (await-group #(look ada) #(= :matched (:phase %)))]
                (is (:memory (post "/conversation-source" ada {:action :attach :mode :mirror :path (select-keys matched [:room :version])}))))
              (let [invite (command ada {:op :add-person :name "Kim" :email "kim@example.invalid"})
                    kim (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
                    _ (is (:receipt (command ada {:op :add-member :room room :person (get-in invite [:receipt :id])})))
                    agent (str (random-uuid))
                    _ (is (:receipt (post "/command" ada {:op :add-agent :command agent :room room :basis 0 :handle "var" :name "Vár"
                                                          :persona "secretary" :policy "contextual"})))
                    configure! (fn [settings]
                           (let [basis (:agent-version (workspace ada))]
                             (is (:receipt (command ada (merge {:op :set-agent :room room :agent agent :basis basis
                                                                :policy "contextual" :route "rehearsal"} settings))))))]
                (configure! {})
                (testing "only the owner turns it on, and only then somebody can link an account"
                  (is (= :denied (:error (act ada {:action :link}))))
                  (is (= :denied (:error (act kim {:action :answers :agent agent}))))
                  (is (:changed (act ada {:action :answers :agent agent}))))
                (testing "a code is shown to its person only, works once, and only when posted by a person"
                  (is (:changed (act ada {:action :link})))
                  (let [code (get-in (look ada) [:link :command])]
                    (is (string? code))
                    (is (nil? (:command (:link (look kim)))))
                    (say! (message "Lee" code {:forward_origin {}}) (message "Lee" (str code "0")))
                    (say! (message "Ada" code))
                    (await-group #(look ada) #(get-in % [:link :linked?]))
                    (say! (message "Lee" code) (message "Lee" "@FoundersBot Who are you?"))
                    (await-group settled true?)
                    (is (= {47 1} (frequencies (keys (:links (state))))))))
                (testing "a question becomes a request of that person, and the answer goes back once"
                  (say! (message "Ada" "Just talking") (message "Ada" "@FoundersBots not this one"))
                  (let [question (message "Ada" "@foundersbot, what is due?")]
                    (say! question question)
                    (let [{:keys [chat_id text reply_parameters]} (answered 1)
                          rows (chat ada)]
                      (is (= -99 chat_id))
                      (is (str/includes? text "Local rehearsal"))
                      (is (= (get-in question [:message :message_id]) (:message_id reply_parameters)))
                      (is (= 2 (count rows)))
                      (is (str/ends-with? (:text (first rows)) "what is due?"))
                      (is (not-any? #(str/includes? (:text %) "Just talking") rows))))
                  (testing "and a reply to it asks again"
                    (say! (message "Ada" "And next week?" {:message_thread_id 7 :is_topic_message true :reply_to_message {:message_id 1001 :from {:id 3377}}}))
                    (is (= 7 (:message_thread_id (answered 2))))
                    (is (= 4 (count (chat ada))))))
                (testing "the owner decides who else may ask, as in the room"
                  (link! kim "Kim")
                  (say! (message "Kim" "@FoundersBot And me?"))
                  (is (str/includes? (:text (answered 3)) "cannot ask"))
                  (is (= 4 (count (chat ada))))
                  (configure! {:ask "room"})
                  (say! (message "Kim" "@FoundersBot And me now?"))
                  (is (str/includes? (:text (answered 4)) "Local rehearsal"))
                  (is (= ["And me now?"] (keep #(when (= "Kim" (:author %)) (last (str/split-lines (:text %)))) (chat ada)))))
                (testing "an answer that may have arrived is not sent again"
                  (reset! broken true)
                  (say! (message "Ada" "@FoundersBot Still there?"))
                  (answered 5)
                  (is (= 1 (count (:unanswered (look ada)))))
                  (reset! broken false)
                  (say! (message "Ada" "@FoundersBot And now?"))
                  (is (str/includes? (:text (answered 6)) "Local rehearsal"))
                  (is (= 1 (count (:unanswered (look ada)))) "a later answer does not hide it")
                  (is (= :denied (:error (act kim {:action :checked :seen []}))))
                  (is (:changed (act ada {:action :checked :seen ["not seen"]})))
                  (is (= 1 (count (:unanswered (look ada))))))
                (testing "a reply to an answer that has moved into a page still asks"
                  (swap! (:state @external) assoc :rows [])
                  (say! (message "Ada" "Once more?" {:reply_to_message {:message_id 1001 :from {:id 3377}}}))
                  (is (str/includes? (:text (answered 7)) "Local rehearsal")))
                (testing "open questions end with the attachment, the agent and the time they may wait"
                  (let [s (state) n (count @sent) rows (count (chat ada)) now (System/currentTimeMillis)
                        ask {:id (str (random-uuid)) :sender 47 :link (get-in s [:links 47]) :person (get-in s [:links 47 :person]) :message 3 :text "Late" :at now}
                        host (fn [state & [more]]
                               (merge {:external (assoc @external :state (atom state) :write! identity :now (constantly now))
                                       :fence (Object.) :organization @organization :notify! (fn [])} more))
                        run! (fn [state & [more]]
                               (let [h (host state more)] (telegram-ask/drive! h) @(:state (:external h))))]
                    (is (= [] (:asks (run! (assoc-in (assoc s :asks [ask]) [:path :generation] -1)))))
                    (let [closed (run! (assoc s :asks [ask]) {:reviewers {(str (get-in s [:audience :owner])) true}})]
                      (is (nil? (:answers closed)))
                      (is (empty? (:asks closed))))
                    (testing "a person who left and came back asks and links again"
                      (is (= [[] {}] ((juxt :asks :links) (run! (let [before #(assoc % :membership -1)]
                                                                  (assoc s :asks [(update ask :link before)]
                                                                         :links {47 (before (get-in s [:links 47]))})))))))
                    (is (= [n rows] [(count @sent) (count (chat ada))]))
                    (let [h (host (assoc s :asks [ask]))]
                      (telegram-ask/change! h (str (:person ask)) {:action :answers :agent (str (random-uuid))} true false)
                      (is (empty? (:asks @(:state (:external h))))))
                    (say! (message "Ada" "@FoundersBot From before the outage" {:date 1700000000}))
                    (is (str/includes? (:text (answered 8)) "waited too long"))
                    (is (= rows (count (chat ada))))
                    (testing "an answer to a group that has moved meanwhile leaves none of its old numbers"
                      (let [state (atom (assoc s :asks [(update ask :at - 600000)] :rows [] :answer-ids []))
                            send! (fn [_ _ _] (swap! state assoc :chat -1099) {:message_id 5 :chat {:id -99}})
                            answer! @#'telegram-ask/answer!]
                        (with-redefs [bot/api-call send!]
                          (answer! (assoc-in (host nil) [:external :state] state) (first (:asks @state)) "Late"))
                        (is (= [[] [] [true]] ((juxt :asks :answer-ids #(mapv :moved? (:rows %))) @state)))
                        (is (not-any? :remote (:rows @state)))))
                    (testing "withdrawing while the answer is on its way does not lose what is uncertain"
                      (let [state (atom (assoc s :asks [ask] :unanswered [])) h (assoc-in (host nil) [:external :state] state)
                            crashed (atom nil)
                            send! (fn [_ _ _]
                                    (telegram-ask/change! h (str (:person ask)) {:action :unlink} true false)
                                    (reset! crashed (telegram-ask/restored @state))
                                    {:message_id 5000 :chat {:id -99}})]
                        (with-redefs [bot/api-call send!] (@#'telegram-ask/answer! h ask "Late"))
                        (is (= [(:id ask)] (mapv :id (:unanswered @crashed))))
                        (is (= [[] [] 5000] ((juxt :sending :unanswered #(:remote (peek (:rows %)))) @state)))))
                    (is (= {} (:codes (run! (assoc s :codes {(:person ask) {:code "abc" :until (dec now)}})))) "an expired code can be replaced")
                    (testing "an outcome that was not written is noted in one step"
                      (let [closed (run! (assoc s :asks [] :sending [(select-keys ask [:id :at])] :unanswered []))]
                        (is (= [[] [(:id ask)]] [(:asks closed) (mapv :id (:unanswered closed))]))))))
                (is (= {:asks [{:id "b"}] :unanswered [{:id "a" :at 1}]} (telegram-ask/restored {:asks [{:id "b"}] :sending [{:id "a" :at 1}]})))
                (when (Boolean/getBoolean "simmis.test.room-mail")
                  (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "ask")]
                    (is (zero? exit) err)))
                (testing "who withdraws or leaves the room asks nothing more"
                  (is (:changed (act ada {:action :answers})))
                  (is (empty? (:links (state))) "nobody stays linked to an agent that does not answer")
                  (is (:changed (act ada {:action :answers :agent agent})))
                  (link! ada "Ada")
                  (link! kim "Kim")
                  (say! (message "Ada" "/forget@FoundersBot"))
                  (await-group #(look ada) #(not (get-in % [:link :linked?])))
                  (is (:receipt (command ada {:op :remove-member :room room :person (get-in invite [:receipt :id])})))
                  (let [n (count @sent)]
                    (say! (message "Ada" "@FoundersBot One more?") (message "Kim" "@FoundersBot One more?"))
                    (await-group #(.isEmpty queue) true?)
                    (await-group state #(<= (deref ids) (:floor %)))
                    (await-group settled true? 200)
                    (is (= n (count @sent))))))))
          {:credit 1000000 :allowance 100000
           :stores-setup (fn [conn]
                           (reset! organization conn)
                           (update (telegram-store/stores root key (organization/id @conn)) :create
                                   (fn [create] #(reset! external (create %)))))}))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest live-telegram-is-a-temporary-directed-reader
  (let [file (java.io.File/createTempFile "telegram" ".txt")
        room (str (random-uuid))
        config {:room room :bot 3377 :handle "@FoundersBot" :token-file (.getAbsolutePath file)}
        queue (java.util.concurrent.LinkedBlockingQueue.)
        calls (atom []) review (atom nil) state (atom nil)
        privacy? (atom true)
        api (fn [_ method params]
              (swap! calls conj method)
              (case method
                "getMe" {:id 3377 :username "FoundersBot" :is_bot true :can_read_all_group_messages (not @privacy?)}
                "getWebhookInfo" {:url ""}
                "getChatMember" {:status "member"}
                "getChatAdministrators" (when (= -99 (:chat_id params))
                                          [{:status "administrator" :user {:id 88}}])
                "getUpdates" (or (.poll queue 100 java.util.concurrent.TimeUnit/MILLISECONDS) [])
                (throw (ex-info "Unexpected provider method" {}))))]
    (try
      (Files/setPosixFilePermissions (.toPath file) (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))
      (spit file "3377:fixture_only_123456")
      (is (thrown? clojure.lang.ExceptionInfo (telegram-connection/configuration nil config)))
      (with-redefs [bot/api-call api]
        (with-server
          (fn [post port]
            (let [ada (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                  command #(post "/command" ada (assoc % :command (str (random-uuid))))
                  invite (command {:op :add-person :name "Kim" :email "kim@example.invalid"})
                  other (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
                  _ (is (string? other))
                  _ (is (= room (get-in (post "/command" ada {:op :create-room :command room :title "Founders"}) [:receipt :id])))
                  _ (is (:receipt (command {:op :add-member :room room :person (get-in invite [:receipt :id])})))
                  read! #(post "/observe" % {:rooms [room]})
                  view #(get-in (read! ada) [:external :rooms room])
                  call! #(post "/conversation-source" %1 %2)
                  request (fn [action] {:action action :path (select-keys (view) [:room :version])})
                  message (fn [id text] {:update_id id :message {:message_id id :date 1700000000
                                                                  :from {:id 88 :is_bot false :first_name "Sam"}
                                                                  :chat {:id -99 :title "Founders group" :type "supergroup"}
                                                                  :text text}})
                  pair (request :pair)]
              (is (empty? @calls))
              (is (nil? (get-in (read! other) [:external :rooms room])))
              (is (= :denied (:error (call! other pair))))
              (when (Boolean/getBoolean "simmis.test.room-mail")
                (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "pair")]
                  (is (zero? exit) err)
                  (is (= :denied (:error (call! ada pair))))))
              (is (:changed (call! ada (request :pair))))
              (let [command (:pair-command (await-group view :pair-command))]
                (is (str/starts-with? (str command) "/pair@FoundersBot "))
                (is (nil? (get-in (read! other) [:external :rooms room])))
                (.put queue [(assoc-in (message 1 command) [:message :from :id] 33)
                             (assoc-in (message 2 command) [:message :chat :id] -44)
                             (message 3 command) (message 4 "Before review")]))
              (is (= :matched (:phase (await-group view #(= :matched (:phase %))))))
              (is (= :denied (:error (call! ada pair))))
              (is (:memory (call! ada (assoc (request :attach) :mode :mirror))))
              (is (= {:action "telegram-read-v1" :chat-id -99 :admin-id 88 :bot-id 3377 :storage "memory-only"}
                     (select-keys @review [:action :chat-id :admin-id :bot-id :storage])))
              (let [scope (view)
                    prefix (str (:share-command scope) " ")
                    edit (fn [id text] {:update_id id :edited_message (:message (message 9 text))})]
                (is (true? (:live? scope)))
                (is (empty? (:messages scope)))
                (is (= :denied (:error (call! ada {:action :simulate :command (str (random-uuid)) :reply nil :text "No"
                                                   :path (select-keys scope [:room :version :memory :generation])}))))
                (.put queue [(message 5 "Ordinary conversation")
                             (message 6 "/share@FoundersBot stale-code Old")
                             (assoc-in (message 7 (str prefix "Wrong group")) [:message :chat :id] -11)
                             (assoc-in (message 8 (str prefix "Forwarded")) [:message :forward_origin] {})
                             (message 9 (str prefix "Tuesday")) (edit 10 (str prefix "Wednesday"))])
                (let [v (await-group view #(get-in % [:messages 0 :edited?]))]
                  (is (= ["Wednesday"] (mapv :text (:messages v))))
                  (let [shared (get-in (read! other) [:external :rooms room])]
                    (is (= (:messages v) (:messages shared)))
                    (is (nil? (:share-command shared))))
                  (is (not (str/includes? (pr-str v) "fixture_only")))
                  (is (not (str/includes? (pr-str (dissoc (read! ada) :external)) "Wednesday"))))
                (when (Boolean/getBoolean "simmis.test.room-mail")
                  (let [{:keys [exit err]} (shell/sh "node" "test/telegram.cjs" (str port) "live")]
                    (is (zero? exit) err)))
                (.put queue [(edit 11 "Withdrawn")])
                (is (= [] (:messages (await-group view #(= [] (:messages %))))))
                (.put queue [(message 12 (str prefix "Again"))])
                (is (= ["Again"] (mapv :text (:messages (await-group view #(seq (:messages %)))))))
                (.put queue [(message 13 "/forget@FoundersBot")])
                (is (= [] (:messages (await-group view #(= [] (:messages %))))))
                (.put queue [(message 14 (str prefix "Last"))
                             {:update_id 15 :my_chat_member {:chat {:id -99} :new_chat_member {:status "left"}}}])
                (is (= :ready (:phase (await-group view #(= :ready (:phase %))))))
                (is (not (str/includes? (pr-str @@state) "Last"))))
              (testing "a new pairing is independent and ends with the initiating session"
                (is (:changed (call! ada (request :pair))))
                (let [challenge (:pair-command (await-group view :pair-command))]
                  (.put queue [(message 16 challenge)])
                  (is (= :matched (:phase (await-group view #(= :matched (:phase %))))))
                  (is (:memory (call! ada (assoc (request :attach) :mode :interleaved))))
                  (.put queue [(message 17 (str (:share-command (view)) " Ephemeral"))])
                  (is (= ["Ephemeral"] (mapv :text (:messages (await-group view #(seq (:messages %)))))))
                  (post "/logout" ada {})
                  (is (nil? (get-in (read! other) [:external :rooms room])))
                  (is (= :ready (:phase (await-group #(deref @state) #(= :ready (:phase %))))))
                  (is (nil? (:rows @@state)))))
              (let [owner (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                    offer #(get-in (read! owner) [:external :rooms room])]
                (reset! privacy? false)
                (is (:changed (call! owner {:action :pair :path (select-keys (offer) [:room :version])})))
                (is (= :failed (:reason (await-group offer #(= :failed (:reason %)))))))
              (is (= #{"getMe" "getWebhookInfo" "getChatMember" "getChatAdministrators" "getUpdates"} (set @calls)))))
          {:review-setup (paired (atom (fn [prompt] (reset! review (:review prompt)) (:id prompt))))
           :external-setup (fn [conn]
                             (let [source (telegram-connection/configuration ((paired (atom :id)) conn) config)]
                               (reset! state (:state source))
                               source))}))
      (finally (io/delete-file file true)))))

(deftest private-replies-are-only-simulated
  (let [file (java.io.File/createTempFile "private-reply" ".json")
        running (atom nil)]
    (try
      (spit file (json/write-value-as-string sample-mail))
      (with-server
        (fn [post port]
          (let [login #(-> (post "/login" nil {:email %1 :password %2}) :token)
                owner (login "ada@example.invalid" "correct horse")
                invite (post "/command" owner {:op :add-person :command (str (random-uuid))
                                               :role "admin" :name "Eve" :email "other@example.invalid"})
                admin (:token (post "/join" nil {:invitation (:invitation invite) :password "second admin"}))
                offer #(first (get-in (post "/observe" owner {}) [:settings :personal :mail]))
                connect! #(post "/mail-connection" owner (assoc (select-keys (offer) [:selection :revision]) :connect %))
                _ (is (:changed (connect! true)))
                {:keys [selection generation]} (offer)
                scope {:memory selection :generation generation :conversations? true}
                read! #(get-in (post "/observe" owner {:browsers {"tab" %}}) [:browsers "tab" :data])
                listing (loop [n 80]
                          (let [result (read! scope)]
                            (if (or (:rows result) (zero? n)) result
                                (do (Thread/sleep 25) (recur (dec n))))))
                detail (assoc scope :thread "pair" :revision (:revision listing))
                slot #(get-in (read! detail) [:replies "a"])
                request (fn [action] {:request detail :message "a" :action action :basis (:version (slot))})
                act! #(post "/mail-reply" owner %)
                body {:to "bob@example.invalid" :text "Only in the private review"}
                review! #(act! (merge (request :review) body))
                host @running
                actor (first (keys (get-in host [:mail :sources])))
                refresh! (fn [copy]
                           (spit file (json/write-value-as-string copy))
                           (#'mail/refresh! host [actor selection]))]
            (is (= 2 (count (:rows listing))))
            (is (string? admin))
            (is (= :denied (:error (post "/mail-reply" admin (request :edit)))))
            (is (= :invalid (:error (act! (assoc-in (request :edit) [:request :room] "sales")))))
            (is (= :denied (:error (act! (assoc (request :edit) :message "c")))))
            (is (= :stale (:error (act! (request :simulate)))))
            (is (:changed (act! (request :edit))))
            (doseq [change [{:to "a@example.org,b@example.org"} {:to "a@example.org\nBcc: b@example.org"}
                            {:from "another@example.org"} {:text " "} {:text (apply str (repeat 32769 "a"))}
                            {:attachments []} {:bcc "b@example.org"}]]
              (is (= :invalid (:error (act! (merge (request :review) body change))))))
            (is (:changed (review!)))
            (is (= body (select-keys (slot) [:to :text])))
            (is (= "personal@example.invalid" (:reply-from (read! detail))))
            (is (= listing (read! scope)))
            (let [other (read! (assoc detail :thread "different"))
                  preview (read! (assoc detail :preview {:message "a"}))]
              (is (= (:head listing) (:head other)))
              (is (empty? (:replies other)))
              (is (= ["Private agenda"] (mapv :text (:messages preview))))
              (is (not (str/includes? (pr-str preview) (:text body)))))
            (let [old (request :simulate)
                  edit (request :edit)
                  encode @#'server/encode]
              (testing "editing during encoding prevents delivery of an outdated review"
                (let [reply (with-redefs [server/encode
                                          (fn [exchange value]
                                            (let [out (encode exchange value)]
                                              (when (get-in value [:browsers "tab" :data :replies "a"])
                                                (is (:changed (act! edit))))
                                              out))]
                              (post "/observe" owner {:browsers {"tab" detail}}))]
                  (is (= :changed (:error reply)))
                  (is (nil? (:browsers reply)))))
              (is (= :stale (:error (act! old))))
              (is (:changed (review!)))
              (is (= :stale (:error (act! old)))))
            (let [confirm (request :simulate)
                  receipt {:simulated (:basis confirm)}]
              (is (= :invalid (:error (act! (assoc confirm :to "other@example.org")))))
              (refresh! (assoc sample-mail :observed 2000))
              (let [results (mapv (fn [_] (future (act! confirm))) (range 2))]
                (is (= [receipt receipt] (mapv #(dissoc @% :status) results))))
              (is (= :simulated (:state (slot))))
              (is (= 2000 (:observed (slot))))
              (is (pos-int? (:at (slot))))
              (is (= (:basis confirm) (:occurrence (slot))))
              (is (:changed (act! (request :discard))))
              (is (nil? (:text (slot))))
              (is (= :stale (:error (act! confirm)))))
            (is (:changed (act! (request :edit))))
            (is (:changed (review!)))
            (let [confirm (request :simulate)]
              (refresh! (update sample-mail :messages conj (assoc (first (:messages sample-mail)) :id "new")))
              (is (= :changed (:error (act! confirm))))
              (refresh! sample-mail)
              (is (nil? (slot)))
              (is (= :stale (:error (act! confirm)))))
            (when (Boolean/getBoolean "simmis.test.room-mail")
              (let [{:keys [exit err]} (shell/sh "node" "test/mail-reply.cjs" (str port))]
                (is (zero? exit) err)))
            (is (:changed (act! (request :edit))))
            (is (:changed (review!)))
            (let [confirm (request :simulate)]
              (is (:changed (connect! false)))
              (is (= :denied (:error (act! confirm))))
              (is (:changed (connect! true)))
              (is (= :denied (:error (act! confirm)))))))
        (assoc (private-mail file file) :test-host running))
      (finally (io/delete-file file)))))

(deftest private-mail-selection
  (let [answer (atom nil)
        file (java.io.File/createTempFile "private-mail" ".json")
        work (java.io.File/createTempFile "work-mail" ".json")]
    (try
      (spit file (json/write-value-as-string sample-mail))
      (spit work (json/write-value-as-string
                  (-> sample-mail (dissoc :google-account) (assoc :address "work@example.invalid" :provider "briefkasten")
                      (assoc-in [:messages 1 :text] "Work agenda"))))
      (is (thrown? Exception (mail/load-folder (assoc sample-mail :file (str file) :folder "Other"))))
      (with-server
        (fn [post _]
          (let [login #(-> (post "/login" nil {:email %1 :password %2}) :token)
                owner (login "ada@example.invalid" "correct horse")
                invite (post "/command" owner {:op :add-person :command (str (random-uuid))
                                               :name "Kim" :email "kim@example.invalid"})
                other (:token (post "/join" nil {:invitation (:invitation invite) :password "second member"}))
                observe #(post "/observe" %1 {:browsers {"tab" %2}})
                response [:browsers "tab" :data]
                owned #(filterv :private? (:owned (post "/observe" % {})))
                settings #(get-in (post "/observe" % {}) [:settings :personal :mail])
                [offer office] (settings owner)
                select! #(post "/mail-connection" %1 (assoc (select-keys %2 [:selection :revision]) :connect %3))]
            (is (some? other))
            (is (= false (:connected? offer)))
            (is (empty? (owned owner)))
            (is (nil? (settings other)))
            (is (= :stale (:error (select! other offer true))))
            (is (true? (:changed (select! owner offer true))))
            (is (true? (:changed (select! owner office true))))
            (let [[active second-account] (settings owner)
                  scope {:memory (:selection active) :generation (:generation active) :conversations? true}
                  work-scope {:memory (:selection second-account) :generation (:generation second-account) :conversations? true}
                  load-list (fn [scope]
                              (loop [n 40]
                                (let [reply (observe owner scope)]
                                  (if (and (pos? n) (or (= :changed (:error reply))
                                                        (= :loading (get-in reply (conj response :error)))))
                                    (do (Thread/sleep 25) (recur (dec n)))
                                    (get-in reply response)))))
                  listing (load-list scope)
                  work-list (load-list work-scope)
                  work-detail (assoc work-scope :thread "pair" :revision (:revision work-list))
                  detail (assoc scope :thread "pair" :revision (:revision listing))
                  read-mail #(get-in (observe owner %) response)]
              (is (:connected? active))
              (is (= #{(:memory scope) (:memory work-scope)} (set (map :id (owned owner)))))
              (is (every? #(and (:read-only? %) (some #{:conversations} (:capabilities %))
                                (not (or (:git %) (:book %) (:manage? %) (:rename? %)))) (owned owner)))
              (is (empty? (owned other)))
              (is (empty? (filter :private? (:owned (post "/command" owner {:op :rooms})))))
              (is (= :denied (:error (post "/command" owner (assoc (dissoc scope :conversations?) :op :files)))))
              (is (= :denied (:error (read-mail (assoc scope :room "borrowed")))))
              (let [both (:browsers (post "/observe" owner {:browsers {"a" detail "b" work-detail}}))]
                (is (= ["Private agenda" "Work agenda"]
                       (mapv #(get-in both [% :data :messages 0 :text]) ["a" "b"]))))
              (is (= "Work agenda" (get-in (read-mail work-detail) [:messages 0 :text])))
              (is (= :changed (:error (read-mail (assoc detail :memory (:selection second-account))))))
              (is (= :changed (:error (read-mail (assoc work-detail :revision (:revision listing))))))
              (is (= "Private agenda" (get-in (read-mail detail) [:messages 0 :text])))
              (is (= [2 1] (mapv :count (:rows listing))))
              (is (not (str/includes? (pr-str listing) "SGk=")))
              (is (= ["pair"] (mapv :thread (:rows (read-mail (assoc scope :query "AGENDA"))))))
              (is (= :changed (:error (read-mail (assoc detail :revision "stale")))))
              (is (= :denied (:error (read-mail (update detail :generation inc)))))
              (is (= {:unchanged? true}
                     (get-in (post "/observe" owner {:browsers {"tab" detail} :heads {"tab" (:head listing)}}) response)))
              (is (= :denied (get-in (observe other detail) (conj response :error))))
              (let [messages (:messages (read-mail detail))]
                (is (= ["a" "b"] (mapv :id messages)))
                (is (= "SGk=" (get-in messages [0 :attachments 0 :data])))
                (is (not (str/includes? (pr-str messages) "unprojected"))))
              (check-private-preview post owner other (get-in invite [:receipt :id]) detail answer)
              (testing "a disconnect during response encoding discards the private reply"
                (let [encode @#'server/encode
                      response (with-redefs [server/encode
                                             (fn [exchange value]
                                               (let [out (encode exchange value)]
                                                 (when (get-in value (conj response :messages))
                                                   (select! owner active false))
                                                 out))]
                                 (observe owner detail))]
                  (is (= :changed (:error response)))
                  (is (nil? (:browsers response)))))
              (is (= :denied (:error (read-mail detail))))
              (is (= :stale (:error (select! owner offer true))))
              (is (= [false true] (mapv :connected? (settings owner))))
              (is (= [(:memory work-scope)] (mapv :id (owned owner))))
              (is (:changed (select! owner (first (settings owner)) true)))
              (is (= :denied (:error (read-mail detail))))
              (is (= "Work agenda" (get-in (read-mail work-detail) [:messages 0 :text]))))))
        (assoc (private-mail file work) :review-setup (paired answer)))
      (finally (io/delete-file file) (io/delete-file work)))))

(defn -main []
  (let [result (t/run-tests 'is.simm.desktop.server-test 'is.simm.desktop.room-calendar-test 'is.simm.desktop.drive-import-test 'is.simm.desktop.live-test 'is.simm.desktop.camera-test)]
    (System/exit (if (t/successful? result) 0 1))))
