(ns is.simm.desktop.workspace-google-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [is.simm.desktop.connector-http :as http]
            [is.simm.desktop.dropbox-connection :as dropbox-connection]
            [is.simm.desktop.google-connection :as connection]
            [is.simm.desktop.organization :as org]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.drive-import :as drive]
            [is.simm.desktop.files :as files]
            [geschichte.repo :as repo]
            [replikativ.metrics :as metrics]
            [is.simm.desktop.mirror-store :as mirror]
            [is.simm.desktop.file-mirror :as file-mirror]
            [is.simm.desktop.mirror-sync :as mirror-sync]
            [is.simm.desktop.ui.feedback :as feedback]
            [is.simm.desktop.dropbox-mirror :as dropbox]
            [is.simm.desktop.graph-mirror :as graph]
            [is.simm.desktop.graph-connection :as graph-connection]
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

(deftest calendar-read-consent
  (let [client (connection/client {:permission :calendar-read :client-id "calendar" :client-secret "test"})
        template ((:for-person client) (str (random-uuid)))
        offer ((:for-address template) "me@example.invalid")]
    (is (= ["openid" "email" "https://www.googleapis.com/auth/calendar.events.readonly"
            "https://www.googleapis.com/auth/calendar.calendarlist.readonly"]
           (second (:binding offer))))
    (is (:calendar-list? offer))))

(deftest team-calendar-follows-changes
  (with-provider "calendar"
    (fn [fetch advance! id _]
      (let [selection {:calendar id :titles? true :room-calls? true}
            room (str (random-uuid))
            day "2026-04-02"
            now (:from (period/coordinates {:date day}))
            ;; Keep the fixture's event range fixed. Delivery checks how
            ;; recently the response arrived against the real server clock.
            refresh #(assoc (google-calendar/observe fetch selection now)
                            :observed (System/currentTimeMillis))
            snapshot (atom (refresh))]
        (is (= [{:calendar id :name "Team"}] (google-calendar/calendars fetch)))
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
              ;; The other room has native activity without a team calendar.
              (is (:receipt (post "/command" token {:op :post :room home :command (str (random-uuid))
                                                    :text "Prepare the weekly review"})))
              (let [today (:date (period/coordinates {}))
                    check (:from (period/coordinates {:date today}))]
                (with-redefs [period/journal-view (fn [_ _ {:keys [date level]}]
                                                   (when (and (= today date) (= "week" level))
                                                     {:revision "fixture" :children [{:date today :path "today.md"}]}))
                              period/planned (fn [{:keys [from until]} _]
                                               (when (<= from check (dec until))
                                                 [{:id "review" :time check :label "Weekly review"}]))]
                  (let [{:keys [exit err]} (shell/sh "node" "test/workspace/calendar.cjs" (str port) day room home)]
                    (is (zero? exit) err))))
              (advance!)
              (reset! snapshot (refresh))
              (let [events (:events (view))]
                (is (= ["Rescheduled"] (mapv :title events)))
                (is (= (:id meeting) (:id (first events))))
                (is (< (:from meeting) (:from (first events))))
                (is (false? (:room-call? (first events)))))))
          {:room-events (fn [requested interval]
                          (when (= room requested)
                            (let [at (System/currentTimeMillis)]
                              (calendar/named-schedule room
                                [["Team schedule" (calendar/project @snapshot interval at)]
                                 ["On call" (calendar/project (assoc @snapshot :events []) interval at)]]))))})))))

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

(defn- choose! [mirror! account steps label]
  (let [target (select-keys account [:id :revision])
        browse #(mirror! (merge target {:action :browse} %))
        selected (reduce (fn [view step] (browse {:page (:page view) :step step}))
                         (browse {}) steps)]
    (mirror! (assoc target :action :save :label label :page (:page selected)))))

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
                (let [[headers body] (account! {:action :connect :id (:id (item)) :address address})
                      cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                      state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
                  (is (str/includes? (first (#'server/proxy-request port (str "/connections/callback/google?code=ok&state=" state)
                                              (str "Cookie: " cookie) nil)) "/connections/connected")))
                (is (:changed (choose! #(post "/file-mirror" ada %) (item) [0] "Plans")))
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
            {:origin "https://desk.invalid" :authority "desk.invalid" :test-host host
             :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
             :organization-id (random-uuid) :review-setup (#'server/paired review)
             :import-setup (fn [conn] [{:connection (account conn) :selection {:folders ["team"]}
                                        :label "Operations" :memory memory}])
             :account-setup (fn [conn] [(#'connection/configured-offer
                                          {:person (actor conn) :permission :drive-read
                                           :client-id "example" :client-secret "private"})])}))))))

