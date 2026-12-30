(ns is.simm.desktop.account-mail
  "What Simmis itself writes to a person about their account. Without a mail account of its own it
   puts the message into a private folder of the server."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.private-store :as private]
            [replikativ.logging :as log])
  (:import [com.sun.mail.smtp SMTPTransport]
           [java.nio.file CopyOption Files OpenOption StandardCopyOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.util Properties]
           [javax.mail Message$RecipientType Session]
           [javax.mail.internet InternetAddress MimeMessage]))

(defn configuration
  "The mail account from a private EDN file, or nil without one."
  [file]
  (when file
    (let [{:keys [host port username password from] :as config} (private/credential file)]
      (when-not (and (= #{:host :port :username :password :from} (set (keys config)))
                     (every? #(and (string? %) (not (str/blank? %)) (not (re-find #"[\r\n]" %))) [host username password from])
                     (int? port) (< 0 port 65536))
        (throw (ex-info "SIMMIS_SMTP_FILE needs :host, :port, :username, :password and :from" {})))
      (InternetAddress. ^String from true)
      config)))

(defn- message ^MimeMessage [session from {:keys [to subject text]}]
  (doto (MimeMessage. ^Session session)
    (.setFrom (InternetAddress. ^String from true))
    (.setRecipient Message$RecipientType/TO (InternetAddress. ^String to true))
    (.setSubject ^String subject "UTF-8")
    (.setText ^String text "UTF-8")
    ;; So that no absence notice answers it
    (.setHeader "Auto-Submitted" "auto-generated")
    (.saveChanges)))

(defn- submit! [{:keys [host port username password from]} mail]
  ;; Port 465 is encrypted from the start. Any other has to become so before the password is sent.
  (let [protocol (if (= 465 port) "smtps" "smtp")
        session (Session/getInstance
                  (doto (Properties.)
                    (.putAll (update-keys {"auth" "true" "ssl.checkserveridentity" "true"
                                           "starttls.enable" "true" "starttls.required" (str (= "smtp" protocol))
                                           "connectiontimeout" "10000" "timeout" "20000" "writetimeout" "20000"}
                                          #(str "mail." protocol "." %)))))
        mail (message session from mail)]
    (with-open [^SMTPTransport transport (.getTransport session protocol)]
      (.connect transport host (int port) username password)
      (.sendMessage transport mail (.getAllRecipients mail)))))

(defn- private-to [mode]
  (into-array FileAttribute [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString mode))]))

(defn- keep!
  "One file per person, replaced as a whole. The hash keeps apart addresses that look the same as a file name."
  [folder {:keys [to subject text]}]
  (let [dir (Files/createDirectories (.toPath (io/file folder)) (private-to "rwx------"))
        file (str (str/replace to #"[^A-Za-z0-9@.+_-]" "_") "-" (subs (organization/digest to) 0 8) ".txt")
        temp (Files/createTempFile dir ".mail-" ".tmp" (private-to "rw-------"))]
    (try
      (Files/writeString temp (str "To: " to "\nSubject: " subject "\n\n" text) (make-array OpenOption 0))
      (Files/move temp (.resolve dir ^String file)
                  (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
      (finally (Files/deleteIfExists temp)))))

(defn service
  "Where messages go: `:mail` or, without an account to send from, the `:server`."
  [folder config]
  {:to (if config :mail :server)
   :send! (if config (partial submit! config) (partial keep! folder))})

(defn send!
  "Send without anyone waiting for it, so that a reply does not reveal by its timing who has an account."
  [{:keys [send!]} mail]
  (Thread/startVirtualThread
    #(try (send! mail)
          (catch Exception e
            ;; No address, since logs are read by others.
            (log/error ::not-sent "A message about an account was not sent" {:reason (class e)})))))
