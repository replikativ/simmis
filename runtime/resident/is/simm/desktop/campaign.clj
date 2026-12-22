(ns is.simm.desktop.campaign
  "Optional warehouse example. Only a classpath with the campaign fixture
   can advertise new plans. Historical decisions carry their own evidence."
  (:require [clojure.java.io :as io]
            [jsonista.core :as json]))

(def study
  (delay
    (when-let [resource (io/resource "campaign/warehouse.json")]
      (json/read-value resource (json/object-mapper {:decode-key-fn true})))))

(defn evidence [report {:keys [scenario budget study-id]}]
  (when (= study-id (:sha256 report))
    (first (for [s (:states report) :when (= scenario (:name s))
                 p (:plans s) :when (== budget (:budget p))]
             (assoc p :baseline (:reference-budget s) :draws (:draws report))))))
