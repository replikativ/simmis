(ns is.simm.desktop.bot-token
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption OpenOption]
           [java.nio.file.attribute PosixFilePermissions]))

(defn read-token [token-file]
  (let [path (.toPath (io/file token-file))
        links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS])]
    (when (and (Files/isRegularFile path links)
               (= (Files/getOwner (.toPath (io/file "/proc/self")) (make-array LinkOption 0))
                  (Files/getOwner path links))
               (#{"rw-------" "r--------"} (PosixFilePermissions/toString (Files/getPosixFilePermissions path links))))
      (with-open [in (Files/newInputStream path (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
        (let [data (.readNBytes in 513)]
          (when (<= (alength data) 512)
            (str/trim (String. data "US-ASCII"))))))))
