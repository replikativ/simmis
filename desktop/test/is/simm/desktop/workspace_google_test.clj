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
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.period :as period]
            [is.simm.desktop.room-calendar :as calendar]
            [is.simm.desktop.google-calendar :as google-calendar]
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
            (exercise (google/reader (str file)) advance! calendar root))))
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
                    eve (login "other@example.invalid")
                    settings #(get-in (post "/observe" % {}) [:settings :personal])
                    account! #(#'server/proxy-request port "/connections"
                                (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " ada) %)
                    command #(post "/command" ada (merge {:command (str (random-uuid))} %))
                    item #(first (:external-accounts (settings ada)))
                    imports #(:file-imports (settings %))
                    run! #(post "/file-import" ada %)]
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
                    ;; Disconnect during a second approval. The previous draft remains usable.
                    (let [entered (promise) release (promise)
                          data (assoc request :preview (:preview (run! request)) :batch 1)]
                      (reset! review (fn [prompt] (deliver entered true) (deref release 10000 nil) (:id prompt)))
                      (let [pending (future (run! data))]
                        (is (true? (deref entered 5000 false)))
                        (is (:changed (edn/read-string (second (account! (assoc (select-keys (item) [:id :revision])
                                                                               :action :remove))))))
                        (deliver release true)
                        (is (:error (deref pending 5000 nil)))
                        (is (= 1 (count (drafts))))))
                    (is (nil? (imports ada)))
                    (is (:error (run! request)))
                    (is (:receipt (decide "proposed")))
                    (is (:receipt (decide "accepted")))
                    (is (= "two" (files/source conn path (files/head conn))))))))
            {:origin "https://desk.invalid" :authority "desk.invalid" :test-host host
             :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
             :organization-id (random-uuid) :review-setup (#'server/paired review)
             :import-setup (fn [conn] [{:connection (account conn) :selection {:folders ["team"]}
                                        :label "Operations" :memory memory}])
             :account-setup (fn [conn] [(#'connection/account-offer
                                          {:person (actor conn) :address address :permission :drive-read
                                           :client-id "example" :client-secret "private"})])}))))))
