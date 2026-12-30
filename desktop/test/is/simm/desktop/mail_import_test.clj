(ns is.simm.desktop.mail-import-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [is.simm.desktop.google-read :as google]
            [clojure.test :as t :refer [deftest is]]
            [is.simm.desktop.mail-import :as mi]
            [is.simm.desktop.mail-send :as send]
            [is.simm.desktop.mail-format :as fmt]
            [jsonista.core :as json]
            [org.replikativ.briefkasten.blob :as blob]
            [org.replikativ.briefkasten.core :as bk]
            [org.replikativ.briefkasten.store :as store])
  (:import [java.nio.file Files]
           [java.util Base64]))

(def address "ada@example.invalid")
(def userinfo {:sub "provider-identity-1" :email address :email_verified true})
(defn- identity-reply [path]
  (case path
    "/v1/userinfo" userinfo
    "/gmail/v1/users/me/profile" {:emailAddress address :historyId "10"}
    "/gmail/v1/users/me/history" {:historyId "10"}))

(def account-key (google/gmail-account (fn [path _ _] (json/write-value-as-bytes (identity-reply path))) address))

(def raw (.getBytes (str "From: Bob <bob@example.invalid>\r\nSubject: Check\r\nMessage-ID: <one@test>\r\n"
                         "MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=test\r\n\r\n"
                         "--test\r\nContent-Type: text/html\r\n\r\n<b>Hello</b><img src='https://example.invalid/'>\r\n"
                         "--test\r\nContent-Type: text/plain\r\nContent-Disposition: attachment; filename=note.txt\r\n\r\nHi\r\n"
                         "--test--\r\n") "UTF-8"))

