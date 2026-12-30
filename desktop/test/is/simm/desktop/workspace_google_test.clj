(ns is.simm.desktop.workspace-google-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [is.simm.desktop.google-connection :as connection]
            [is.simm.desktop.organization :as org]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.drive-import :as drive]
            [is.simm.desktop.files :as files]
            [geschichte.repo :as repo]
            [is.simm.desktop.mirror-store :as mirror]
            [is.simm.desktop.dropbox-mirror :as dropbox]
            [is.simm.desktop.graph-mirror :as graph]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.private-store :as private]
            [is.simm.desktop.room-calendar :as calendar]
            [is.simm.desktop.google-calendar :as google-calendar]
            [is.simm.desktop.server :as desktop]
            [is.simm.desktop.server-test :as server]
            [jsonista.core :as json])
  (:import [java.lang ProcessBuilder$Redirect]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- with-provider [provider exercise]
  (let [process (.start (doto (ProcessBuilder. ["node" "test/workspace/fixtures.mjs" provider])
                          (.redirectError ProcessBuilder$Redirect/INHERIT)))
        root (.toFile (Files/createTempDirectory "workspace" (make-array FileAttribute 0)))]
    (try
      (with-open [in (io/reader (.getInputStream process))
                  out (io/writer (.getOutputStream process))]
        (let [read! #(let [line (deref (future (.readLine in)) 20000 nil)]
                       ;; Closing the reader waits on the blocked readLine.
                       (when-not line
                         (.destroyForcibly process)
                         (throw (ex-info "Fixture failed to respond" {:provider provider})))
                       line)
              {:keys [port token calendar]} (json/read-value (read!) json/keyword-keys-object-mapper)
              file (io/file root "fixture")
              fixed @#'google/fixed-reader
              advance! (fn []
                         (.write out "update\n")
                         (.flush out)
                         (is (= "updated" (read!))))]
          (spit file token)
          (with-redefs [google/fixed-reader (fn [_ pattern token!]
                                              (fixed (str "http://127.0.0.1:" port) pattern token!))]
            (exercise (google/reader (str file)) advance! (or calendar port) root))))
      (finally
        (.destroyForcibly process)
        (.waitFor process)
        (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest team-calendar-follows-changes
  (with-provider "calendar"
    (fn [fetch advance! id _]
      (let [selection {:calendar id :titles? true :room-calls? true}
            room (str (random-uuid))
            day "2026-04-02"
            now (:from (period/coordinates {:date day}))
            refresh #(google-calendar/observe fetch selection now)
            snapshot (atom (refresh))]
        (#'server/with-server
          (fn [post port]
            (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                  home (:id (first (:directory (post "/observe" token {}))))
                  created (post "/command" token {:op :create-room :title "Operations" :command room})
                  view #(:schedule (post "/command" token {:op :calendar :room room :date day}))
                  first-view (view)
                  [busy meeting] (:events first-view)]
              (is (= room (get-in created [:receipt :id])))
              (let [other (post "/command" token {:op :calendar :room home :date day})]
                (is (= day (:date other)))
                (is (not (contains? other :schedule))))
              (is (= ["Busy" false true] ((juxt :title :room-call? :all-day?) busy)))
              (is (= ["Planning" true] ((juxt :title :room-call?) meeting)))
              (is (not (re-find #"Private appointment|@group.calendar" (pr-str first-view))))
              (let [{:keys [exit err]} (shell/sh "node" "test/workspace/calendar.cjs" (str port) day room)]
                (is (zero? exit) err))
              (advance!)
              (reset! snapshot (refresh))
              (let [events (:events (view))]
                (is (= ["Rescheduled"] (mapv :title events)))
                (is (= (:id meeting) (:id (first events))))
                (is (< (:from meeting) (:from (first events))))
                (is (false? (:room-call? (first events)))))))
          {:room-events (fn [requested interval]
                          (when (= room requested) (calendar/project @snapshot interval now)))})))))

(deftest nested-drive-folder-import
  (with-provider "drive"
    (fn [fetch advance! _ root]
      (let [selection {:folders ["team"]}
            preview #(drive/plan fetch selection)
            plan (preview)
            {:keys [folders path]} (ffirst (:batches plan))
            stage! #(drive/stage! fetch selection (:revision %1) 0 (io/file root %2))]
        (is (= ["Operations" "Plans"] (mapv :name folders)))
        (is (= [:restricted] (mapv :skipped (:skipped plan))))
        (is (= 1 (:staged (stage! plan "first"))))
        (advance!)
        (is (thrown? clojure.lang.ExceptionInfo (stage! plan "next")))
        (is (not (.exists (io/file root "next"))))
        (is (= 1 (:staged (stage! (preview) "next"))))
        (files/with-store (io/file root "memory") (str (random-uuid))
          (fn [conn]
            (let [publish (fn [dir]
                            (files/save! conn "Ada" {:command (str (random-uuid)) :basis (files/head conn)
                                                     :path path :text (slurp (io/file root dir path))})
                            (files/head conn))
                  one (publish "first")
                  two (publish "next")]
              (is (= "one" (files/source conn path one)))
              (is (= "two" (files/source conn path two))))))))))

(deftest connected-import-makes-a-draft
  (with-provider "drive"
    (fn [fetch advance! _ _]
      (let [memory (str (random-uuid))
            host (atom nil)
            review (atom :id)
            reviewed (atom nil)
            actor #(str (:id (org/account @% "ada@example.invalid")))
            address "team@example.invalid"
            path (:path (ffirst (:batches (drive/plan fetch {:folders ["team"]}))))
            account (fn [conn] {:person (actor conn) :provider :google :address address})
            response {:access_token "fixture" :expires_in 3600 :token_type "Bearer"
                      :scope "openid email https://www.googleapis.com/auth/drive.readonly"}]
        (with-redefs [connection/exchange! (fn [request]
                                              (cond-> response (= "authorization_code" (:grant_type request))
                                                (assoc :refresh_token "synthetic")))
                      google/identity-key (fn [_ email] (is (= address email)) "team")
                      google/workspace-check! (fn [_ permission] (is (= :drive-read permission)))]
          (#'server/with-server
            (fn [post port]
              (let [login #(:token (post "/login" nil {:email % :password "correct horse"}))
                    ada (login "ada@example.invalid")
                    invite (post "/command" ada {:op :add-person :command (str (random-uuid))
                                                 :role "admin" :name "Eve" :email "other@example.invalid"})
                    eve (:token (post "/join" nil {:invitation (:invitation invite) :password "second admin"}))
                    settings #(get-in (post "/observe" % {}) [:settings :personal])
                    account! #(#'server/proxy-request port "/connections"
                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada) %)
                    command #(post "/command" ada (merge {:command (str (random-uuid))} %))
                    item #(first (:external-accounts (settings ada)))
                    imports #(:file-imports (settings %))
                    run! #(post "/file-import" ada %)]
                (is (seq eve))
                (is (:receipt (command {:op :create-memory :title "Records" :command memory})))
                (is (nil? (imports ada)))
                (let [[headers body] (account! {:action :connect :id (:id (item))})
                      cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                      state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
                  (is (str/includes? (first (#'server/proxy-request port (str "/connections/callback?code=ok&state=" state)
                                              (str "Cookie: " cookie) nil)) "/connections/connected")))
                (let [offer (first (imports ada))
                      request (select-keys offer [:id :revision])
                      preview (run! request)
                      copy (assoc request :preview (:preview preview) :batch 1)
                      drafts #(filter (comp #{memory} :memory) (:proposals (post "/observe" ada {})))
                      conn ((:file-conn @host) memory)]
                  (let [mirrors #(:file-mirrors (settings %))
                        target (select-keys (first (mirrors ada)) [:id :revision])
                        refresh #(post "/file-mirror" ada target)]
                    (is (seq (:id target)))
                    (is (nil? (mirrors eve)))
                    (is (= :denied (:error (post "/file-mirror" eve target))))
                    (is (:error (post "/file-mirror" ada (assoc target :selection {:my-drive true}))))
                    (reset! review (constantly ""))
                    (is (= :declined (:error (refresh))))
                    (reset! review (fn [{:keys [review id]}] (reset! reviewed review) id))
                    (let [version (refresh)
                          open (assoc target :head (:head version) :file "notes")]
                      (is (= "file-mirror-v1" (:action @reviewed)))
                      (is (= [nil :restricted] (mapv :skipped (:files version))))
                      (is (= "one" (:text (post "/file-mirror" ada open))))
                      (is (:error (post "/file-mirror" eve open)))
                      (is (:error (post "/file-mirror" ada (assoc open :file "restricted"))))
                      (is (= (:head version) (:head (refresh))))
                      (is (not (str/includes? (pr-str (settings ada)) "meeting.txt")))
                      (reset! reviewed nil)))
                  (is (= "Records" (:destination offer)))
                  (is (nil? (imports eve)))
                  (is (:error (post "/file-import" eve request)))
                  (is (:error (run! (assoc request :memory memory))))
                  (with-redefs [hidden/some? (constantly true)]
                    (is (= :hidden (:error (run! request))))
                    (is (= :hidden (:error (run! copy)))))
                  (is (= [1 1 1] ((juxt :files :batches :skipped) preview)))
                  (is (not (str/includes? (pr-str preview) "meeting.txt")))
                  (is (empty? (drafts)))
                  (reset! review (constantly ""))
                  (is (= :declined (:error (run! copy))))
                  (is (empty? (drafts)))
                  (let [room (str (random-uuid))
                        link {:op :link-memory :memory memory :destination room}
                        attached (atom nil)]
                    (is (:receipt (command {:op :create-room :title "Planning" :command room})))
                    (reset! review (fn [{:keys [id]}]
                                     (reset! attached (command (assoc link :mode "attach" :permission "read")))
                                     id))
                    (is (:error (run! copy)))
                    (is (:receipt @attached))
                    (is (nil? (imports ada)))
                    (is (empty? (drafts)))
                    (is (:receipt (command (assoc link :mode "detach")))))
                  (reset! review (fn [{:keys [review id]}] (reset! reviewed review) id))
                  (advance!)
                  (is (:error (run! copy)))
                  (is (nil? @reviewed))
                  (is (empty? (drafts)))
                  (let [{:keys [exit err]} (shell/sh "node" "test/workspace/import.cjs" (str port))]
                    (is (zero? exit) err))
                  (is (= ["file-import-v1" memory path "2"]
                         [(:action @reviewed) (:memory @reviewed)
                          (get-in @reviewed [:files 0 :path]) (get-in @reviewed [:files 0 :version])]))
                  (is (= "empty" (files/head conn)))
                  (is (= 1 (count (drafts))))
                  (let [{:keys [id tip]} (first (drafts))
                        decide #(command {:op :decide-proposal :memory memory :proposal id :tip tip :decision %})]
                    ;; Disconnect after a preview has been encoded and during a
                    ;; second import approval. The previous draft remains usable.
                    (let [entered (promise) encoded (promise) release (promise)
                          encode @#'desktop/encode
                          target (select-keys (first (:file-mirrors (settings ada))) [:id :revision])
                          version (post "/file-mirror" ada target)
                          open (assoc target :head (:head version) :file "notes")
                          data (assoc request :preview (:preview (run! request)) :batch 1)]
                      (is (:head version))
                      (reset! review (fn [prompt] (deliver entered true) (deref release 30000 nil) (:id prompt)))
                      (with-redefs [desktop/encode
                                    (fn [exchange result]
                                      (let [out (encode exchange result)]
                                        (when (= "two" (:text result))
                                          (deliver encoded true)
                                          (deref release 30000 nil))
                                        out))]
                        (let [pending (future (run! data))
                              preview (future (post "/file-mirror" ada open))]
                          (try
                            (is (true? (deref entered 10000 false)))
                            (is (true? (deref encoded 10000 false)))
                            (is (:changed (edn/read-string (second (account! (assoc (select-keys (item) [:id :revision])
                                                                                   :action :remove))))))
                            (finally (deliver release true)))
                          (is (= :changed (:error (deref preview 5000 nil))))
                          (is (:error (deref pending 5000 nil)))
                          (is (= 1 (count (drafts))))))
                      (is (:error (post "/file-mirror" ada open))))
                    (is (nil? (imports ada)))
                    (is (nil? (:file-mirrors (settings ada))))
                    (is (:error (run! request)))
                    (is (:receipt (decide "proposed")))
                    (is (:receipt (decide "accepted")))
                    (is (= "two" (files/source conn path (files/head conn))))))))
            {:mirror-setup (fn [conn] [{:connection (account conn) :selection {:folders ["team"]} :label "Plans"}])
             :origin "https://desk.invalid" :authority "desk.invalid" :test-host host
             :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
             :organization-id (random-uuid) :review-setup (#'server/paired review)
             :import-setup (fn [conn] [{:connection (account conn) :selection {:folders ["team"]}
                                        :label "Operations" :memory memory}])
             :account-setup (fn [conn] [(#'connection/account-offer
                                          {:person (actor conn) :address address :permission :drive-read
                                           :client-id "example" :client-secret "private"})])}))))))

(defn- mirror-host [root]
  {:fence (Object.) :organization-id (random-uuid) :private-root root
   :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")})

(deftest a-private-mirror-publishes-a-complete-revision
  (with-provider "drive"
    (fn [fetch advance! _ root]
      (let [host (mirror-host root)
            scan (partial drive/mirror fetch {:folders ["team"]})
            live (constantly true)
            refresh #(mirror/refresh! host :selection % live)
            open #(mirror/preview host :selection scan live (:head %) "notes")
            original (refresh scan)
            head #(get (#'mirror/with-store host :selection (fn [s] (select-keys s [:cursor :head]))) %)]
        (is (= "one" (:text (open original))))
        (is (thrown? Exception (refresh (fn [cursor]
                                         (let [plan (scan cursor)]
                                           (advance!)
                                           plan)))))
        (is (= (:head original) (str (head :head))))
        (is (= "1" (:token (head :cursor))))
        (is (thrown? Exception (open original)))
        (let [authorized (atom true)
              before-publish (fn [cursor]
                               (update (scan cursor) :finish!
                                       (fn [finish] #(do (reset! authorized false) (finish)))))]
          (is (thrown? Exception (mirror/refresh! host :selection before-publish
                                                 #(when-not @authorized (throw (ex-info "Ended" {}))))))
          (is (= (:head original) (str (head :head))))
          (is (= "1" (:token (head :cursor)))))
        (let [next (refresh scan)]
          (is (not= (:head original) (:head next)))
          (is (= "two" (:text (open next))))
          (is (thrown? Exception (open original)))
          (is (thrown? Exception (mirror/preview host :replacement scan live (:head next) "notes")))
          (is (= "2" (:token (head :cursor))))
          (#'mirror/with-store host :selection
            (fn [{:keys [conn]}]
              (let [old-tree (repo/tree-at conn (parse-uuid (:head original)))
                    new-tree (repo/tree-at conn (parse-uuid (:head next)))]
                (is (= 2 (count old-tree)))
                (is (= (keys old-tree) (keys new-tree)))
                (is (not= old-tree new-tree))
                (is (not (str/includes? (pr-str old-tree) "meeting.txt")))
                (is (not (str/includes? (String. ^bytes (repo/read-at conn (parse-uuid (:head next)) "manifest") "UTF-8")
                                        "meeting.txt")))))))))))

(defn- local-http [port method path headers body limit]
  ;; Tests only. Never contact the external origin, including on a redirect.
  (let [connection ^java.net.HttpURLConnection
        (.openConnection (.toURL (java.net.URI. (str "http://127.0.0.1:" port path))))]
    (try
      (doto connection (.setInstanceFollowRedirects false) (.setRequestMethod method)
                       (.setConnectTimeout 3000) (.setReadTimeout 3000))
      (doseq [[k v] headers] (.setRequestProperty connection k v))
      (when body
        (.setDoOutput connection true)
        (with-open [out (.getOutputStream connection)]
          (.write out ^bytes (json/write-value-as-bytes body))))
      (let [status (.getResponseCode connection)]
        (if (= 302 status)
          {:location (.getHeaderField connection "Location")}
          (with-open [input (if (= status 200) (.getInputStream connection) (.getErrorStream connection))]
            (let [data (.readNBytes input (inc limit))]
              (is (<= (alength data) limit))
              {:status status :data data :result (.getHeaderField connection "Dropbox-API-Result")}))))
      (finally (.disconnect connection)))))

(defn- surrogate [port provider selection downloads]
  (let [headers {"Authorization" "Bearer fixture"}
        decode #(json/read-value % json/keyword-keys-object-mapper)
        page (fn [{:keys [status data]}] (assoc (decode data) :status status))
        get! (fn [url]
               (let [prefix "https://graph.microsoft.com"]
                 (assert (str/starts-with? url (str prefix "/v1.0/")))
                 (local-http port "GET" (subs url (count prefix)) headers nil 2097152)))]
    (case provider
      "graph"
      (partial graph/scan (comp page get!)
               (fn [url limit]
                 (swap! downloads inc)
                 (let [{:keys [location]} (get! url)]
                   (is (= "https://fixture.sharepoint.com/private/plan" location))
                   (:data (local-http port "GET" "/private/plan" {} nil limit))))
               selection)
      "dropbox"
      (partial dropbox/scan
               (fn [path body] (page (local-http port "POST" path headers body 2097152)))
               (fn [path arg limit]
                 (swap! downloads inc)
                 (let [{:keys [result data]} (local-http port "POST" path
                                                        (assoc headers "Dropbox-API-Arg" (json/write-value-as-string arg))
                                                        nil limit)]
                   {:metadata (decode result) :data data}))
               selection))))

(deftest file-services-follow-the-same-private-history
  (doseq [[provider selection] [["graph" {:drive "personal"}] ["graph" {:drive "library"}]
                                ["dropbox" {:root true}]]]
    (with-provider provider
      (fn [_ advance! port root]
        (let [host (mirror-host root)
              downloads (atom 0)
              scan (surrogate port provider selection downloads)
              live (constantly true)
              refresh #(mirror/refresh! host selection scan live)
              open #(mirror/preview host selection scan live (:head %) (get-in % [:files 0 :id]))
              start (refresh)]
          (is (= "one" (:text (open start))))
          (is (= ["Notes"] (get-in start [:files 0 :folders])))
          (is (= (:head start) (:head (refresh))))
          (advance!)
          (is (thrown? Exception (open start)))
          (let [moved (refresh)]
            (is (not= (:head start) (:head moved)))
            (is (= ["Archive"] (get-in moved [:files 0 :folders])))
            (is (= "one" (:text (open moved))))
            (is (= 1 @downloads)))
          (advance!)
          (let [edited (refresh)]
            (is (= 2 @downloads))
            (is (= "two" (:text (open edited))))
            (advance!)
            (is (empty? (:files (refresh))))
            (is (thrown? Exception (open edited))))
          (advance!)
          (let [rebuilt (refresh)]
            (is (= "two" (:text (open rebuilt))))
            (advance!)
            (is (thrown? Exception (refresh)))
            (is (thrown? Exception (open rebuilt)))))))))

(deftest one-person-can-follow-several-drives-and-accounts
  (with-provider "drive"
    (fn [_ _ _ _]
      (let [address #(str % "@example.invalid")
            account (fn [conn id] {:person (str (:id (org/account @conn "ada@example.invalid")))
                                   :provider :google :address (address id)})
            mapping (fn [conn id drive] {:label (str id "/" drive) :connection (account conn id)
                                         :selection {:shared-drive drive}})]
        (with-redefs [connection/exchange!
                      (fn [{:keys [client_id grant_type]}]
                        (cond-> {:access_token client_id :expires_in 3600 :token_type "Bearer"
                                 :scope "openid email https://www.googleapis.com/auth/drive.readonly"}
                          (= "authorization_code" grant_type) (assoc :refresh_token "synthetic")))
                      google/gmail-token-reader
                      (fn [id] (fn [_ _ _] (json/write-value-as-bytes
                                             {:email_verified true :email (address id) :sub id})))
                      google/workspace-check! (fn [_ _])]
          (#'server/with-server
            (fn [post port]
              (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                    permissions #(get-in (post "/observe" token {}) [:settings :personal :external-accounts])
                    selections #(get-in (post "/observe" token {}) [:settings :personal :file-mirrors])
                    account! #(#'server/proxy-request port "/connections"
                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " token) %)
                    request #(select-keys % [:id :revision])
                    mirror! #(post "/file-mirror" token %)]
                (is (= 2 (count (permissions))))
                (doseq [permission (permissions)]
                  (let [[headers body] (account! {:action :connect :id (:id permission)})
                        cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                        state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
                    (is (str/includes? (first (#'server/proxy-request port (str "/connections/callback?code=ok&state=" state)
                                                (str "Cookie: " cookie) nil)) "/connections/connected"))))
                (let [[east shared west :as offers] (selections)
                      snapshots (mapv (comp mirror! request) offers)
                      reads (mapv (fn [item result]
                                    (assoc (request item) :head (:head result) :file (get-in result [:files 0 :id])))
                                  offers snapshots)
                      remove! (fn [address]
                                (let [grant (some #(when (= address (:address %)) %) (permissions))]
                                  (edn/read-string (second (account! (assoc (request grant) :action :remove))))))]
                  (is (= ["east/east" "east/shared" "west/shared"] (mapv :label offers)))
                  (is (= (:revision east) (:revision shared)))
                  (is (not= (:revision shared) (:revision west)))
                  (is (= 3 (count (set (keep :head snapshots)))))
                  (is (= ["eas" "sha" "sha"] (mapv (comp :text mirror!) reads)))
                  (is (:error (mirror! (assoc (last reads) :head (:head (second reads))))))
                  (is (:changed (remove! (address "east"))))
                  (is (= [west] (selections)))
                  (is (every? :error (map mirror! (take 2 reads))))
                  (is (= "sha" (:text (mirror! (last reads))))))))
            {:origin "https://desk.invalid" :authority "desk.invalid"
             :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
             :organization-id (random-uuid) :review-setup (#'server/paired (atom :id))
             :mirror-setup (fn [conn] [(mapping conn "east" "east") (mapping conn "east" "shared")
                                       (mapping conn "west" "shared")])
             :account-setup (fn [conn]
                              (mapv (fn [id] (#'connection/account-offer
                                               (assoc (dissoc (account conn id) :provider)
                                                      :permission :drive-read :client-id id :client-secret "fixture")))
                                    ["east" "west"]))}))))))

(deftest personal-file-selection-is-opt-in
  (let [client {:person (str (random-uuid)) :permission :drive-read
                :client-id "client" :client-secret "private"}
        address "ada@example.invalid"
        fixed (assoc client :address address)
        offer #'connection/configured-offer
        host (offer fixed)
        picker (offer (assoc fixed :self-service true))
        template (offer (assoc client :self-service true))]
    (is (not (:picker? host)))
    (is (:picker? picker))
    (is (not (:for-address picker)))
    (is (not= (:binding host) (:binding picker)))
    (is (= (:binding picker) (:binding ((:for-address template) address))))
    (doseq [invalid [client (assoc client :self-service true :permission :mail-read)
                     (assoc fixed :self-service "true")
                     (assoc (dissoc client :client-secret) :self-service true)]]
      (is (thrown? Exception (offer invalid))))))

(deftest choose-private-mirrors-without-host-mappings
  (with-provider "drive"
    (fn [_ _ _ _]
      (let [review (atom :id)
            address #(str % "@example.invalid")
            login #(:token (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            settings #(get-in (%1 "/observe" %2 {}) [:settings :personal])
            target #(select-keys % [:id :revision])
            saved (atom nil)
            snapshot private/snapshot
            fail-write? (atom false)]
        (with-redefs [private/snapshot
                      (fn [& args]
                        (update (apply snapshot args) :write!
                                (fn [write!]
                                  (fn [value]
                                    (when @fail-write? (throw (java.io.IOException. "Cannot stage snapshot")))
                                    (write! value)))))
                      connection/exchange!
                      (fn [{:keys [code refresh_token]}]
                        (cond-> {:access_token (or code refresh_token) :expires_in 3600 :token_type "Bearer"
                                 :scope "openid email https://www.googleapis.com/auth/drive.readonly"}
                          code (assoc :refresh_token code)))
                      google/gmail-token-reader
                      (fn [id] (fn [_ _ _] (json/write-value-as-bytes
                                             {:email_verified true :email (address id) :sub id})))
                      google/workspace-check! (fn [_ permission] (is (= :drive-read permission)))]
          (#'server/with-server
            (fn [post port]
              (let [ada (login post)
                    accounts #(:external-accounts (settings post ada))
                    template (first (accounts))
                    account! #(#'server/proxy-request port "/connections"
                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada) %)
                    add! (fn [email code]
                           (let [[headers body] (account! {:action :connect :id (:id template) :address email})
                                 cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                                 state (second (re-find #"[?&]state=([^&]+)" (or (:url (edn/read-string body)) "")))]
                             (if cookie
                               (str/includes? (first (#'server/proxy-request port
                                                       (str "/connections/callback?code=" code "&state=" state)
                                                       (str "Cookie: " cookie) nil)) "/connections/connected")
                               (:error (edn/read-string body)))))
                    account #(some (fn [a] (when (= (address %) (:address a)) (target a))) (accounts))
                    browse #(post "/file-mirror" ada (merge %1 {:action :browse} %2))]
                (is (:add? template))
                (is (= :denied (add! "invalid" "fixture")))
                (reset! review (constantly ""))
                (is (= :declined (add! (address "fixture") "fixture")))
                (reset! review :id)
                (is (false? (add! (address "fixture") "east")))
                (is (= [template] (accounts)))
                (is (true? (add! (address "fixture") "fixture")))
                (is (:revision (account "fixture")))
                (is (= :denied (add! (address "fixture") "fixture")))
                (let [{:keys [exit err]} (shell/sh "node" "test/workspace/picker.cjs" (str port))]
                  (is (zero? exit) err))
                (let [plans (first (:file-mirrors (settings post ada)))
                      before (account "fixture")]
                  (reset! fail-write? true)
                  (is (:error (post "/file-mirror" ada (assoc (target plans) :action :forget))))
                  (reset! fail-write? false)
                  (is (= before (account "fixture")))
                  (is (true? (add! (address "east") "east")))
                  (is (= before (account "fixture")))
                  (is (= [plans] (:file-mirrors (settings post ada)))))
                (let [east (account "east")
                      first-page (browse east {})
                      more {:page (:page first-page) :step :more}
                      next-page (browse east more)
                      folder (browse east {:page (:page next-page) :step 0})
                      mirror #(post "/file-mirror" ada %)
                      save (assoc east :action :save :page (:page folder) :label "Freight")
                      mirrors #(:file-mirrors (settings post ada))]
                  (is (= ["My Drive"] (:folders first-page)))
                  (is (not (str/includes? (pr-str first-page) "opaque-page")))
                  (is (:error (browse (account "fixture") more)))
                  (is (:error (browse east {:selection {:my-drive true}})))
                  (is (= ["Logistics"] (:folders next-page)))
                  (is (= ["Logistics"] (:path folder)))
                  (is (:error (mirror (assoc save :label " "))))
                  (is (:error (mirror (assoc save :selection {:my-drive true}))))
                  (is (:changed (mirror save)))
                  (is (:error (mirror save)))
                  (is (= #{"Quarterly plans" "Freight"} (set (map :label (mirrors)))))
                  (is (not (re-find #"opaque-page|:credential|:subject|:client-secret" (pr-str (settings post ada)))))
                  (reset! saved (mirrors)))))
            {:origin "https://desk.invalid" :authority "desk.invalid"
             :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
             :organization-id (random-uuid) :review-setup (#'server/paired review)
             :account-setup (fn [conn] [(#'connection/configured-offer
                                          {:person (str (:id (org/account @conn "ada@example.invalid")))
                                           :permission :drive-read :self-service true
                                           :client-id "client" :client-secret "private"})])
             :again
             (fn [post port]
               (let [ada (login post)
                     mirrors #(:file-mirrors (settings post ada))
                     accounts #(:external-accounts (settings post ada))
                     east (target (some #(when (= (address "east") (:address %)) %) (accounts)))
                     plans (target (some #(when (= "Quarterly plans" (:label %)) %) (mirrors)))
                     mirror #(post "/file-mirror" ada %)
                     page (mirror (assoc east :action :browse))]
                 (is (= (set @saved) (set (mirrors))))
                 (is (:page page))
                 (is (:changed (mirror (assoc plans :action :forget))))
                 (is (:error (mirror plans)))
                 (is (= ["Freight"] (mapv :label (mirrors))))
                 (is (:changed (edn/read-string
                                 (second (#'server/proxy-request port "/connections"
                                           (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada)
                                           (assoc east :action :remove))))))
                 (is (:error (mirror (assoc east :action :browse :page (:page page) :step :more))))
                 (is (nil? (mirrors)))
                 (is (= 2 (count (accounts))))))}))))))