(defn- mirror-host [root]
  {:fence (Object.) :organization-id (random-uuid) :private-root root
   :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")})

(deftest mirror-admission-counts-attempts-once
  (let [root (.toFile (Files/createTempDirectory "admission" (make-array FileAttribute 0)))
        item {:id "mine" :revision "grant" :target {:person "owner"}}
        service (file-mirror/service (assoc (mirror-host root) :external-accounts
                                            {:picker true :selections (constantly [item])}))
        refresh #((:change! service) % (constantly true) (select-keys item [:id :revision]))
        attempts #(get-in (metrics/snapshot) [:simmis_connector_operations_total :series
                                               {:stage :mirror-refresh :outcome %}] 0)
        busy (attempts :busy)
        denied (attempts :denied)]
    (try
      (is (= {:error :busy} ((:exclusive! service) "mine" #(refresh "owner"))))
      (is (= {:error :denied} (refresh "other")))
      (is (= (inc busy) (attempts :busy)))
      (is (= (inc denied) (attempts :denied)))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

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

(defn- surrogate [port provider downloads]
  (let [headers {"Authorization" "Bearer fixture"}
        decode #(json/read-value % json/keyword-keys-object-mapper)
        page (fn [{:keys [status data]}] (assoc (decode data) :status status))
        get! (fn [url]
               (let [prefix "https://graph.microsoft.com"]
                 (assert (str/starts-with? url (str prefix "/v1.0/")))
                 (local-http port "GET" (subs url (count prefix)) headers nil 2097152)))]
    (case provider
      "graph"
      (graph/transport (comp page get!)
               (fn [url limit]
                 (swap! downloads inc)
                 (let [{:keys [location]} (get! url)]
                   (is (= "https://fixture.sharepoint.com/private/plan" location))
                   (:data (local-http port "GET" "/private/plan" {} nil limit)))))
      "dropbox"
      (dropbox/transport
               (fn [path body] (page (local-http port "POST" path headers body 2097152)))
               (fn [path arg limit]
                 (swap! downloads inc)
                 (let [{:keys [result data]} (local-http port "POST" path
                                                        (assoc headers "Dropbox-API-Arg" (json/write-value-as-string arg))
                                                        nil limit)]
                   {:metadata (decode result) :data data}))))))

(deftest file-services-follow-the-same-private-history
  (doseq [[provider selection] [["graph" {:drive "personal"}] ["graph" {:drive "library"}]
                                ["dropbox" {:root true}]]]
    (with-provider provider
      (fn [_ advance! port root]
        (let [host (mirror-host root)
              downloads (atom 0)
              scan (partial (:mirror! (surrogate port provider downloads)) selection)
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
      (let [address #(str % "@example.invalid")]
        (with-redefs [connection/exchange!
                      (fn [{:keys [code refresh_token]}]
                        (cond-> {:access_token (or code refresh_token) :expires_in 3600 :token_type "Bearer"
                                 :scope "openid email https://www.googleapis.com/auth/drive.readonly"}
                          code (assoc :refresh_token code)))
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
                (is (= 1 (count (permissions))))
                (doseq [account ["east" "west"]]
                  (let [template (first (filter :add? (permissions)))
                        [headers body] (account! {:action :connect :id (:id template) :address (address account)})
                        cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                        state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
                    (is (str/includes? (first (#'server/proxy-request port (str "/connections/callback/google?code=" account "&state=" state)
                                                (str "Cookie: " cookie) nil)) "/connections/connected"))))
                (doseq [[account steps drive] [["east" [1] "east"] ["east" [:more 0] "shared"]
                                               ["west" [:more 0] "shared"]]]
                  (let [grant (some #(when (= (address account) (:address %)) %) (permissions))]
                    (is (:changed (choose! mirror! grant steps (str account "/" drive))))))
                (let [[east shared west :as offers] (sort-by :label (selections))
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
             :account-setup (fn [conn] [(#'connection/configured-offer
                                          {:person (str (:id (org/account @conn "ada@example.invalid")))
                                           :permission :drive-read :client-id "client" :client-secret "fixture"})])}))))))

(deftest drive-accounts-are-selected-in-settings
  (let [client {:person (str (random-uuid)) :permission :drive-read
                :client-id "client" :client-secret "private"}
        offer #'connection/configured-offer
        template (offer client)]
    (is (:picker? ((:for-address template) "ada@example.invalid")))
    (doseq [invalid [(assoc client :address "ada@example.invalid")
                     (assoc client :permission :mail-read)
                     (assoc client :self-service true)
                     (dissoc client :client-secret)]]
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
                                                       (str "/connections/callback/google?code=" code "&state=" state)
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
                  (is (= ["My Drive" "East"] (:folders first-page)))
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
                                           :permission :drive-read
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

(defn- fixture-account [person provider source]
  ;; Only the sign-in is simulated in-process. Discovery, inventory and
  ;; downloads all go to the local HTTP service.
  (let [offer {:person person :provider (keyword provider) :label provider
               :permission :drive-read :description "Read files"}]
    (assoc offer :for-address
           (fn [address]
             (assoc offer :address address :picker? true :binding [provider address]
                    :begin (fn [_ state] {:url (str "https://fixture.invalid/?state=" state)})
                    :callback-state #(second (re-find #"state=([a-f0-9-]+)" %))
                    :complete! (fn [_ _ _ _ _] {:subject address :credential "fixture"})
                    :open! (fn [_ _] {:subject address :transport source}))))))

(deftest folder-pickers-follow-provider-identities
  (doseq [[provider steps expected] [["graph" [:more 0 0] ["Operations" "Notes"]]
                                     ["dropbox" [0 :more 0] ["Dropbox" "Notes"]]]]
    (with-provider provider
      (fn [_ advance! service-port _]
        (let [downloads (atom 0)
              source (surrogate service-port provider downloads)]
          (#'server/with-server
            (fn [post port]
              (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                    settings #(get-in (post "/observe" token {}) [:settings :personal])
                    account #(first (:external-accounts (settings)))
                    mirror! #(post "/file-mirror" token %)
                    [headers body] (#'server/proxy-request port "/connections"
                                     (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " token)
                                     {:action :connect :id (:id (account)) :address "ada@example.invalid"})
                    cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                    state (second (re-find #"state=([a-f0-9-]+)" (:url (edn/read-string body))))]
                (is (str/includes? (first (#'server/proxy-request port (str "/connections/callback/" provider "?state=" state)
                                            (str "Cookie: " cookie) nil)) "/connections/connected"))
                (let [target (select-keys (account) [:id :revision])
                      browse #(mirror! (merge target {:action :browse} %))
                      pages (reductions (fn [page step] (browse {:page (:page page) :step step}))
                                        (browse {}) steps)
                      selected (last pages)]
                  (is (= expected (:path selected)))
                  (is (empty? (:folders selected)))
                  (is (= ["Notes"] (:folders (last (butlast pages)))))
                  (is (not (re-find #"plan.txt|Mounted|id:folder|skiptoken|graph.microsoft.com" (pr-str pages))))
                  (is (:changed (mirror! (assoc target :action :save :label "Plans" :page (:page selected)))))
                  (is (zero? @downloads)))
                (let [item (first (:file-mirrors (settings)))
                      target (select-keys item [:id :revision])
                      refresh #(mirror! target)
                      open #(mirror! (assoc target :head (:head %) :file (get-in % [:files 0 :id])))
                      start (refresh)]
                  (is (= "one" (:text (open start))))
                  (is (= ["Notes"] (get-in start [:files 0 :folders])))
                  (let [draft (assoc target :action :propose :head (:head start)
                                     :file (get-in start [:files 0 :id]) :text "A different plan")
                        approve #(assoc target :action :export-proposal :change-id (:change-id %))]
                    (is (:error (mirror! (assoc draft :text "one"))))
                    (is (:error (mirror! (assoc draft :text (.repeat "x" 8193)))))
                    (let [plan (mirror! draft)
                          request (approve plan)]
                      (is (= "one" (get-in plan [:proposal :before])))
                      (is (< 0 (- (get-in plan [:proposal :valid-until]) (System/currentTimeMillis)) 60001))
                      (when (= "graph" provider) (is (string? (get-in plan [:proposal :location :drive]))))
                      (is (:error (mirror! (assoc request :text "altered"))))
                      (let [result (mirror! request)
                            document (some-> (:exported result) (json/read-value json/keyword-keys-object-mapper))]
                        (is (= "A different plan" (:after document)))
                        (is (= ["Notes" "plan.txt"] (:path document)))
                        (is (nil? (:before document)))
                        (is (:error (mirror! request)))))
                    (let [request (approve (mirror! draft))]
                      (advance!)
                      (is (:error (mirror! request)))))
                  (is (:error (open start)))
                  (let [renamed (refresh)]
                    (is (not= (:head start) (:head renamed)))
                    (is (= ["Archive"] (get-in renamed [:files 0 :folders])))
                    (is (= 1 @downloads)))
                  (advance!)
                  (let [edited (refresh)]
                    (is (= "two" (:text (open edited))))
                    (is (= 2 @downloads))
                    (advance!)
                    (is (:error (refresh)))
                    (is (:error (open edited)))
                    (is (:changed (mirror! (assoc target :action :forget))))
                    (is (nil? (:file-mirrors (settings))))))))
            {:origin "https://desk.invalid" :authority "desk.invalid"
             :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
             :organization-id (random-uuid) :review-setup (#'server/paired (atom :id))
             :account-setup (fn [conn]
                              [(fixture-account (str (:id (org/account @conn "ada@example.invalid")))
                                                provider source)])}))))))

(deftest folder-inventories-reject-unrelated-results
  (let [root {:status 200 :id "team" :name "Team" :folder {} :parentReference {:driveId "library"}}
        child {:id "plan" :name "plan" :file {} :size 4 :eTag "1"
               :parentReference {:id "team" :driveId "library"}}
        response (atom {:status 200 :value [child]})
        request #(if (str/ends-with? % "/children") @response root)
        source (graph/transport request nil)
        scan #((:mirror! source) {:drive "library" :folder "team"} nil)
        plan (scan)]
    (let [url "https://graph.microsoft.com/v1.0/drives/library/items/team/children"
          more (str url "?page=2")
          last-page (atom [])
          list! (fn [path]
                  (cond
                    (= path url) {:status 200 :value [child] (keyword "@odata.nextLink") more}
                    (= path more) {:status 200 :value @last-page}
                    :else (assoc-in root [:folder :childCount] 2)))
          reader (:mirror! (graph/transport list! nil))
          read! #(reader {:drive "library" :folder "team"} nil)]
      (is (thrown? Exception (read!)) "A stable but truncated listing cannot replace the head")
      (reset! last-page [(assoc child :id "remote" :remoteItem {})])
      (is (= 2 (count (:rows (read!)))) "Count skipped children on later pages"))
    (reset! response {:status 200 :value []})
    (is (thrown? Exception ((:finish! plan))))
    (doseq [page [{:status 403 :value []}
                  {:status 200 :value [(assoc-in child [:parentReference :id] "elsewhere")]}
                  {:status 200 :value [(assoc-in child [:parentReference :driveId] "personal")]}
                  {:status 200 :value [child child]}
                  {:status 200 :value [] (keyword "@odata.nextLink") "https://elsewhere.invalid"}]]
      (reset! response page)
      (is (thrown? Exception (scan)))))
  (let [root {:status 200 :id "id:team" (keyword ".tag") "folder"
              :path_lower "/work/team" :path_display "/Work/Team"}
        child {:id "id:plan" :name "plan" (keyword ".tag") "file" :rev "1" :size 4
               :is_downloadable true :path_lower "/work/team/plan" :path_display "/Work/Team/plan"}
        result (atom child)
        request (fn [path _]
                  (if (= path "/2/files/get_metadata") root
                    {:status 200 :cursor "leaf" :has_more false :entries [@result]}))
        source (dropbox/transport request nil)
        scan #((:mirror! source) {:folder "id:team"} nil)
        plan (scan)]
    (let [wrong-parent (fn [path _]
                         (if (= path "/2/files/get_metadata") root
                           {:status 200 :has_more false
                            :entries [{(keyword ".tag") "folder" :id "id:reports" :name "Reports"
                                       :path_lower "/other/reports" :path_display "/Other/Reports"}]}))
          browse! (:browse! (dropbox/transport wrong-parent nil))]
      (is (thrown? Exception (browse! {:folder "id:team"} "next"))))
    (is (= ["Team"] (get-in plan [:rows 0 :folders])))
    (is (not (str/includes? (pr-str ((:finish! plan))) "/work")))
    (reset! result (assoc child :rev "2"))
    (is (thrown? Exception ((:finish! plan))))
    (let [pages (fn [path _]
                  (case path
                    "/2/files/get_metadata" root
                    "/2/files/list_folder" {:status 200 :cursor "next" :has_more true :entries [child]}
                    "/2/files/list_folder/continue"
                    {:status 200 :cursor "done" :has_more false
                     :entries [{(keyword ".tag") "deleted" :path_lower "/work"}]}))]
      (is (thrown? Exception ((:mirror! (dropbox/transport pages nil)) {:folder "id:team"} nil))))
    (reset! result (assoc child :path_lower "/work/team2/plan"))
    (is (thrown? Exception (scan)))))

(deftest instance-connectors-isolate-people
  (with-provider "windows"
    (fn [_ _ _ _]
      (let [config {:permission :drive-read :client-id "client" :client-secret "private"}
            renewed (atom [])
            fail (atom nil)
            snapshot private/snapshot
            login #(:token (% "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
            settings #(get-in (%1 "/observe" %2 {}) [:settings :personal])
            target #(select-keys % [:id :revision])
            first-account #(first (:external-accounts (settings %1 %2)))]
        (with-redefs [private/snapshot
                      (fn [& args]
                        (update (apply snapshot args) :write!
                                (fn [write!]
                                  (fn [value]
                                    (when (= :before @fail) (throw (java.io.IOException. "before")))
                                    (write! value)
                                    (when (= :after @fail) (throw (java.io.IOException. "after")))))))
                      connection/exchange!
                      (fn [{:keys [code refresh_token]}]
                        (swap! renewed conj (or code refresh_token))
                        (cond-> {:access_token "fixture" :expires_in 3600 :token_type "Bearer"
                                 :scope "openid email https://www.googleapis.com/auth/drive.readonly"}
                          code (assoc :refresh_token "start")
                          (= refresh_token "start") (assoc :refresh_token "replacement")))
                      google/gmail-token-reader
                      (fn [_] (fn [_ _ _] (json/write-value-as-bytes
                                           {:email_verified true :email "fixture@example.invalid" :sub "fixture"})))
                      google/workspace-check! (fn [_ _])]
          (#'server/with-server
            (fn [post port]
              (let [ada (login post)
                    invite (post "/command" ada {:op :add-person :command (str (random-uuid))
                                                 :role "admin" :name "Eve" :email "other@example.invalid"})
                    eve (:token (post "/join" nil {:invitation (:invitation invite) :password "second admin"}))
                    connect (fn [token template password]
                              (#'server/proxy-request port "/connections"
                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " token)
                                {:id (:id template) :address "fixture@example.invalid"
                                 :action :connect :confirm password}))
                    template (first-account post ada)
                    other (first-account post eve)]
                (is (:password? template))
                (is (:password? other))
                (is (not= (:id template) (:id other)))
                (is (= :denied (:error (edn/read-string (second (connect eve template "second admin"))))))
                (is (= :login (:error (edn/read-string (second (connect ada template "wrong"))))))
                (is (empty? @renewed))
                (let [[headers body] (connect ada template "correct horse")
                      cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                      state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
                  (is (str/includes? (first (#'server/proxy-request port (str "/connections/callback/dropbox?code=ok&state=" state)
                                              (str "Cookie: " cookie) nil)) "/connections/failed"))
                  (is (empty? @renewed))
                  (is (str/includes? (first (#'server/proxy-request port (str "/connections/callback/google?code=ok&state=" state)
                                              (str "Cookie: " cookie) nil)) "/connections/connected")))
                (let [before (first-account post ada)
                      request (assoc (target before) :action :browse)]
                  (doseq [phase [:before :after]]
                    (reset! fail phase)
                    (is (:error (post "/file-mirror" ada request)))
                    (is (= before (first-account post ada))))
                  (reset! fail nil)
                  (is (:page (post "/file-mirror" ada request)))
                  (is (= ["ok" "start" "start" "replacement"] @renewed)))
                (is (:receipt (post "/command" ada {:op :create-room :title "Operations"
                                                     :command (str (random-uuid))})))
                (let [{:keys [exit err]} (shell/sh "node" "test/workspace/picker.cjs" (str port) "hosted")]
                  (is (zero? exit) err))
                (let [mirror (first (:file-mirrors (settings post ada)))
                      request (target mirror)]
                  (is (:password? mirror))
                  (is (= :login (:error (post "/file-mirror" ada request))))
                  (is (= :login (:error (post "/file-mirror" ada (assoc request :confirm "wrong")))))
                  (is (= :denied (:error (post "/file-mirror" eve (assoc request :confirm "second admin")))))
                  (is (nil? (:file-mirrors (settings post eve))))
                  (is (= [other] (:external-accounts (settings post eve))))
                  (is (not (re-find #"correct horse|client-secret|:credential" (pr-str (settings post ada))))))))
            {:origin "https://desk.invalid" :authority "desk.invalid"
             :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
             :organization-id (random-uuid)
             :account-setup (fn [_] [(connection/client config)])
             :again (fn [post _]
                      (let [ada (login post)]
                        (is (:revision (first-account post ada)))
                        (is (:page (post "/file-mirror" ada (assoc (target (first-account post ada)) :action :browse))))
                        (is (= "replacement" (last @renewed)))
                        (is (= ["Quarterly plans"] (mapv :label (:file-mirrors (settings post ada)))))))}))))))

(defn- local-provider [port hosts]
  (fn [^java.net.URI uri]
    (when-not (hosts (.getHost uri)) (throw (ex-info "Unexpected endpoint" {})))
    (.openConnection (.toURL (java.net.URI. (str "http://127.0.0.1:" port (.getRawPath uri)
                                               (when-let [q (.getRawQuery uri)] (str "?" q))))))))

(defn- signed-in-source [client]
  (let [offer ((:for-person client) (str (random-uuid)))
        entry ((:for-address offer) "ada@example.invalid")
        redirect (str "https://desk.invalid/connections/callback/" (name (:provider entry)))
        {:keys [url challenge]} ((:begin entry) redirect "test-state")
        valid? (constantly true)
        finish #((:complete! entry) redirect "test-state" challenge % valid?)]
    (is (not (str/includes? url "fixture-secret")))
    (let [uri (java.net.URI. url)
          params (http/parameters (.getRawQuery uri))]
      (is (= "S256" (params "code_challenge_method")))
      (is (= (http/challenge challenge) (params "code_challenge")))
      (is (= redirect (params "redirect_uri")))
      (is (= "test-state" (params "state")))
      (when (= :google (:provider client))
        (is (= "accounts.google.com" (.getHost uri)))
        (is (= "offline" (params "access_type")))
        (is (= #{"openid" "email" "https://www.googleapis.com/auth/drive.readonly"}
               (set (str/split (params "scope") #" "))))))
    (is (thrown? Exception (finish "code=test&state=other")))
    (let [{:keys [subject credential]} (finish "code=test&state=test-state")
          result ((:open! entry) credential valid?)]
      (is (seq credential))
      (is (= subject (:subject result)))
      (when (= :microsoft (:provider client))
        (is (= "rotated" (:credential result))))
      (is (:retired? ((:open! entry) "revoked" valid?)))
      (:transport result))))

(deftest dropbox-oauth-through-local-service
  (with-provider "dropbox"
    (fn [_ advance! port root]
      (with-redefs [http/connect (local-provider port #{"api.dropboxapi.com" "content.dropboxapi.com"})]
        (let [client (dropbox-connection/client {:permission :drive-read :client-id "test"
                                                  :client-secret "fixture-secret"})
              source (signed-in-source client)
              browse (:browse! source)
              folder (get-in (browse {:root true} "folders") [:choices 0 :selection])
              scan (partial (:mirror! source) folder)
              host (mirror-host root)
              live (constantly true)
              start (mirror/refresh! host :test scan live)
              read! #(mirror/preview host :test scan live (:head start) "id:plan")]
          (is (= {:folder "id:folder"} folder))
          (is (= "one" (:text (read!))))
          (advance!)
          (is (thrown? Exception (read!))))))))

(deftest dropbox-rechecks-identity-permission-and-sharing
  (let [client (dropbox-connection/client {:permission :drive-read :client-id "test" :client-secret "secret"})
        entry ((:for-address ((:for-person client) "person")) "ada@example.invalid")
        reply {:access_token "access" :scope "account_info.read files.metadata.read files.content.read"
               :account_id "dbid:ada" :token_type "bearer" :expires_in 3600}
        verify (fn [token email]
                 (with-redefs [http/exchange! (fn [& _] token)
                               http/request! (fn [& _]
                                               {:status 200 :body (json/write-value-as-bytes
                                                                   {:email_verified true :email email :account_id "dbid:ada"})})]
                   ((:open! entry) "credential" (constantly true))))]
    (let [live (atom true)]
      (with-redefs [http/exchange! (fn [& _] (reset! live false) (assoc reply :scope "account_info.read"))
                    http/request! (fn [& _] (is false "No account lookup after sign-out"))]
        (is (:retired? ((:open! entry) "credential" #(deref live))))))
    (is (:retired? (verify reply "wrong@example.invalid")))
    (is (:retired? (verify (assoc reply :account_id "dbid:other") "ada@example.invalid")))
    (is (:retired? (verify (update reply :scope str " files.content.write") "ada@example.invalid"))))
  (let [folder {:id "id:team" (keyword ".tag") "folder" :name "Team"
                :path_lower "/team" :path_display "/Team" :sharing_info {:shared_folder_id "1"}}
        request (fn [path _]
                  (if (= path "/2/files/get_metadata") (assoc folder :status 200)
                    {:status 200 :entries [folder] :has_more false}))
        source (dropbox/transport request nil)]
    (is (empty? (:choices ((:browse! source) {:root true} nil))))
    (is (thrown? Exception ((:mirror! source) {:folder "id:team"} nil))))
  (let [visible (atom true)
        file {(keyword ".tag") "file" :id "id:plan" :name "plan" :path_lower "/plan"
              :path_display "/plan" :rev "1" :size 3 :is_downloadable true}
        request (fn [_ {:keys [cursor]}]
                  {:entries (if (or cursor (not @visible)) [] [file]) :cursor "quiet" :has_more false :status 200})
        scan (partial (:mirror! (dropbox/transport request nil)) {:root true})
        first-read (scan nil)
        checkpoint ((:finish! first-read))]
    (is (= "id:plan" (get-in first-read [:rows 0 :id])))
    (reset! visible false)
    (is (thrown? Exception ((:finish! first-read))))
    (is (empty? (:rows (scan checkpoint))))))

(deftest onedrive-through-local-service
  (with-provider "graph"
    (fn [_ advance! port root]
      (with-redefs [http/connect (local-provider port #{"login.microsoftonline.com" "graph.microsoft.com"
                                                       "fixture.sharepoint.com"})]
        (let [config {:tenant "consumers" :permission :drive-read :client-id "test" :client-secret "fixture-secret"}
              source (signed-in-source (graph-connection/client config))
              drive (get-in ((:browse! source) nil nil) [:choices 0 :selection])
              scan (partial (:mirror! source) drive)
              host (mirror-host root)
              live (constantly true)
              start (mirror/refresh! host :test scan live)]
          (is (= {:drive "personal"} drive))
          (is (= "one" (:text (mirror/preview host :test scan live (:head start) "plan"))))
          (advance!)
          (is (thrown? Exception (mirror/preview host :test scan live (:head start) "plan")))
          (is (thrown? Exception (graph-connection/client (assoc config :tenant "common")))))))))

(deftest graph-downloads-follow-one-private-link
  (let [link (atom "https://test.files.1drv.com/plan")
        fetch (fn [_ _] {:status 302 :location @link})
        calls (atom [])
        read! #(#'graph-connection/content! fetch (constantly true) "content" 3)]
    (with-redefs [http/request! (fn [method url headers body limit]
                                  (swap! calls conj [method url headers body limit])
                                  {:status 200 :body "one"})]
      (is (= "one" (read!)))
      (is (= [["GET" @link {} nil 3]] @calls))
      (doseq [target ["https://notsharepoint.com/plan" "https://files.1drv.com.invalid/" "https://invalid/"]]
        (reset! link target)
        (is (thrown? Exception (read!))))
      (is (= 1 (count @calls))))))

(deftest graph-identity-after-sign-out
  (let [tenant "11111111-1111-1111-1111-111111111111"
        client (graph-connection/client {:tenant tenant :permission :drive-read :client-id "test"
                                         :client-secret "secret"})
        entry ((:for-address ((:for-person client) "person")) "ada@example.invalid")
        live (atom true)
        profile {:id "ada" :mail "ada@example.invalid" :userType "Member"
                 :proxyAddresses ["SMTP:ada@example.invalid"]}
        renew (fn [account]
                (reset! live true)
                (with-redefs [http/exchange! (fn [& _] {:access_token "access" :refresh_token "new"
                                                        :token_type "Bearer" :expires_in 3600 :scope "User.Read Files.Read"})
                              http/request! (fn [& _] (reset! live false)
                                              {:status 200 :body (json/write-value-as-bytes account)})]
                  ((:open! entry) "old" #(deref live))))]
    (is (= "new" (:credential (renew profile))))
    (is (:retired? (renew (assoc profile :userType "Guest"))))
    (is (:retired? (renew (assoc profile :mail "other@example.invalid"))))
    (is (:retired? (renew (assoc profile :proxyAddresses ["smtp:ada@example.invalid"]))))))

(deftest graph-quiet-delta-needs-current-item
  (let [drive "personal"
        root {:id "root" :name "root" :folder {} :root {}}
        node (fn [id parent] {:id id :name id :parentReference {:driveId drive :id parent}})
        file (assoc (node "plan" "root") :file {} :size 3 :eTag "1")
        notebook (assoc (node "notebook" "root") :package {:type "oneNote"})
        inside (assoc (node "inside" "notebook") :file {} :size 3 :eTag "1")
        metadata (atom file)
        request (fn [url]
                  (if (str/ends-with? url "/items/plan")
                    (assoc @metadata :status (if @metadata 200 403))
                    {:status 200 :value [root file notebook inside]
                     (keyword "@odata.deltaLink") "https://graph.microsoft.com/v1.0/drives/personal/root/delta?token=v1"}))
        download (fn [_ _] (swap! metadata assoc :eTag "2") (.getBytes "two" "UTF-8"))
        plan ((:mirror! (graph/transport request download)) {:drive drive} nil)
        rows (into {} (map (juxt :id identity) (:rows plan)))
        row (rows "plan")]
    (is (= #{"notebook" "plan"} (set (keys rows))))
    (is (= :package (:skipped (rows "notebook"))))
    (is (thrown? Exception ((:download! plan) row)))
    (is (thrown? Exception ((:verify! plan) row)))
    (reset! metadata nil)
    (is (thrown? Exception ((:verify! plan) row)))))

(deftest selected-sharepoint-libraries-follow-user-access
  (with-provider "graph"
    (fn [_ advance! port root]
      (with-redefs [http/connect (local-provider port #{"login.microsoftonline.com" "graph.microsoft.com"
                                                       "fixture.sharepoint.com"})]
        (let [tenant "11111111-1111-1111-1111-111111111111"
              site (str "example.sharepoint.com," tenant "," tenant)
              other (str "other.sharepoint.com," tenant "," tenant)
              config {:tenant tenant :sites [site other] :permission :site-read
                      :client-id "test" :client-secret "fixture-secret"}
              source (signed-in-source (graph-connection/client config))
              browse (:browse! source)
              libraries (:choices (browse nil nil))
              library (:selection (first libraries))
              folder (get-in (browse library nil) [:choices 0 :selection])
              scan (partial (:mirror! source) folder)
              live (constantly true)
              host (mirror-host root)
              start (mirror/refresh! host :test scan live)
              _ (mirror/accept! host :test {:action "file-manual-v1" :head (:head start) :file "plan"
                                            :version "v1" :before "one" :after "private edit"} live live)
              pending (mirror/refresh! host :test scan live)
              read! #(mirror/preview host :test scan live (:head pending) "plan")
              plan (scan nil)]
          (is (= ["Delivery / Operations"] (mapv :name libraries)))
          (is (= {:site site :drive "library" :folder "folder"} folder))
          (is (= "one" (:text (read!))))
          (is (= "private edit" (:accepted-text (read!))))
          (is (= :awaiting-upload (:local-state (read!))))
          (is (thrown? Exception (browse (assoc library :drive "personal") nil)))
          (is (thrown? Exception (browse (assoc library :site "other") nil)))
          (doseq [bad [{:tenant "consumers"} {:sites []} {:sites ["example.sharepoint.com"]}
                       {:permission :drive-read} {:sites [site site]}]]
            (is (thrown? Exception (graph-connection/client (merge config bad)))))
          (advance!)
          ;; The site is still readable but no longer contains the library.
          ;; Neither the file nor its parent changes.
          (is (empty? (:choices (browse nil nil))))
          (is (thrown? Exception ((:finish! plan))))
          (is (thrown? Exception (read!)))
          (advance!)
          (is (empty? (:choices (browse nil nil))))
          (is (thrown? Exception (read!)))
          (is (thrown? Exception (mirror/refresh! host :test scan live))))))))

(deftest google-drive-through-local-service
  (with-provider "drive"
    (fn [_ advance! port root]
      (with-redefs [http/connect (local-provider port #{"oauth2.googleapis.com"})]
        (let [source (signed-in-source (connection/client {:permission :drive-read :client-id "test"
                                                           :client-secret "fixture-secret"}))
              browse (:browse! source)
              root-choice (get-in (browse nil nil) [:choices 0 :selection])
              folder (get-in (browse root-choice nil) [:choices 0 :selection])
              scan (partial (:mirror! source) folder)
              host (mirror-host root)
              live (constantly true)
              refresh #(mirror/refresh! host :drive scan live)
              read! #(mirror/preview host :drive scan live (:head %) "notes")
              first-copy (refresh)]
          (is (= {:my-drive true} root-choice))
          (is (= {:folders ["plans"]} folder))
          (is (= "one" (:text (read! first-copy))))
          (advance!)
          (is (thrown? Exception (read! first-copy)))
          (let [second-copy (refresh)]
            (is (not= (:head first-copy) (:head second-copy)))
            (is (= "two" (:text (read! second-copy))))))))))

(deftest sharing-a-checked-mirror-with-one-room
  (with-provider "dropbox"
    (fn [_ advance! port _]
      (let [answer (atom :id)
            source (surrogate port "dropbox" (atom 0))]
        (#'server/with-server
          (fn [post desktop-port]
            (let [ada (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                  command #(post "/command" ada (merge {:command (str (random-uuid))} %))
                  invite (command {:op :add-person :role "admin" :name "Eve" :email "other@example.invalid"})
                  eve (:token (post "/join" nil {:invitation (:invitation invite) :password "second admin"}))
                  room (get-in (command {:op :create-room :title "Sales"}) [:receipt :id])
                  member #(command {:op % :room room :person (get-in invite [:receipt :id])})
                  settings #(get-in (post "/observe" % {}) [:settings])
                  offers #(get-in (settings %) [:room-mirrors room])
                  account #(first (get-in (settings ada) [:personal :external-accounts]))
                  request #(#'server/proxy-request desktop-port "/connections"
                             (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada) %)
                  [headers body] (request {:action :connect :id (:id (account)) :address "ada@example.invalid"})
                  cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                  state (second (re-find #"state=([a-f0-9-]+)" (:url (edn/read-string body))))
                  send! #(post "/file-mirror" ada %)]
              (is (str/includes? (first (#'server/proxy-request desktop-port (str "/connections/callback/dropbox?state=" state)
                                          (str "Cookie: " cookie) nil)) "/connections/connected"))
              (is (:changed (choose! send! (account) [0] "Quarterly")))
              (let [target (select-keys (first (get-in (settings ada) [:personal :file-mirrors])) [:id :revision])
                    refresh #(send! target)
                    version (refresh)
                    review #(send! (assoc target :action :review-share :head (:head %) :room room))
                    share #(send! (assoc target :action :share :review (:review %)))
                    open #(post "/file-mirror" eve {:id % :action :room-read :room room :index 0})
                    before (review version)]
                (is (seq (:review before)))
                (is (:receipt (member :add-member)))
                (is (:error (share before)) "Changing the audience invalidates the review")
                (let [plan (review version)]
                  (is (= 2 (count (get-in plan [:display :readers]))))
                  (is (= ["plan.txt"] (mapv :name (get-in plan [:display :files]))))
                  (reset! answer (constantly ""))
                  (is (= :declined (:error (share plan))))
                  (reset! answer :id)
                  (is (:error (share plan))))
                (let [id (:shared (share (review version)))
                      stop {:id id :room room :action :withdraw}
                      preview (open id)]
                  (is (string? id))
                  (is (= [{:id id :owner? false}] (offers eve)))
                  (is (not (re-find #"plan.txt|Quarterly" (pr-str (settings eve)))))
                  (is (= "one" (:text preview)))
                  (is (not (re-find #"id:plan|ada@example.invalid|:head|:revision" (pr-str preview))))
                  (is (:error (post "/file-mirror" eve stop)))
                  (is (:error (post "/file-mirror" eve {:id id :room room :action :room-read :index 1})))
                  (is (:error (post "/file-mirror" eve {:id id :room (str (random-uuid)) :action :room-read})))
                  ;; Withdrawal also cuts off a preview already encoded for delivery.
                  (let [encoded (promise) release (promise) encode @#'desktop/encode]
                    (with-redefs [desktop/encode
                                  (fn [exchange result]
                                    (let [out (encode exchange result)]
                                      (when (= id (:shared-view result))
                                        (deliver encoded true)
                                        (deref release 30000 nil))
                                      out))]
                      (let [pending (future (open id))]
                        (try
                          (is (true? (deref encoded 15000 false)))
                          (is (:changed (send! stop)))
                          (finally (deliver release true)))
                        (is (= :changed (:error (deref pending 10000 nil)))))))
                  (is (:error (open id)))
                  (is (nil? (offers eve))))
                (let [id (:shared (share (review version)))]
                  (is (string? id))
                  (is (:receipt (member :remove-member)))
                  (is (:receipt (member :add-member)))
                  (is (:error (open id)))
                  (is (nil? (offers eve))))
                (let [id (:shared (share (review version)))]
                  (is (= "one" (:text (open id))))
                  (let [encoded (promise) release (promise) encode @#'desktop/encode]
                    (with-redefs [desktop/encode
                                  (fn [exchange result]
                                    (let [out (encode exchange result)]
                                      (when (= id (:shared-view result))
                                        (deliver encoded true)
                                        (deref release 30000 nil))
                                      out))]
                      (let [pending (future (open id))]
                        (try
                          (is (true? (deref encoded 15000 false)))
                          (advance!)
                          (is (:error (send! (assoc target :action :download :head (:head version)
                                                    :file "id:plan" :side :provider))))
                          (finally (deliver release true)))
                        (is (= :changed (:error (deref pending 10000 nil)))))))
                  (let [moved (refresh)]
                    (is (not= (:head moved) (:head version)))
                    (is (nil? (offers eve)))
                    (is (:error (open id)))
                    (let [new-id (:shared (share (review moved)))]
                      (is (= "one" (:text (open new-id))))
                      (is (:changed (edn/read-string (second (request (assoc (select-keys (account) [:id :revision])
                                                                             :action :remove))))))
                      (is (nil? (offers eve)))
                      (is (:error (open new-id)))))))))
          {:origin "https://desk.invalid" :authority "desk.invalid"
           :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
           :organization-id (random-uuid) :review-setup (#'server/paired answer)
           :account-setup (fn [conn]
                            [(fixture-account (str (:id (org/account @conn "ada@example.invalid")))
                                              "dropbox" source)])})))))

(deftest a-mirror-listing-checks-each-disclosed-name
  (let [root (.toFile (Files/createTempDirectory "checked-list" (make-array FileAttribute 0)))
        host (mirror-host root)
        valid (constantly true)
        denied (atom nil)
        scan (fn [_]
               {:rows (mapv #(hash-map :id % :name % :folders [] :version "one" :max-bytes 3) ["a" "b"])
                :download! (fn [_] (.getBytes "one" "UTF-8"))
                :verify! (fn [row] (when (= (:id row) @denied) (throw (ex-info "Changed" {}))))
                :finish! (constantly {:token "quiet"})})]
    (try
      (let [head (:head (mirror/refresh! host :test scan valid))]
        (is (= "one" (:text (mirror/preview host :test scan valid head "a"))))
        (reset! denied "b")
        (is (thrown? Exception (mirror/inspect host :test scan valid head nil)))
        (is (thrown? Exception (mirror/preview host :test scan valid head "a"))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest approved-mirror-refresh-resumes-and-cancels
  (let [root (.toFile (Files/createTempDirectory "scheduled" (make-array FileAttribute 0)))
        clock (atom 100)
        actor (str (random-uuid))
        now #(deref clock)
        answer (atom :id)
        item {:id "mirror" :revision "one" :label "Private label" :selection {:folder "private-folder"}
              :target {:provider :example :address "private@example.invalid" :person actor}}
        roster (atom [item])
        host (assoc (mirror-host root) :wake! identity :reviewers {actor #(@answer %)}
                    :reviewing (atom #{}) :external-accounts {:selections #(when (= actor %) @roster)})
        request (assoc (select-keys item [:id :revision]) :action :schedule)
        calls (atom 0)
        work (atom (fn [_ valid?] (when (valid?) (swap! calls inc) {:head "new"})))
        service #(mirror-sync/service host now (fn [item valid?] (@work item valid?)))
        first-run (service)
        approve #((:change! %) actor (constantly true) request)
        task #((:status %) actor item)]
    (try
      ((:tick! first-run))
      (is (zero? @calls))
      (is (:error ((:change! first-run) actor (constantly false) request)))
      (reset! answer (constantly ""))
      (is (= :declined (:error (approve first-run))))
      (reset! answer :id)
      (is (:changed (approve first-run)))
      (is (nil? ((:status first-run) "someone-else" item)))
      (is (not (re-find #"private-folder|private@example|Private label" (slurp (io/file root "mirror-sync.sealed")))))
      ((:stop! first-run))
      (let [resumed (service)
            start (task resumed)
            tick (:tick! resumed)
            cancel (assoc request :stop (:approval start))]
        (is (string? (:approval start)))
        (is (:error (approve resumed)))
        (is (:error ((:change! resumed) "someone-else" (constantly true) cancel)))
        (tick)
        (tick)
        (is (= 1 @calls))
        (is (= @clock (:last-success (task resumed))))
        (reset! work (fn [& _] (throw (ex-info "Offline" {}))))
        (swap! clock + mirror-sync/interval)
        (tick)
        (is (:failed? (task resumed)))
        (is (= 100 (:last-success (task resumed))))
        (is (= 1 (:failures (task resumed))))
        (swap! clock + mirror-sync/interval)
        (tick)
        (is (= 2 (:failures (task resumed))))
        (reset! work (fn [& _] {:head "current"}))
        (swap! clock + mirror-sync/interval)
        (tick)
        (is (zero? (:failures (task resumed))))
        (let [entered (promise) release (promise) delivered (promise)]
          (reset! work (fn [_ valid?]
                         (deliver entered (valid?))
                         (deref release 5000 nil)
                         (deliver delivered (valid?))
                         {:head "too late"}))
          (swap! clock + mirror-sync/interval)
          (let [pending (future (tick))]
            (try
              (is (true? (deref entered 3000 nil)))
              (is (:changed ((:change! resumed) actor (constantly true) cancel)))
              (finally (deliver release true)))
            (is (false? (deref delivered 3000 nil)))
            (deref pending 3000 nil)))
        (is (nil? (task (service))))
        (is (:changed (approve resumed)))
        (is (:error ((:change! resumed) actor (constantly true) cancel)))
        (reset! roster [(assoc item :revision "new")])
        (tick)
        (is (nil? (task resumed)))
        (reset! roster [item])
        (is (:changed (approve resumed)))
        (swap! clock + mirror-sync/lifetime)
        (tick)
        (is (nil? (task (service)))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest schedule-storage-recovery-and-independent-workers
  (let [clock (atom 100)
        saved (atom nil)
        writes (atom 0)
        fault (atom nil)
        read! #(if (= :offline @fault) (throw (java.io.IOException.)) @saved)
        write! (fn [tasks]
                 (swap! writes inc)
                 (when (#{:offline :before} @fault) (throw (java.io.IOException.)))
                 (reset! saved tasks)
                 (when (= :after @fault) (throw (java.io.IOException.))))
        owner (str (random-uuid))
        items (mapv #(hash-map :id % :revision "grant" :target {:person owner}) ["a" "b" "c"])
        host {:fence (Object.) :wake! identity :reviewers {owner :id} :reviewing (atom #{})
              :external-accounts {:selections (constantly items)}}
        calls (atom [])
        sync (with-redefs [private/snapshot (fn [& _] {:read! read! :write! write!})]
               (mirror-sync/service host #(deref clock)
                 (fn [item valid?] (when (valid?) (swap! calls conj (:id item)) {:head "published"}))))
        approve #((:change! sync) owner (constantly true) {:action :schedule :id % :revision "grant"})
        status #((:status sync) owner (first items))
        warning #(feedback/mirror-message {:schedule (status)})
        tick (:tick! sync)]
    (is (:changed (approve "a")))
    (reset! fault :offline)
    (tick)
    (is (:unavailable? (status)))
    (is (str/starts-with? (warning) "Schedules paused"))
    (is (:error (approve "b")))
    (reset! fault :before)
    (swap! clock + 30000)
    (tick)
    (is (:storage-error? (status)))
    (is (= (+ @clock 30000) (:next (status))))
    (tick)
    (is (= 3 @writes))
    (is (empty? @calls))
    (reset! fault :after)
    (swap! clock + 30000)
    (tick)
    (is (:storage-error? (status)))
    (is (= (+ @clock mirror-sync/interval) (:next (status))))
    (is (empty? @calls))
    (reset! fault nil)
    (is (:changed (approve "b")))
    (is (:changed (approve "c")))
    (is (= #{"a" "b" "c"} (set (keys @saved))))
    (swap! clock + mirror-sync/interval)
    (let [queue (atom [])]
      (tick #(swap! queue conj %))
      (tick #(swap! queue conj %))
      (is (= 2 (count @queue)))
      (doseq [run @queue] (run))
      (tick)
      (is (= ["a" "b" "c"] (sort @calls)))
      (is (nil? (:storage-error? (status))))
      (is (nil? (warning))))))

(deftest resumable-private-mirrors-check-every-reused-revision
  (let [root (.toFile (Files/createTempDirectory "resume" (make-array FileAttribute 0)))
        host (mirror-host root)
        file (fn [id version] {:id id :name id :version version :folders [] :max-bytes 16})
        rows (atom [(file "a" "1") (file "b" "1") (file "c" "1")])
        stop (atom "c")
        reads (atom []) checks (atom [])
        live! (constantly true)
        scan (fn [_]
               {:rows @rows
                :download! (fn [{:keys [id version]}]
                             (when (= id @stop) (throw (ex-info "Interrupted" {})))
                             (swap! reads conj [id version])
                             (.getBytes (str id version) "UTF-8"))
                :verify! (fn [{:keys [id]}]
                           (swap! checks conj id)
                           (when (= @stop :revoked) (throw (ex-info "Access ended" {}))))
                :finish! #(if (= :finish @stop) (throw (ex-info "Source changed" {})) {:token "ok"})})
        refresh #(mirror/refresh! host :original scan live!)
        state #(#'mirror/with-store host :original (fn [{:keys [head cursor]}] [head cursor]))]
    (try
      (is (thrown? Exception (refresh)))
      (is (= [nil nil] (state)))
      (is (= [["a" "1"] ["b" "1"]] @reads))
      (reset! stop :revoked)
      (is (thrown? Exception (refresh)))
      (is (= ["a" "b"] (sort @checks)))
      (is (= [nil nil] (state)))
      (reset! stop nil)
      (reset! reads [])
      (reset! checks [])
      (swap! rows assoc 1 (file "b" "2"))
      (let [original (refresh)
            open #(mirror/preview host :original scan live! (:head %) "a")]
        (is (= ["a"] @checks))
        (is (= [["b" "2"] ["c" "1"]] @reads))
        (is (= "a1" (:text (open original))))
        ;; Interrupt after staging, then revert one edit and remove two
        ;; others. None of their scratch bytes may enter the next commit.
        (reset! rows [(file "a" "2") (file "b" "3") (file "d" "1") (file "e" "1")])
        (reset! stop :finish)
        (is (thrown? Exception (refresh)))
        (is (= [(parse-uuid (:head original)) {:token "ok"}] (state)))
        (reset! rows [(file "a" "1") (assoc (file "b" "3") :skipped :restricted) (file "d" "1")])
        (reset! reads [])
        (reset! checks [])
        (reset! stop nil)
        (let [result (refresh)]
          (is (= ["d"] @checks))
          (is (empty? @reads))
          (is (= "a1" (:text (open result))))
          (is (= "d1" (:text (mirror/preview host :original scan live! (:head result) "d"))))
          (is (= 3 (#'mirror/with-store host :original (fn [{:keys [conn]}] (count (repo/tree conn :head))))))
          (is (false? (:updated? (refresh))))
          (mirror/refresh! host :other-grant scan live!)
          (is (= [["a" "1"] ["d" "1"]] @reads))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest larger-mirror-inventories-stay-bounded
  (let [row (fn [i] {:id (str i) :name (str i) :folders [] :max-bytes 1 :version "1"})
        rows (mapv row (range 2500))
        large (mapv #(assoc (row %) :max-bytes files/max-bytes) (range 64))]
    (let [empty-name [(assoc (row 0) :name "")]
          room (- 2097152 (alength ^bytes (#'mirror/encode empty-name)))
          exact [(assoc (row 0) :name (.repeat "a" room))]]
      (is (= 2097152 (alength ^bytes (#'mirror/encode exact))))
      (is (thrown? Exception (#'mirror/inventory exact))))
    (is (= 2500 (count (#'mirror/inventory rows))))
    (is (thrown? Exception (#'mirror/inventory (conj rows (row 2500)))))
    (is (= 64 (count (#'mirror/inventory large))))
    (is (thrown? Exception (#'mirror/inventory (conj large (row 64)))))))

(deftest mirror-metadata-checks-run-in-bounded-groups
  (let [barrier (java.util.concurrent.CyclicBarrier. 8)
        seen (atom [])
        verify! (fn [row]
                  (swap! seen conj row)
                  (.await barrier 5 java.util.concurrent.TimeUnit/SECONDS))]
    (#'mirror/verify-rows! verify! (constantly true) (range 16))
    (is (= (range 8) (sort (take 8 @seen))))
    (is (= (range 8 16) (sort (drop 8 @seen))))))

(deftest unreadable-scratch-is-replaced-before-staging
  (let [root (.toFile (Files/createTempDirectory "scratch" (make-array FileAttribute 0)))
        host (mirror-host root)
        stop (atom true)
        reads (atom 0)
        scan (fn [_]
               {:rows [{:id "a" :name "a" :folders [] :version "1" :max-bytes 3}]
                :download! (fn [_] (swap! reads inc) (.getBytes "one" "UTF-8"))
                :finish! #(if @stop (throw (ex-info "Interrupted" {})) {:token "ok"})})
        live! (constantly true)
        refresh #(mirror/refresh! host :test scan live!)
        write! repo/write!]
    (try
      (is (thrown? Exception (refresh)))
      (reset! stop false)
      (let [result (with-redefs [repo/read-entry (fn [& _] (throw (ex-info "Missing blob" {})))
                                 repo/write! (fn [conn path data]
                                               (is (nil? (get (repo/worktree conn) path)))
                                               (write! conn path data {}))]
                     (refresh))]
        (is (= 2 @reads))
        (is (= "one" (:text (mirror/preview host :test scan live! (:head result) "a")))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest only-complete-plain-files-offer-a-replacement
  (let [root (.toFile (Files/createTempDirectory "editable" (make-array FileAttribute 0)))
        host (mirror-host root)
        data {"notes.md" (.getBytes "Notes" "UTF-8") "binary.txt" (byte-array 8)
              "mixed.txt" (.getBytes "a\r\nb\n" "UTF-8")
              "partial.txt" (.getBytes (.repeat "a" 8193) "UTF-8")
              "report.txt" (.getBytes "A conversion" "UTF-8")}
        scan (fn [_]
               {:rows (mapv (fn [[id bytes]]
                              (cond-> {:id id :name id :version "1" :folders [] :max-bytes (alength ^bytes bytes)}
                                (= "report.txt" id) (assoc :export "text/plain"))) data)
                :download! #(data (:id %))
                :finish! (constantly {:token "ok"})})
        live! (constantly true)]
    (try
      (let [head (:head (mirror/refresh! host :test scan live!))
            preview #(mirror/preview host :test scan live! head %)]
        (is (= "notes.md" (get-in (preview "notes.md") [:editable :id])))
        (is (nil? (:truncated? (preview "notes.md"))))
        (let [partial (preview "partial.txt")]
          (is (:truncated? partial))
          (is (= 8192 (count (:text partial)))))
        (doseq [name ["binary.txt" "mixed.txt" "partial.txt" "report.txt"]]
          (is (nil? (:editable (preview name))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(deftest accepted-mirror-changes-publish-once
  (with-provider "dropbox"
    (fn [_ advance! port root]
      (with-redefs [http/connect (local-provider port #{"api.dropboxapi.com" "content.dropboxapi.com"})]
        (let [connect #(signed-in-source (dropbox-connection/client
                                           {:permission %1 :client-id %2 :client-secret "fixture-secret"}))
              reader (connect :drive-read "test")
              writer (connect :drive-write "writer")
              actor (str (random-uuid))
              read-grant {:subject "dbid:ada" :revision "read"}
              write-grant (atom nil)
              target {:id "plans" :revision "read"}
              item (assoc target :selection {:folder "id:folder"}
                          :target {:person actor :provider :dropbox :address "ada@example.invalid"
                                   :permission :drive-read})
              selections (atom [item])
              review (atom nil)
              online (atom true)
              host (assoc (mirror-host root)
                          :reviewing (atom #{}) :reviewers {actor #(do (reset! review (:review %)) (:id %))}
                          :external-accounts
                          {:picker true :selections (fn [_] @selections)
                           :current #(if (= :drive-read (:permission %)) read-grant @write-grant)
                           :transport (fn [account revision valid?]
                                        (is (valid?))
                                        (is (= "dbid:ada" (:subject account)))
                                        (when-not @online (throw (ex-info "Offline" {})))
                                        (case revision "read" reader "write" writer))})
              start #(file-mirror/service host)
              service (atom (start))
              summary (fn [person]
                        ((:prepare! @service) person)
                        (get-in ((:settings @service) person) [0 :sync-counts]))
              act #((:change! @service) actor (constantly true) (merge target %))
              refresh #(act {})
              preview #(act {:head (:head %) :file "id:plan"})
              propose #(act {:action :propose :publish? true :head (:head %) :file "id:plan" :text %2})
              accept #(act {:action :merge-proposal :change-id (:change-id %)})
              original (refresh)
              grant {:subject "dbid:ada" :revision "write"}
              request http/request!
              uploads (atom 0)
              intercept (fn [f plan]
                          (with-redefs [http/request!
                                        (fn [method url & args]
                                          (let [send! #(apply request method url args)]
                                            (if (str/ends-with? url "/upload")
                                              (do (swap! uploads inc) (f send!))
                                              (send!))))]
                            (accept plan)))]
          (is (nil? (:replace! reader)))
          (is (nil? (:mirror! writer)))
          (is (:error (propose original "denied")))
          (reset! write-grant (assoc grant :subject "dbid:other"))
          (is (:error (propose original "wrong identity")))
          (reset! write-grant grant)
          (is (:publish? (first ((:settings @service) actor))))
          (let [pending (propose original "retired")]
            (reset! write-grant (assoc grant :revision "renewed"))
            (is (:error (accept pending))))
          (reset! write-grant grant)
          (let [plan (propose original "Ready ✓")]
            (is (:error (act {:action :export-proposal :change-id (:change-id plan)})))
            (let [result (intercept (fn [send!] (send!)) plan)]
              (is (= "file-merge-v1" (:action @review)))
              (is (= :synced (:publication result)))
              (is (not= (:head original) (:head result)))
              (is (= "Ready ✓" (:text (preview result))))
              (is (:error (accept plan)))
              (is (= 1 @uploads))))
          ;; Change the provider after the final metadata check, before upload.
          (let [plan (propose (refresh) "Keep me")
                result (intercept (fn [send!] (advance!) (advance!) (send!)) plan)]
            (is (= :conflict (:publication result)))
            (is (= 1 (:unresolved result)))
            (reset! service (start))
            (is (nil? (summary "another-person")))
            (is (= {:conflict 1} (summary actor)))
            (with-redefs [mirror/attention (fn [& _] (throw (AssertionError. "Read receipts twice")))]
              (is (= {:conflict 1} (summary actor))))
            (reset! selections [])
            (is (nil? (summary actor)) "Withdrawing the selection removes its status")
            (reset! selections [(assoc item :revision "new-grant")])
            (is (nil? (summary actor)) "A new grant cannot inherit an old warning")
            (reset! selections [item])
            (let [current (refresh)
                  file (preview current)]
              (is (= :conflict (get-in current [:files 0 :publication])))
              (is (= "two" (:text file)))
              (is (= "Keep me" (:accepted-text file))))
            (is (= 2 @uploads)))
          ;; No acknowledgement and verification unavailable. A fresh
          ;; process only reads back the provider, never sends a second time.
          (let [plan (propose (refresh) "Recovered")
                result (intercept (fn [send!]
                                    (send!)
                                    (reset! online false)
                                    (throw (ex-info "Lost response" {}))) plan)]
            (is (= :unverified (:publication result)))
            (is (= 3 @uploads))
            (reset! service (start))
            (is (= {:unverified 1} (summary actor)) "No provider request on restart")
            (reset! online true)
            (let [fresh (refresh)]
              (is (= :synced (get-in fresh [:files 0 :publication])))
              (is (= "Recovered" (:text (preview fresh))))
              (is (nil? (summary actor))))
            (is (= 3 @uploads)))
          ;; Write denied while the read permission and revision stay valid.
          (let [plan (propose (refresh) "Keep this too")
                result (intercept (fn [_] {:status 403}) plan)]
            (is (= :conflict (:publication result)))
            (reset! service (start))
            (let [file (preview (refresh))]
              (is (= "Recovered" (:text file)))
              (is (= "Keep this too" (:accepted-text file)))
              (is (= 1 (:unresolved file)))
              (is (= :conflict (get-in file [:files 0 :publication]))))
            (is (= 4 @uploads)))
          (let [fresh (refresh)
                request {:head (:head fresh) :file "id:plan" :action :propose
                         :filename "report.dat" :publish? true :base64 "AP8B/g=="}
                plan (act request)]
            (is (= 4 (get-in plan [:proposal :after :bytes])))
            (is (= :conflict (:publication (intercept (fn [_] {:status 409}) plan))))
            (let [file (preview (refresh))
                  choice {:file "id:plan" :head (:head file) :attempt (:attempt file)}
                  download #(some->> (:download (act (assoc choice :action :download :side %))) (.encodeToString (java.util.Base64/getEncoder)))]
              (is (= "AP8B/g==" (download :local)))
              (is (= "UmVjb3ZlcmVk" (download :provider)))
              (is (:error (act (assoc choice :action :keep-provider :attempt "obsolete"))))
              (let [pending (act (assoc choice :action :propose :publish? true))]
                (is (:change-id pending))
                (is (:resolved (act (assoc choice :action :keep-provider))))
                (is (:error (accept pending))))
              (is (:error (act (assoc choice :action :keep-provider))))
              (is (nil? (download :local)))
              (is (zero? (:unresolved (refresh)))))
            (let [result (accept (act (assoc request :head (:head (refresh)))))]
              (is (= :synced (:publication result)))
              (is (= "AP8B/g==" (.encodeToString (java.util.Base64/getEncoder)
                                        (:download (act {:file "id:plan" :head (:head result)
                                                         :action :download :side :provider}))))))))))))

(deftest local-recovery-is-independent-of-provider-format
  (let [root (.toFile (Files/createTempDirectory "recovery" (make-array FileAttribute 0)))
        host (mirror-host root)
        live! (constantly true)
        file "file"
        scan (fn [version bytes]
               (fn [_]
                 {:rows [{:id file :name "plan.txt" :version version :folders [] :max-bytes (alength ^bytes bytes)}]
                  :download! (constantly bytes) :finish! (constantly {:token version})}))]
    (try
      (let [before (mirror/refresh! host :test (scan "v1" (.getBytes "One" "UTF-8")) live!)
            local (mirror/accept! host :test {:head (:head before) :file file :version "v1"
                                             :before "One" :after "Local"} live! live!)
            binary (scan "v2" (byte-array 5))
            current (mirror/refresh! host :test binary live!)
            owner (mirror/preview host :test binary live! (:head current) file)
            room (mirror/inspect host :test binary live! (:head current) first)]
        (is (some? local))
        (is (= :conflict (get-in owner [:files 0 :publication])))
        (is (= "Local" (:accepted-text owner)))
        (is (nil? (:editable owner)))
        (is (nil? (:text owner)))
        (is (not (contains? room :accepted-text)))
        (is (not (contains? room :unresolved)))
        (is (nil? (get-in room [:files 0 :publication])))
        (let [removed (mirror/refresh! host :test
                        (fn [_] {:rows [] :finish! (constantly {:token "removed"})}) live!)
              restored (mirror/refresh! host :test (scan "v3" (.getBytes "Local" "UTF-8")) live!)]
          (is (empty? (:files removed)))
          (is (= 1 (:unresolved removed)))
          (is (= :synced (get-in restored [:files 0 :publication])))
          (is (zero? (:unresolved restored)))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest merge-and-sync-from-settings
  (with-provider "dropbox"
    (fn [_ advance! service-port _]
      (with-redefs [http/connect (local-provider service-port #{"api.dropboxapi.com" "content.dropboxapi.com"})]
        (#'server/with-server
          (fn [post port]
            (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
                  settings #(get-in (post "/observe" token {}) [:settings :personal :external-accounts])]
              (is (= "verify" (second (#'server/proxy-request port "/connections/events/dropbox?challenge=verify" "" nil))))
              (doseq [{:keys [id]} (settings)]
                (let [[headers body] (#'server/proxy-request port "/connections"
                                       (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " token)
                                       {:action :connect :id id :address "ada@example.invalid" :confirm "correct horse"})
                      cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
                      state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
                  (is (str/includes? (first (#'server/proxy-request port
                                              (str "/connections/callback/dropbox?code=test&state=" state)
                                              (str "Cookie: " cookie) nil)) "/connections/connected"))))
              (is (= [:drive-read] (mapv :permission (filter :picker? (settings)))))
              (let [memory (str (random-uuid))
                    command #(post "/command" token (merge {:command (str (random-uuid))} %))]
                (is (:receipt (command {:op :create-memory :title "Private plans" :command memory})))
                (is (:receipt (command {:op :create-memory :title "Private plans"})))
                (let [uploads (atom 0)
                      request http/request!
                      ;; Race the binary replacement after the last metadata
                      ;; check. The provider moves the file and edits its bytes.
                      race! (fn [method url & args]
                              (when (and (str/ends-with? url "/upload") (= 2 (swap! uploads inc)))
                                (advance!)
                                (advance!))
                              (apply request method url args))
                      {:keys [exit err]} (with-redefs [http/request! race!]
                                           (shell/sh "node" "test/workspace/picker.cjs" (str port) "dropbox" memory))]
                  (is (zero? exit) err)
                  (is (= 3 @uploads) "Only fresh approval can retry a conflicting replacement"))
                (let [view (post "/observe" token {})
                      {:keys [tip id]} (first (filter #(= memory (:memory %)) (:proposals view)))
                      decide #(command {:op :decide-proposal :memory memory :proposal id :tip tip :decision %})
                      account (first (get-in view [:settings :personal :file-mirrors]))
                      act #(post "/file-mirror" token (merge (select-keys account [:id :revision]) %))
                      request {:file "id:plan" :memory memory :path "plan.txt" :action :propose
                               :publish? true :head (:head (act {:confirm "correct horse"}))}]
                  (is (some? id))
                  (is (:error (act request)) "Unaccepted draft cannot be published")
                  (is (:receipt (decide "proposed")))
                  (is (:receipt (decide "accepted")))
                  (let [pending (act request)
                        room (get-in (command {:op :create-room :title "Finance"}) [:receipt :id])
                        link #(command {:op :link-memory :memory memory :destination room :mode %})]
                    (is (:change-id pending))
                    (is (:receipt (link "attach")))
                    (is (:receipt (link "detach")))
                    (is (:error (act {:action :merge-proposal :change-id (:change-id pending)
                                      :confirm "correct horse"})) "Temporary room access invalidates the proposal"))
                  (let [review (act request)]
                    (is (= memory (get-in review [:proposal :source :memory])))
                    (is (= :synced (:publication (act {:action :merge-proposal :change-id (:change-id review)
                                                        :confirm "correct horse"})))))))))
          {:origin "https://desk.invalid" :authority "desk.invalid"
           :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
           :organization-id (random-uuid)
           :account-setup (fn [_]
                            (mapv #(dropbox-connection/client {:permission %1 :client-id %2 :client-secret "fixture-secret"})
                                  [:drive-read :drive-write] ["test" "writer"]))})))))

(deftest notifications-only-accelerate-approved-mirrors
  (let [root (.toFile (Files/createTempDirectory "events" (make-array FileAttribute 0)))
        clock (atom 0)
        calls (atom 0)
        item {:id "plans" :revision "grant" :target {:provider :dropbox :person "ada"}}
        host (assoc (mirror-host root) :wake! identity :reviewers {"ada" :id}
                    :reviewing (atom #{})
                    :external-accounts {:selections (constantly [item]) :current (constantly {:subject "dbid:ada"})})
        {:keys [notify! tick! change! status]} (mirror-sync/service host #(deref clock)
                                               (fn [_ _] (swap! calls inc) {:head "observed"}))
        request {:id "plans" :revision "grant" :action :schedule}
        handle (:notification (dropbox-connection/client {:permission :drive-read :client-id "test"
                                                         :client-secret "fixture-secret"}))
        payload (json/write-value-as-bytes {:list_folder {:accounts ["dbid:ada"]}})
        mac (doto (javax.crypto.Mac/getInstance "HmacSHA256")
              (.init (javax.crypto.spec.SecretKeySpec. (.getBytes "fixture-secret" "UTF-8") "HmacSHA256")))
        signature (.formatHex (java.util.HexFormat/of) (.doFinal mac payload))
        event {:method "POST" :body payload :header {"X-Dropbox-Signature" signature}}
        signal #(notify! :dropbox (:subjects (handle event)))]
    (try
      (is (= "xyz" (:challenge (handle {:method "GET" :query "challenge=xyz"}))))
      (is (thrown? Exception (handle (assoc event :body (byte-array 0)))))
      (is (thrown? Exception (handle (assoc event :header {}))))
      (signal) (tick!)
      (is (zero? @calls))
      (is (:changed (change! "ada" (constantly true) request)))
      (tick!)
      (reset! clock 31000)
      (notify! :dropbox #{"dbid:other"})
      (notify! :other #{"dbid:ada"})
      (tick!)
      (is (= 1 @calls))
      (signal) (signal)
      (is (= 30000 (:next (status "ada" item))))
      (tick!) (tick!)
      (is (= 2 @calls))
      (signal) (tick!)
      (is (= 2 @calls))
      (reset! clock 62000)
      (tick!)
      (is (= 3 @calls))
      (is (:changed (change! "ada" (constantly true) (assoc request :stop (:approval (status "ada" item))))))
      (signal) (swap! clock + mirror-sync/interval) (tick!)
      (is (= 3 @calls))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest manual-replacements-follow-provider-revisions
  (doseq [[drive accepted outcome] [["personal" "two" :synced] ["library" "six" :conflict]]]
    (with-provider "graph"
      (fn [_ advance! port root]
        (let [actor (str (random-uuid))
              source (surrogate port "graph" (atom 0))
              item {:id "approved" :revision "read" :selection {:drive drive}
                    :target {:provider :microsoft :address "ada@example.invalid" :person actor :permission :drive-read}}
              approve (atom nil)
              host (assoc (mirror-host root) :reviewers {actor #(do (reset! approve (:review %)) (:id %))}
                          :reviewing (atom #{})
                          :external-accounts
                          {:picker true :selections (constantly [item])
                           :current #(when (= :drive-read (:permission %)) {:subject "me" :revision "read"})
                           :transport (fn [target _ _] (is (= :drive-read (:permission target))) source)})
              service (atom (file-mirror/service host))
              act #((:change! @service) actor (constantly true) (merge (select-keys item [:id :revision]) %))
              start (act {})
              proposal {:action :propose :head (:head start) :file "plan" :text accepted :manual? true}
              _ (is (:error (act (assoc proposal :publish? true))))
              review (act proposal)
              decision {:action :merge-manual :change-id (:change-id review)}]
          (is (= "file-manual-v1" (get-in review [:proposal :action])))
          (is (:error (act (assoc decision :action :merge-proposal))))
          (is (= :awaiting-upload (:publication (act decision))))
          (is (= "file-manual-v1" (:action @approve)))
          (is (:error (act decision)))
          (reset! service (file-mirror/service host))
          (let [pending (act {})
                preview (act {:file "plan" :head (:head pending)})]
            (is (= :awaiting-upload (:local-state preview)))
            (is (= "one" (:text preview)))
            (is (= accepted (:accepted-text preview))))
          (advance!)
          (advance!)
          (let [fresh (act {})]
            (is (= outcome (get-in fresh [:files 0 :publication])))
            (is (= (if (= outcome :synced) 0 1) (:unresolved fresh)))))))))

(deftest calendar-write-is-a-separate-connection
  (let [client (connection/client {:permission :calendar-write :client-id "calendar" :client-secret "test"})
        template ((:for-person client) (str (random-uuid)))
        offer ((:for-address template) "me@example.invalid")
        calls (atom [])
        event {:id (str (random-uuid)) :title "Planning" :from "2027-01-04T09:00-08:00"
               :until "2027-01-04T09:30-08:00" :guests []}
        token {:token_type "Bearer" :access_token "temporary" :expires_in 300
               :scope "openid email https://www.googleapis.com/auth/calendar.events.owned"}
        reply (atom 200)]
    (is (= (str/split (:scope token) #" ") (second (:binding offer))))
    (is (nil? (:personal-calendar offer)))
    (with-redefs [http/exchange! (fn [& _] token)
                  google/gmail-token-reader (fn [_] (fn [& _] (json/write-value-as-bytes
                                                                {:sub "account" :email "me@example.invalid" :email_verified true})))
                  http/request! (fn [method url headers body _]
                                  (let [payload (http/json-map body)]
                                    (swap! calls conj [method url headers payload])
                                    {:status @reply :body (json/write-value-as-bytes (select-keys payload [:id]))}))]
      (let [submit (:transport ((:open! offer) "offline" (constantly true)))
            path "https://www.googleapis.com/calendar/v3/calendars/primary/events?fields=id"
            headers {"Authorization" "Bearer temporary" "Content-Type" "application/json"}
            expected {:id (str/replace (:id event) "-" "") :summary "Planning"
                      :start {:dateTime "2027-01-04T17:00:00Z"} :end {:dateTime "2027-01-04T17:30:00Z"}}]
        (is (empty? @calls))
        (is (= :created (submit event)))
        (is (= ["POST" path headers expected] (last @calls)))
        (is (= :created (submit (assoc event :guests ["sam@example.invalid"]))))
        (is (= ["POST" (str path "&sendUpdates=all") headers
                (assoc expected :attendees [{:email "sam@example.invalid"}]
                       :guestsCanInviteOthers false :guestsCanSeeOtherGuests false)]
               (last @calls)))
        (doseq [[status answer] [[403 :rejected] [409 :unknown] [503 :unknown]]]
          (reset! reply status)
          (is (= answer (submit event))))))))

(deftest primary-calendar-through-local-service
  (with-provider "primary"
    (fn [fetch _ port root]
      (with-redefs [http/connect (local-provider port #{"www.googleapis.com"})]
        (let [token (slurp (io/file root "fixture"))
              entry {:id (str (random-uuid)) :title "Planning" :from "2027-01-04T09:00-08:00"
                     :until "2027-01-04T09:30-08:00" :guests ["sam@example.invalid"]}]
          (is (= :created (google-calendar/insert! token entry)))
          (let [items (:items (google/request fetch "/calendar/v3/calendars/primary/events" {}))
                event (first items)]
            (is (= 1 (count items)))
            (is (= "Planning" (:summary event)))
            (is (= ["sam@example.invalid"] (mapv :email (:attendees event))))))))))
