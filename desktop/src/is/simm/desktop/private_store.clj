(ns is.simm.desktop.private-store
  "One host-local encrypted value, replaced atomically under the host fence."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [is.simm.desktop.sealed :as sealed])
  (:import [java.nio.file Files StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute PosixFilePermissions]
           [java.nio.channels FileChannel]))

(defn snapshot [root key name purpose]
  (let [target (io/file root name)
        path (.toPath target)
        parent (.getParent path)]
    {:read! #(when (.exists target)
               (edn/read-string (String. ^bytes (sealed/open-bytes key purpose (slurp target)) "UTF-8")))
     :write! (fn [state]
               (if (nil? state)
                 (Files/deleteIfExists path)
                 (let [data (sealed/seal key purpose
                              (binding [*print-length* nil *print-level* nil] (pr-str state)))
                       temp (Files/createTempFile parent ".snapshot-" ".tmp"
                              (into-array java.nio.file.attribute.FileAttribute
                                [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))]))]
                   (try
                     (with-open [out (java.io.FileOutputStream. (.toFile temp))]
                       (.write out (.getBytes ^String data "UTF-8"))
                       (.sync (.getFD out)))
                     (Files/move temp path (into-array java.nio.file.CopyOption
                                             [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
                     (finally (Files/deleteIfExists temp)))))
               (with-open [dir (FileChannel/open parent (into-array java.nio.file.OpenOption [StandardOpenOption/READ]))]
                 (.force dir true)))}))

(defn mail-store [{:keys [mail-root mail-key organization-id]} kind id]
  (when-not (and mail-root mail-key organization-id)
    (throw (ex-info "Mail automation needs SIMMIS_CREDENTIAL_KEY_FILE" {})))
  (snapshot mail-root mail-key (str "mail-" kind "-" id ".sealed")
            (str "mail/" kind "/v1/" organization-id "/" id)))

(defn credential [path]
  (let [f (io/file path)
        p (.toPath f)
        links (make-array java.nio.file.LinkOption 0)]
    (when-not (and (.isAbsolute f) (.isFile f) (not (Files/isSymbolicLink p))
                   (= (Files/getOwner p links) (Files/getOwner (.toPath (io/file "/proc/self")) links))
                   (#{"rw-------" "r--------"} (PosixFilePermissions/toString (Files/getPosixFilePermissions p links)))
                   (< 0 (.length f) 32768))
      (throw (ex-info "Use a private host credential file" {})))
    (edn/read-string (slurp f))))
