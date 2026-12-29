(ns is.simm.desktop.telegram-store
  "One private, replaceable snapshot. Neither file history nor the room journal
   sees credentials, participants or text. Only a completed pairing is durable."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [is.simm.desktop.sealed :as sealed])
  (:import [java.nio.file Files StandardCopyOption]
           [java.nio.file.attribute PosixFilePermissions]))

(defn store [root key organization-id]
  (when key
    (let [target (io/file root "telegram.sealed")
          purpose (str "telegram/v1/" organization-id)
          path (.toPath target)]
      {:managed? true :live? true :provider "Telegram"
       :now #(System/currentTimeMillis)
       :state (atom {:phase :empty})
       :read! #(when (.exists target)
                 (edn/read-string (String. ^bytes (sealed/open-bytes key purpose (slurp target)) "UTF-8")))
       :write! (fn [state]
                 (if (nil? state)
                   (Files/deleteIfExists path)
                   (let [temp (Files/createTempFile (.getParent path) ".telegram-" ".tmp"
                                (into-array java.nio.file.attribute.FileAttribute
                                  [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))]))
                         data (sealed/seal key purpose
                                (binding [*print-length* nil *print-level* nil]
                                  (pr-str (dissoc state :active? :lease :draft :working? :online?))))]
                     (try
                       (with-open [out (java.io.FileOutputStream. (.toFile temp))]
                         (.write out (.getBytes ^String data "UTF-8"))
                         (.sync (.getFD out)))
                       (Files/move temp path (into-array java.nio.file.CopyOption
                                               [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
                       (finally (Files/deleteIfExists temp))))))})))
