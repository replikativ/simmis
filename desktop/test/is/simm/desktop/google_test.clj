(ns is.simm.desktop.google-test
  "Run in a dedicated JVM with scripts/test-google.sh. All identities are synthetic."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is]]
            [is.simm.desktop.google-connection :as connection]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.mail-format :as fmt]
            [is.simm.desktop.mail-import :as importer]
            [is.simm.desktop.mail-send :as send]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.server-test :as server]
            is.simm.desktop.workspace-google-test
            [jsonista.core :as json])
  (:import [java.net URI]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def owner "personal@example.invalid")
(def customer "sam@example.invalid")

(def ^:dynamic *origin* nil)

(defn- with-gmail [port run]
  (let [origin (str "http://127.0.0.1:" (parse-long port))
        fixed @#'google/fixed-reader]
    ;; Keep the production path checks, URL encoding, HTTP, MIME and response parsing.
    ;; The surrogate accepts the fake address as its token and has no OpenID endpoint.
    (with-redefs [connection/exchange!
                  (fn [{:keys [client_id grant_type refresh_token]}]
                    (let [suffix (case client_id "read" "gmail.readonly" "send" "gmail.send")]
                      (when (= grant_type "refresh_token") (assert (= client_id refresh_token)))
                      (cond-> {:access_token owner :expires_in 3600 :token_type "Bearer"
                               :scope (str "openid email https://www.googleapis.com/auth/" suffix)}
                        (= grant_type "authorization_code") (assoc :refresh_token client_id))))
                  google/fixed-reader
                  (fn [host pattern token!]
                    (case host
                      "https://gmail.googleapis.com" (fixed origin pattern token!)
                      "https://openidconnect.googleapis.com"
                      (fn [_ _ _]
                        (json/write-value-as-bytes {:sub (token!) :email (token!) :email_verified true}))))
                  send/gmail-connection
                  #(.openConnection (.toURL (URI. (str origin "/gmail/v1/users/me/messages/send"))))]
      (binding [*origin* origin] (run)))))

(defn- connect! [port token id]
  (let [[headers body] (#'server/proxy-request port "/connections"
                         (str "Origin: https://desk.invalid\r\nAuthorization: Bearer " token)
                         {:action :connect :id id})
        cookie (second (re-find #"(__Host-simmis-connections=[a-f0-9-]+);" headers))
        state (second (re-find #"[?&]state=([^&]+)" (:url (edn/read-string body))))]
    (is (str/includes? (first (#'server/proxy-request port (str "/connections/callback/google?code=test&state=" state)
                                 (str "Cookie: " cookie) nil)) "/connections/connected"))))

(defn- through-desktop! [file source correct!]
  (let [reviews (atom [])]
    (#'server/with-server
      (fn [post port]
        (let [token (:token (post "/login" nil {:email "ada@example.invalid" :password "correct horse"}))
              item #(first (get-in (post "/observe" token {}) [:settings :personal :mail]))]
          (let [permissions (get-in (post "/observe" token {}) [:settings :personal :external-accounts])]
            (is (= 2 (count permissions)))
            (doseq [{:keys [id]} permissions] (connect! port token id)))
          (is (:changed (post "/mail-connection" token (assoc (select-keys (item) [:selection :revision]) :connect true))))
          (let [exercise (fn [mode]
                           (let [{:keys [exit err]} (shell/sh "node" "test/mail-reply.cjs" (str port) mode)]
                             (is (zero? exit) err)))]
            (exercise "delivery")
            (let [accepted (:delivery (item))]
              (is (= :accepted (:outcome accepted)))
              (exercise "stale")
              (is (= accepted (:delivery (item)))))
            (is (= (repeat 2 ["mail-send-v1" owner customer "Final text"])
                   (mapv (juxt :action :from :to :text) (drop 2 @reviews)))))))
      {:origin "https://desk.invalid" :authority "desk.invalid"
       :credential-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
       :account-setup (fn [conn]
                        (mapv (fn [permission client]
                                (#'connection/account-offer
                                 {:person (str (:id (organization/account @conn "ada@example.invalid")))
                                  :permission permission :address owner :client-id client :client-secret "test"}))
                              [:mail-read :mail-send] ["read" "send"]))
       :mail-sources (fn [conn]
                       {(str (:id (organization/account @conn "ada@example.invalid")))
                        [(assoc source :file (str file) :sync {:connection true}
                                :delivery {:via :gmail :connection true})]})
       :mail-root (.getParentFile file) :organization-id (random-uuid)
       :mail-key (javax.crypto.spec.SecretKeySpec. (byte-array 32) "AES")
       :review-setup (#'server/paired
                       (atom (fn [{:keys [review id]}]
                               (swap! reviews conj review)
                               (when (= "Schedule" (:subject review)) (correct!))
                               id)))})))

(defn- source [snapshot]
  (select-keys snapshot [:provider :google-account :address :folder]))

(defn- correction! [origin target]
  ;; Deliver to the second thread while the sender is reading the terminal.
  ;; No previous outgoing message in that thread can account for rejection.
  (let [{:keys [exit err]} (shell/sh "curl" "--noproxy" "*" "-fsS" "--max-time" "5"
                                    "-H" "Content-Type: application/json" "-d"
                                    (json/write-value-as-string {:from customer :inReplyTo (:id target)
                                                                 :text "Thursday instead"})
                                    (str origin "/_mock/users/" owner "/messages"))]
    (is (zero? exit) err)))

(deftest gmail-reply-and-later-correction
  (let [root (.toFile (Files/createTempDirectory "gmail" (make-array FileAttribute 0)))
        file (io/file root "inbox.json")
        fetch (google/gmail-token-reader owner)
        inbox #(importer/gmail fetch owner "INBOX")
        copy (inbox)
        target (fmt/text-message (first (filter #(= "Schedule" (:subject %)) (:messages copy))))
        verify #(importer/verify-gmail fetch (constantly true) (source copy) [(:id target)] %)
        before (verify nil)]
    (try
      (importer/publish! copy file)
      (through-desktop! file (source copy) (partial correction! *origin* target))
      (is (= ["Final text"] (mapv (comp str/trim :text)
                                  (:messages (importer/gmail (google/gmail-token-reader customer) customer "INBOX")))))
      (let [after (verify (:cursor before))
            latest (filter #(= (:thread target) (:thread %)) (:messages (inbox)))]
        (is (not= (:cursor before) (:cursor after)))
        (is (= (:messages before) (:messages after)))
        (is (= ["Thursday instead" "Private agenda"] (mapv (comp str/trim :text) latest)))
        (is (thrown? clojure.lang.ExceptionInfo (importer/reply-headers (source copy) fetch target))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(defn -main [port]
  (let [workspace (t/run-tests 'is.simm.desktop.workspace-google-test)
        result (with-gmail port #(t/run-tests 'is.simm.desktop.google-test))]
    (System/exit (if (and (t/successful? workspace) (t/successful? result)) 0 1))))