(deftest gmail-account-continuity
  (let [root (.toFile (Files/createTempDirectory "gmail-owner" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (io/file root "copy.json")
        info (atom userinfo)
        listed (atom 0)
        after-list (atom nil)
        fetch (fn [path _ _]
                (json/write-value-as-bytes
                 (case path
                   "/v1/userinfo" @info
                   "/gmail/v1/users/me/profile" {:emailAddress address}
                   "/gmail/v1/users/me/messages" (do (swap! listed inc)
                                                     (when @after-list (reset! info @after-list))
                                                     {:messages []}))))
        refresh #(mi/refresh! "gmail" address "INBOX" "unused" file)]
    (try
      (with-redefs [google/gmail-reader (constantly fetch)]
        (refresh)
        (let [before (slurp file)
              replacement (assoc userinfo :sub "different-account")]
          (is (= account-key (:google-account (json/read-value before json/keyword-keys-object-mapper))))
          (is (not (str/includes? before (:sub userinfo))))
          (doseq [invalid [replacement (dissoc userinfo :sub) (assoc userinfo :sub "")
                           (assoc userinfo :email_verified false) (assoc userinfo :email "other@example.invalid")
                           (assoc userinfo :iss "https://other.invalid")]]
            (reset! info invalid)
            (is (thrown? clojure.lang.ExceptionInfo (refresh))))
          (is (= 1 @listed) "Check identity before listing or looking up cached bodies")
          (reset! info userinfo)
          (reset! after-list replacement)
          (is (thrown? clojure.lang.ExceptionInfo (refresh)))
          (is (= 2 @listed))
          (is (= before (slurp file)))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest gmail-verifies-the-exact-selection
  (let [source {:provider "gmail" :address address :folder "INBOX" :google-account account-key}
        calls (atom [])
        change (atom nil)
        fetch (fn [path params _]
                (json/write-value-as-bytes
                 (if (#{"/v1/userinfo" "/gmail/v1/users/me/profile" "/gmail/v1/users/me/history"} path)
                   (identity-reply path)
                   (let [id (last (str/split path #"/"))
                         calls (swap! calls conj [id (:format params)])]
                     (merge {:id id :threadId "pair" :labelIds ["INBOX"]}
                            (when (= "raw" (:format params))
                              {:internalDate "123" :raw (.encodeToString (Base64/getUrlEncoder) raw)})
                            (get @change (count calls)))))))
        verify #(mi/verify-gmail fetch (constantly true) source ["a" "b"] nil)]
    (let [rows (:messages (verify))]
      (is (= ["a" "b"] (mapv :id rows)))
      (is (= ["Hello" "Hello"] (mapv :text rows)))
      (is (not-any? :attachments rows))
      (is (= [["a" "minimal"] ["a" "raw"] ["b" "minimal"] ["b" "raw"]
              ["a" "minimal"] ["b" "minimal"]] @calls)))
    (let [allowed (atom true)
          withdrawn (fn [& args] (reset! allowed false) (apply fetch args))]
      (reset! calls [])
      (is (thrown? clojure.lang.ExceptionInfo
                   (mi/verify-gmail withdrawn #(deref allowed) source ["a"] nil)))
      (is (empty? @calls)))
    (doseq [bad [{1 {:labelIds []}} {2 {:threadId "moved"}} {3 {:id "wrong"}}
                 {4 {:labelIds ["SENT"]}} {5 {:labelIds []}} {6 {:threadId "regrouped"}}]]
      (reset! calls [])
      (reset! change bad)
      (is (thrown? clojure.lang.ExceptionInfo (verify))))
    (reset! change {1 {:labelIds ["DRAFT"]}})
    (reset! calls [])
    (is (thrown? clojure.lang.ExceptionInfo
                 (mi/verify-gmail fetch (constantly true) (-> source (dissoc :folder) (assoc :account true)) ["a"] nil)))
    (is (= [["a" "minimal"]] @calls))
    (reset! calls [])
    (is (thrown? clojure.lang.ExceptionInfo (mi/verify-gmail fetch (constantly true) source ["a" "a"] nil)))
    (is (thrown? clojure.lang.ExceptionInfo (mi/verify-gmail fetch (constantly true) (assoc source :google-account (str (random-uuid))) ["a"] nil)))
    (is (empty? @calls))))

(deftest gmail-history-follows-the-selection
  (let [source {:provider "gmail" :address address :folder "INBOX" :google-account account-key}
        account (-> source (dissoc :folder) (assoc :account true))
        pages (atom {})
        calls (atom [])
        profile (atom "100")
        fetch (fn [path params _]
                (json/write-value-as-bytes
                 (case path
                   "/v1/userinfo" userinfo
                   "/gmail/v1/users/me/profile" {:emailAddress address :historyId @profile}
                   "/gmail/v1/users/me/messages/a"
                   (do (reset! profile "134")
                       {:id "a" :threadId "pair" :labelIds ["INBOX"] :internalDate "123"
                        :raw (.encodeToString (Base64/getUrlEncoder) raw)})
                   "/gmail/v1/users/me/history"
                   (do (swap! calls conj [(:startHistoryId params) (:pageToken params)])
                       (is (not (contains? params :labelId)))
                       (or (get @pages (:pageToken params)) (google/check false :unavailable))))))
        verify #(mi/verify-gmail fetch (constantly true) %1 ["a"] %2)
        selected {:id "a"}
        change (fn [label] {:message selected :labelIds [label]})
        first-page {:historyId "134" :nextPageToken "more"
                    :history [{:id "107" :messagesDeleted [{:message {:id "other"}}]}]}
        last-page {:historyId "134" :history [{:id "134" :messages [selected]
                                               :labelsRemoved [(change "UNREAD")]}]}]
    (reset! pages {nil first-page "more" last-page})
    (is (= "134" (:cursor (verify source nil))))
    (is (= [["100" nil] ["100" "more"]] @calls))
    (reset! calls [])
    (reset! pages {nil {:historyId "134"}})
    (is (= "134" (:cursor (verify source "134"))))
    (is (= [["134" nil]] @calls))
    ;; The message currently has INBOX on every read, even after a round trip.
    (reset! pages {nil first-page "more" {:historyId "134"
                                          :history [{:id "112" :labelsRemoved [(change "INBOX")]}
                                                    {:id "134" :labelsAdded [(change "INBOX")]}]}})
    (is (thrown? clojure.lang.ExceptionInfo (verify source "100")))
    (is (= "134" (:cursor (verify account "100"))))
    (doseq [label ["DRAFT" "SPAM" "TRASH"]]
      (reset! pages {nil {:historyId "134" :history [{:id "121" :labelsAdded [(change label)]}
                                                     {:id "134" :labelsRemoved [(change label)]}]}})
      (is (thrown? clojure.lang.ExceptionInfo (verify account "100"))))
    (doseq [record [{:messagesDeleted [{:message selected}]} {:messagesAdded [{:message selected}]}
                    {:messages [selected]} {:labelsRemoved [{:message selected}]}
                    {:messagesDeleted [{}]} {:labelsAdded "bad"}]]
      (reset! pages {nil {:historyId "134" :history [(assoc record :id "127")]}})
      (is (thrown? clojure.lang.ExceptionInfo (verify source "100"))))
    (doseq [bad [{} {nil first-page} {nil first-page "more" (assoc last-page :nextPageToken "more")}
                 {nil {:historyId "134" :nextPageToken ""}} {nil {:historyId "133"}}
                 {nil (assoc first-page :historyId "140") "more" last-page}
                 {nil {:historyId "134" :history nil}} {nil (dissoc last-page :historyId)}
                 {nil first-page "more" (assoc-in last-page [:history 0 :id] "107")}
                 {nil (assoc-in last-page [:history 0 :id] "145")}]]
      (reset! pages bad)
      (is (thrown? clojure.lang.ExceptionInfo (verify source "100"))))
    (reset! calls [])
    (reset! pages (into {} (for [i (range 17)]
                             [(when (pos? i) (str i)) {:historyId "134" :nextPageToken (str (inc i))}])))
    (is (thrown? clojure.lang.ExceptionInfo (verify source "100")))
    (is (= 16 (count @calls)))
    (reset! pages {nil last-page})
    (doseq [cursor ["135" "0" "-1" "01" 100 "bad"]]
      (is (thrown? clojure.lang.ExceptionInfo (verify source cursor))))))

(deftest gmail-reads-only-the-selected-label
  (let [fetch (fn [path params _]
                (json/write-value-as-bytes
                 (case path
                   ("/v1/userinfo" "/gmail/v1/users/me/profile") (identity-reply path)
                   "/gmail/v1/users/me/messages"
                   (do (is (= {:labelIds "INBOX" :maxResults 50} params))
                       {:messages [{:id "a"} {:id "b"}]})
                   "/gmail/v1/users/me/messages/a"
                   (do (is (= {:format "raw"} params))
                       {:id "a" :threadId "pair" :labelIds ["INBOX"] :internalDate "123"
                        :raw (.encodeToString (Base64/getUrlEncoder) raw)})
                   "/gmail/v1/users/me/messages/b" {:id "b" :labelIds ["SPAM"]})))
        snapshot (mi/gmail fetch address "INBOX")
        [m :as messages] (:messages snapshot)]
    (is (thrown? Exception (mi/gmail fetch "someone@example.invalid" "INBOX")))
    (is (:partial snapshot))
    (is (= 1 (count messages)))
    (is (= ["pair" 123 "Hello"] ((juxt :thread :date :text) m)))
    (is (= [{:name "note.txt" :data "SGk="}] (:attachments m)))
    (is (nil? (mi/parse-message "large" nil nil (byte-array (inc mi/raw-limit)))))
    (with-redefs [fmt/max-attachment 1]
      (let [truncated (mi/parse-message "small" nil nil raw)]
        (is (:partial truncated))
        (is (= [{:name "note.txt"}] (:attachments truncated)))))))

(deftest gmail-account-is-an-explicit-separate-copy
  (let [root (.toFile (Files/createTempDirectory "gmail-account" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (io/file root "account.json")
        labels (atom {"a" ["SENT"] "b" [] "c" ["DRAFT"] "d" ["TRASH"] "e" ["SPAM"]})
        fetch (fn [path params _]
                (json/write-value-as-bytes
                 (case path
                   ("/v1/userinfo" "/gmail/v1/users/me/profile") (identity-reply path)
                   "/gmail/v1/users/me/messages"
                   (do (is (= {:includeSpamTrash false :q "-in:drafts" :maxResults 50} params))
                       {:messages (mapv #(hash-map :id %) (sort (keys @labels))) :nextPageToken "more"})
                   (let [id (last (str/split path #"/"))]
                     (cond-> {:id id :threadId "pair" :labelIds (get @labels id)}
                       (= "raw" (:format params))
                       (assoc :internalDate "123" :raw (.encodeToString (Base64/getUrlEncoder) raw)))))))
        account {:address address :provider "gmail" :google-account account-key :account true :file (str file)}
        refresh #(mi/refresh! "gmail-account" address "--all-mail" "unused" file)]
    (try
      (with-redefs [google/gmail-reader (constantly fetch)]
        (is (thrown? Exception (mi/gmail fetch address nil)))
        (is (thrown? Exception (mi/refresh! "gmail-account" address "INBOX" "unused" file)))
        (is (= {:count 2 :partial true} (refresh)))
        (is (= ["a" "b"] (mapv :id (:messages (fmt/read-copy account)))))
        (is (thrown? Exception (fmt/read-copy (assoc account :folder "INBOX"))))
        (is (thrown? Exception (mi/gmail fetch address "INBOX" file)))
        (swap! labels assoc "a" ["TRASH"])
        (is (= {:count 1 :partial true} (refresh)))
        (is (= ["b"] (mapv :id (:messages (fmt/read-copy account)))))
        (mi/publish! {:address address :provider "gmail" :google-account account-key :folder "INBOX" :observed 1 :messages []} file)
        (is (thrown? Exception (refresh))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest export-existing-mirror
  (let [root (.toFile (Files/createTempDirectory "test-mail" (make-array java.nio.file.attribute.FileAttribute 0)))
        output (io/file root "copy.json")]
    (try
      (let [{:keys [conn content-store] :as handle}
            (bk/create-account! {:id :test :email address :data-path (str root)
                                 :imap {:host "test.invalid" :user "demo" :port 993 :pass "demo"}})]
        (try
          (let [eid (store/get-or-create-folder! conn :test "INBOX")
                reply (.getBytes "In-Reply-To: <one@test>\r\nSubject: Re: Check\r\n\r\nThanks" "UTF-8")]
            (store/store-messages! conn eid [{:uid 1 :raw-blob (blob/put-bytes! content-store raw)}
                                             {:uid 2 :raw-blob (blob/put-bytes! content-store reply)}
                                             {:uid 3 :flags [:deleted] :raw-blob (blob/put-bytes! content-store raw)}])
            (store/update-folder-sync-state! conn eid {:uidvalidity 99})
            (let [large (store/get-or-create-folder! conn :test "Orders")
                  cid (blob/put-bytes! content-store raw)]
              (store/store-messages! conn large (mapv #(hash-map :uid % :raw-blob cid) (range 1 54)))
              (store/update-folder-sync-state! conn large {:uidvalidity 8})))
          (finally (bk/close! handle))))
      (with-redefs [blob/open-stream (fn [& _] (is false "must check address before reading blobs"))]
        (is (thrown? Exception (mi/briefkasten "test" "INBOX" (str root) "another@example.invalid"))))
      (let [source {:address address :folder "Orders" :provider "briefkasten" :window 52}]
        (is (= {:count 52 :partial true}
               (mi/refresh-mirror! {:name "test" :directory (str root)} source output (fn [_ move!] (move!)))))
        (is (= 52 (count (:messages (fmt/read-copy (assoc source :file output)))))))
      (let [snapshot (mi/briefkasten "test" "INBOX" (str root))]
        (mi/publish! snapshot output)
        (is (thrown? Exception (mi/publish! (assoc snapshot :messages [{}]) output)))
        (is (= snapshot (json/read-value (slurp output) json/keyword-keys-object-mapper)))
        (is (= address (:address snapshot)))
        (is (= #{"99/1" "99/2"} (set (map :id (:messages snapshot)))))
        (is (= 1 (count (set (map :thread (:messages snapshot))))))
        (is (= "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString
                            (Files/getPosixFilePermissions (.toPath output) (make-array java.nio.file.LinkOption 0))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest gmail-rechecks-the-selected-window-before-reusing-bodies
  (let [root (.toFile (Files/createTempDirectory "gmail-window" (make-array java.nio.file.attribute.FileAttribute 0)))
        output (io/file root "copy.json")
        listed (atom ["a" "b"])
        labels (atom {"a" ["INBOX"] "b" ["INBOX"] "c" ["INBOX"]})
        calls (atom [])
        fetch (fn [path params _]
                (json/write-value-as-bytes
                 (case path
                   ("/v1/userinfo" "/gmail/v1/users/me/profile") (identity-reply path)
                   "/gmail/v1/users/me/messages"
                   (do (is (= "INBOX" (:labelIds params)))
                       {:messages (mapv #(hash-map :id %) @listed)})
                   (let [id (last (str/split path #"/"))]
                     (swap! calls conj [id (:format params)])
                     (cond-> {:id id :labelIds (get @labels id) :threadId "pair"}
                       (= "raw" (:format params))
                       (assoc :internalDate "123" :raw (.encodeToString (Base64/getUrlEncoder) raw)))))))
        refresh #(mi/refresh! "gmail" address "INBOX" "unused" output)
        read-copy #(json/read-value (slurp output) json/keyword-keys-object-mapper)]
    (try
      (with-redefs [google/gmail-reader (constantly fetch)]
        (is (= {:count 2 :partial false} (refresh)))
        (is (= [["a" "raw"] ["b" "raw"]] @calls))
        (let [before (:messages (read-copy))]
          (reset! calls [])
          (refresh)
          (is (= [["a" "minimal"] ["b" "minimal"]] @calls))
          (is (= before (:messages (read-copy)))))
        ;; One ID drops out of the listing and another loses the label
        ;; between list and get. Neither cached body survives.
        (reset! calls [])
        (reset! listed ["b" "c"])
        (swap! labels assoc "b" ["TRASH"])
        (is (= {:count 1 :partial true} (refresh)))
        (is (= [["b" "minimal"] ["c" "raw"]] @calls))
        (is (= ["c"] (mapv :id (:messages (read-copy)))))
        (let [previous (slurp output)]
          (is (thrown? Exception (mi/gmail fetch address "OTHER" output)))
          (reset! listed ["c" "c"])
          (is (thrown? Exception (refresh)))
          (with-open [file (java.io.RandomAccessFile. (str output ".lock") "rw")
                      lock (.lock (.getChannel file))]
            (is (thrown? java.nio.channels.OverlappingFileLockException (refresh))))
          (is (= previous (slurp output))))
        (reset! listed [])
        (is (= {:count 0 :partial false} (refresh)))
        (is (empty? (:messages (read-copy)))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest incomplete-mirror-and-missing-or-changed-content-cannot-publish
  (let [root (.toFile (Files/createTempDirectory "imap-recovery" (make-array java.nio.file.attribute.FileAttribute 0)))
        {:keys [conn content-store] :as account}
        (bk/create-account! {:id :test :email address :data-path (str root)
                             :imap {:host "test.invalid" :user "demo" :port 993 :pass "demo"}})]
    (try
      (let [folder (store/get-or-create-folder! conn :test "INBOX")
            cid (blob/put-bytes! content-store raw)
            file (io/file root "blobs" (str cid))
            read-folder #(mi/mirror @conn content-store :test "INBOX")]
        (store/store-messages! conn folder [{:uid 1 :raw-blob cid}])
        (is (thrown? Exception (read-folder)))
        (store/update-folder-sync-state! conn folder {:uidvalidity 99})
        (let [old (first (:messages (read-folder)))]
          (is (= "99/1" (:id old)))
          (store/update-folder-sync-state! conn folder {:uidvalidity 100})
          (let [new (first (:messages (read-folder)))]
            (is (= "100/1" (:id new)))
            (is (not= (:thread old) (:thread new)))))
        (d/transact conn [[:db/add folder :mail.folder/unindexed 1]])
        (is (thrown? Exception (read-folder)))
        (d/transact conn [[:db/retract folder :mail.folder/unindexed 1]])
        (spit file "invalid")
        (is (thrown? Exception (read-folder)))
        (io/delete-file file)
        (is (thrown? Exception (read-folder)))
        (blob/put-bytes! content-store raw)
        (is (= "Hello" (get-in (read-folder) [:messages 0 :text]))))
      (finally (bk/close! account)
               (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest incremental-private-window
  (let [root (.toFile (Files/createTempDirectory "gmail-pages" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (io/file root "copy.json")
        source {:address address :google-account account-key :folder "INBOX" :provider "gmail" :window 52}
        ids (atom (mapv str (range 52)))
        cursor (atom "10")
        stale (atom nil)
        removed (atom #{})
        reads (atom [])
        history (atom [])
        fetch (fn [path params _]
                (json/write-value-as-bytes
                 (case path
                   "/v1/userinfo" userinfo
                   "/gmail/v1/users/me/profile" {:emailAddress address :historyId @cursor}
                   "/gmail/v1/users/me/messages"
                   (let [{:keys [pageToken maxResults labelIds]} params
                         offset (if pageToken 50 0)]
                     (is (= "INBOX" labelIds))
                     (is (= (if pageToken 2 50) maxResults))
                     (cond-> {:messages (mapv #(hash-map :id % :threadId "pair")
                                              (take maxResults (drop offset @ids)))}
                       (> (count @ids) (+ offset maxResults)) (assoc :nextPageToken "more")))
                   "/gmail/v1/users/me/history"
                   (do (swap! history conj (select-keys params [:startHistoryId :pageToken]))
                       (when @stale (throw (ex-info "History unavailable" {:reason @stale})))
                       (case (:startHistoryId params)
                         "10" (if (:pageToken params)
                                {:historyId "22" :history [{:id "22" :labelsRemoved [{:message {:id "3"}}]}]}
                                {:historyId "22" :history [{:id "14" :messages [{:id "2"}]}] :nextPageToken "last"})
                         {:historyId @cursor}))
                   (let [id (last (str/split path #"/"))]
                     (swap! reads conj [id (:format params)])
                     (cond-> {:id id :threadId "pair" :labelIds (if (@removed id) [] ["INBOX"])}
                       (= "raw" (:format params))
                       (assoc :internalDate "123" :raw (.encodeToString (Base64/getUrlEncoder) raw)))))))
        refresh #(mi/refresh-gmail! fetch source file (fn [_ move!] (move!)))
        copy #(fmt/read-copy (assoc source :file file))]
    (try
      (doseq [bad [0 201 nil "200" 99.5]]
        (is (thrown? Exception (fmt/selection! (assoc source :window bad)))))
      (is (= {:count 52 :partial false} (refresh)))
      (is (= 52 (count @reads)))
      (is (= "10" (:history-id (copy))))
      (is (thrown? Exception (fmt/read-copy (assoc (dissoc source :window) :file file))))
      (reset! reads [])
      (reset! cursor "20")
      (swap! ids #(into ["new"] (subvec % 1)))
      (reset! removed #{"3"})
      (is (= {:count 51 :partial true} (refresh)))
      (is (= [["new" "raw"] ["2" "minimal"] ["3" "minimal"]] @reads))
      (is (= [nil "last"] (mapv :pageToken @history)))
      (is (= "20" (:history-id (copy))))
      (is (not-any? #{"0" "3"} (map :id (:messages (copy)))))
      (reset! reads [])
      (reset! cursor "25")
      (swap! ids #(filterv (complement @removed) %))
      (is (= {:count 51 :partial false} (refresh)))
      (is (= "20" (:startHistoryId (last @history))))
      (is (empty? @reads))
      (doseq [reason [:expired-history :limit]]
        (reset! stale reason)
        (reset! reads [])
        (is (= {:count 51 :partial false} (refresh)))
        (is (= 51 (count @reads)))
        (is (every? #(= "minimal" (second %)) @reads)))
      (let [before (slurp file)]
        (swap! ids conj "new")
        (is (thrown? Exception (refresh)))
        (is (= before (slurp file))))
      (let [small (dissoc source :window)]
        (is (= {:count 50 :partial true} (mi/refresh-gmail! fetch small file (fn [_ move!] (move!)))))
        (is (= 50 (count (:messages (fmt/read-copy (assoc small :file file)))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest refresh-a-pinned-window
  (let [root (.toFile (Files/createTempDirectory "gmail-refresh" (make-array java.nio.file.attribute.FileAttribute 0)))
        file (io/file root "copy.json")
        source {:address address :google-account account-key :account true :provider "gmail"}
        lists (atom [])
        fetch (fn [path params _]
                (json/write-value-as-bytes
                 (if (= path "/gmail/v1/users/me/messages")
                   (do (swap! lists conj params) {:messages [] :nextPageToken "more"})
                   (identity-reply path))))
        publish (fn [_ move!] (move!))]
    (try
      (is (thrown? Exception (mi/refresh-gmail! fetch (assoc source :google-account (str (random-uuid))) file publish)))
      (is (empty? @lists))
      (is (not (.exists file)))
      (is (= {:count 0 :partial true} (mi/refresh-gmail! fetch source file publish)))
      (is (= [{:includeSpamTrash false :q "-in:drafts" :maxResults 50}] @lists))
      (is (:partial? (fmt/read-copy (assoc source :file file))))
      (let [prior (slurp file)
            reject (fn [tmp _]
                     (is (.isFile tmp))
                     (is (thrown? Exception (mi/refresh-gmail! fetch source file publish)))
                     (fmt/check false))]
        (is (thrown? Exception (mi/refresh-gmail! fetch source file reject)))
        (is (= prior (slurp file)))
        (is (= #{"copy.json" "copy.json.lock"} (set (.list root)))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))

(deftest reply-target-and-envelope
  (let [raw (.getBytes (str "References: <private@prior>\r\n" (String. ^bytes raw "UTF-8")) "UTF-8")
        target {:id "a" :threadId "t" :internalDate "123"}
        earlier (assoc target :id "prior" :internalDate "122")
        thread (atom {:id "t" :messages [target earlier]})
        fetch (fn [path params _]
                (json/write-value-as-bytes
                 (case path
                   "/gmail/v1/users/me/messages/a"
                   (assoc target :labelIds ["INBOX"] :raw (.encodeToString (Base64/getUrlEncoder) raw))
                   "/gmail/v1/users/me/threads/t"
                   (do (is (= "id,messages(id,threadId,internalDate)" (:fields params))) @thread)
                   (identity-reply path))))
        offer {:address address :google-account account-key :folder "INBOX" :provider "gmail"}
        expected (fmt/text-message (mi/parse-message "a" "t" 123 raw))
        headers (mi/reply-headers offer fetch expected)
        envelope {:from address :to "bob@example.invalid" :subject "Check" :text "Ça va ?"}
        build #(send/message (javax.mail.Session/getInstance (java.util.Properties.)) % headers)
        msg (build envelope)]
    (is (= {:parent "<one@test>"} headers))
    (is (= "<one@test>" (.getHeader msg "In-Reply-To" " ")))
    (is (= "<one@test>" (.getHeader msg "References" " ")))
    (is (= ["bob@example.invalid"] (mapv str (.getAllRecipients msg))))
    (is (re-matches #"<[0-9a-f-]+@example[.]invalid>" (.getMessageID msg)))
    (let [submitted (atom false)
          transport (proxy [com.sun.mail.smtp.SMTPTransport] [(javax.mail.Session/getInstance (java.util.Properties.)) nil]
                      (supportsExtension [_] false)
                      (sendMessage [_ _] (reset! submitted true)))]
      (is (thrown? clojure.lang.ExceptionInfo (#'send/submit! transport msg)))
      (is (false? @submitted)))
    (is (= "Check" (.getSubject msg)))
    (is (= "Ça va ?" (.getContent msg)))
    (is (thrown? Exception (build (assoc envelope :subject "Check\r\nBcc: bob@example.invalid"))))
    (doseq [change [{:subject "Edited"} {:thread "other"} {:text "Different body"}]]
      (is (thrown? Exception (mi/reply-headers offer fetch (merge expected change)))))
    (is (thrown? Exception (mi/reply-headers (assoc offer :folder "SENT") fetch expected)))
    (let [unavailable (fn [path params limit]
                        (if (= path "/gmail/v1/users/me/threads/t")
                          (throw (java.net.SocketTimeoutException.))
                          (fetch path params limit)))]
      (is (= :thread-changed (try (mi/reply-headers offer unavailable expected)
                                 (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))
    (doseq [invalid [(assoc @thread :id "wrong")
                     {:id "t" :messages [earlier]}
                     {:id "t" :messages [target target]}
                     {:id "t" :messages [(assoc target :internalDate "124")]}]]
      (reset! thread invalid)
      (is (thrown? Exception (mi/reply-headers offer fetch expected))))
    (doseq [other [(assoc earlier :internalDate "124") (assoc earlier :internalDate "123")
                   (dissoc earlier :internalDate) (assoc earlier :threadId "wrong")]]
      (reset! thread {:id "t" :messages [other target]})
      (is (thrown? Exception (mi/reply-headers offer fetch expected))))))

(defn -main []
  (let [{:keys [fail error]} (t/run-tests 'is.simm.desktop.mail-import-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
