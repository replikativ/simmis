(ns is.simm.desktop.mail-send
  "Prepare one private reply. Only the returned function can submit it."
  (:require [clojure.string :as str]
            [is.simm.desktop.google-read :as google]
            [is.simm.desktop.mail-import :as importer]
            [is.simm.desktop.mail-format :refer [check]]
            [jsonista.core :as json])
  (:import [java.net HttpURLConnection URI]
           [java.util Properties Base64]
           [java.io ByteArrayOutputStream]
           [com.sun.mail.smtp SMTPTransport]
           [javax.mail Session Message$RecipientType]
           [javax.mail.internet MimeMessage InternetAddress]))

(defn message [session {:keys [from to subject text]} {:keys [parent]}]
  (check (every? #(and (string? %) (not (re-find #"[\r\n]" %))) [from to subject parent]))
  (doto (MimeMessage. ^Session session)
    (.setFrom (InternetAddress. ^String from true))
    (.setRecipient Message$RecipientType/TO (InternetAddress. ^String to true))
    (.setSubject subject "UTF-8")
    (.setText text "UTF-8")
    (.setHeader "In-Reply-To" parent)
    (.setHeader "References" parent)
    (.saveChanges)
    (.setHeader "Message-ID" (str "<" (random-uuid) "@" (last (str/split from #"@")) ">"))))

(defn- gmail-connection []
  (.openConnection (.toURL (URI. "https://gmail.googleapis.com/gmail/v1/users/me/messages/send"))))

(defn gmail! [token thread ^MimeMessage msg]
  (let [out (ByteArrayOutputStream.)
        _ (.writeTo msg out)
        data (json/write-value-as-bytes
              {:threadId thread :raw (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.toByteArray out))})
        ^HttpURLConnection conn (gmail-connection)]
    (try
      (doto conn
        (.setConnectTimeout 10000) (.setReadTimeout 20000)
        (.setInstanceFollowRedirects false) (.setUseCaches false)
        (.setRequestMethod "POST") (.setDoOutput true)
        (.setRequestProperty "Content-Type" "application/json")
        (.setRequestProperty "Authorization" (str "Bearer " token))
        (.setFixedLengthStreamingMode (alength data)))
      (with-open [stream (.getOutputStream conn)] (.write stream ^bytes data))
      (check (= 200 (.getResponseCode conn)))
      (with-open [in (.getInputStream conn)]
        (let [response (json/read-value (.readNBytes in 65536) json/keyword-keys-object-mapper)]
          (boolean (seq (:id response)))))
      (finally (.disconnect conn)))))

(defn- submit! [^SMTPTransport transport ^MimeMessage msg]
  ;; JavaMail can connect without authenticating when AUTH was absent.
  (check (.supportsExtension transport "AUTH"))
  (.sendMessage transport msg (.getAllRecipients msg))
  true)

(defn- smtp [{:keys [host port credential-file]} envelope headers]
  (let [{:keys [username password]} ((requiring-resolve 'is.simm.desktop.private-store/credential) credential-file)
        _ (check (and (every? #(and (string? %) (not (str/blank? %))) [username password host])
                      (pos-int? port) (< port 65536)))
        session (Session/getInstance (doto (Properties.)
                                       (.putAll {"mail.smtps.ssl.enable" "true"
                                                 "mail.smtps.ssl.checkserveridentity" "true"
                                                 "mail.smtps.auth" "true"
                                                 "mail.smtps.connectiontimeout" "10000"
                                                 "mail.smtps.timeout" "20000"
                                                 "mail.smtps.writetimeout" "20000"})))
        msg (message session envelope headers)]
    (fn []
      (let [transport (.getTransport session "smtps")]
        (try
          (.connect transport host (int port) username password)
          (submit! transport msg)
          (finally (try (.close transport) (catch Exception _ nil))))))))

(defn prepare! [{:keys [sync delivery provider google-account reader send-gmail!] :as offer} expected envelope allowed?]
  (let [fetch (when (= "gmail" provider)
                (or reader ((requiring-resolve 'is.simm.desktop.google-connection/standing-reader) (:credential-file sync) allowed?)))
        token (when (and (= :gmail (:via delivery)) (not send-gmail!))
                ((requiring-resolve 'is.simm.desktop.google-connection/standing-token) (:credential-file delivery)
                 ["openid" "email" "https://www.googleapis.com/auth/gmail.send"] allowed?))]
    (when (and (= :gmail (:via delivery)) (not send-gmail!))
      (check (and (seq token) (allowed?) (= google-account (google/identity-key (google/gmail-token-reader token) (:from envelope))))))
    ;; Last provider read before the host rechecks the review and claims the send.
    (let [headers (importer/reply-headers offer fetch expected)]
      (check (allowed?))
      (case (:via delivery)
        :smtp (smtp delivery envelope headers)
        :gmail (let [msg (message (Session/getInstance (Properties.)) envelope headers)]
                 #((or send-gmail! (partial gmail! token)) (:thread expected) msg))))))
