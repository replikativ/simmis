(ns is.simm.rooms.host
  "Simmis examples select the source and resident identity. The caller
   supplies explicit operations for local and funded work."
  (:require [clojure.java.io :as io]))

(defn source [program]
  (slurp (io/resource (str "is/simm/rooms/" (name program) ".clj"))))

(defn resident [program source handlers preference]
  {:source source :preference preference
   :grant {:room program :actor :resident :operations handlers}})
