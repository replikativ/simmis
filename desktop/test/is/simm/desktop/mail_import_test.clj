(ns is.simm.desktop.mail-import-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t :refer [deftest is]]
            [is.simm.desktop.mail-import :as mi]
            [is.simm.desktop.mail-format :as fmt]
            [jsonista.core :as json]
            [org.replikativ.briefkasten.blob :as blob]
            [org.replikativ.briefkasten.core :as bk]
            [org.replikativ.briefkasten.store :as store])
  (:import [java.nio.file Files]
           [java.util Base64]))

(def address "ada@example.invalid")
(def raw (.getBytes (str "From: Bob <bob@example.invalid>\r\nSubject: Check\r\nMessage-ID: <one@test>\r\n"
                         "MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=test\r\n\r\n"
                         "--test\r\nContent-Type: text/html\r\n\r\n<b>Hello</b><img src='https://example.invalid/'>\r\n"
                         "--test\r\nContent-Type: text/plain\r\nContent-Disposition: attachment; filename=note.txt\r\n\r\nHi\r\n"
                         "--test--\r\n") "UTF-8"))

(deftest gmail-reads-only-the-selected-label
  (let [fetch (fn [path params _]
                (json/write-value-as-bytes
                 (case path
                   "/gmail/v1/users/me/profile" {:emailAddress address}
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
            (store/update-folder-sync-state! conn eid {:uidvalidity 99}))
          (finally (bk/close! handle))))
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

(defn -main []
  (let [{:keys [fail error]} (t/run-tests 'is.simm.desktop.mail-import-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
