(ns is.simm.rooms.ownership-probe
  "Run two live JVMs against one temporary machine-fenced file store."
  (:require [clojure.java.io :as io]
            [datahike.api :as dh]
            [dvergr.room.ownership :as own]
            [is.simm.rooms.journal :as journal]))

(def workflow #uuid "67d0808a-fe85-46f3-b9b1-a250831a1a77")
(def basis #uuid "f843d8e2-6376-4838-8c3c-3f9344c29b06")
(def op #uuid "b3a04d63-7627-4cc2-a965-ef05c50eac60")

(defn- require! [condition message]
  (when-not condition (throw (ex-info message {}))))

(defn- wait-for! [root name]
  (let [marker (io/file root name)]
    (loop [n 1200]
      (when-not (.exists marker)
        (require! (pos? n) (str "Timed out waiting for " name))
        (Thread/sleep 100)
        (recur (dec n))))))

(defn- stale? [f]
  (try (f) false (catch Exception e (= ::own/stale (:type (ex-data e))))))

(defn- original! [root conn]
  (journal/install! conn)
  (own/install! conn)
  (let [ticket (own/acquire! conn workflow basis nil)
        desk {:conn conn :ticket ticket :workflow workflow}]
    (journal/append! desk {:position 1 :op :submit})
    (own/reserve! conn ticket op (random-uuid) (random-uuid))
    (own/admit! conn ticket op :charge)
    (spit (io/file root "ready") "")
    (wait-for! root "replaced")
    (require! (stale? #(own/admit! conn ticket op :dispatch)) "Stale dispatch admitted")
    (require! (stale? #(journal/append! desk {:position 2 :op :stale})) "Stale event admitted")
    (require! (stale? #(own/reserve! conn ticket (random-uuid) (random-uuid) (random-uuid)))
              "Stale attempt admitted")
    (own/release! conn ticket)
    (spit (io/file root "retired") "")))

(defn- successor! [root conn]
  (let [generation (own/active @conn workflow)
        _ (require! (uuid? generation) "Missing original owner")
        ticket (own/acquire! conn workflow basis generation)
        desk {:conn conn :ticket ticket :workflow workflow}]
    (require! (own/attempted? @conn op) "Missing original attempt")
    (spit (io/file root "replaced") "")
    (wait-for! root "retired")
    (journal/append! desk {:position 2 :op :replacement})
    (require! (= [:submit :replacement] (mapv :op (journal/events desk))) "Unexpected history")
    (own/release! conn ticket)))

(defn -main [role root]
  (let [config {:store {:backend :file :path (str root "/db") :id workflow}
                :writer {:backend :self :writer-ownership :shared :require-fencing :machine}
                :schema-flexibility :write :keep-history? true}
        original? (= "original" role)]
    (if original? (dh/create-database config) (wait-for! root "ready"))
    (let [conn (dh/connect config)]
      (try ((if original? original! successor!) root conn)
           (finally (dh/release conn))))
    (println "Ownership probe passed" role)
    (System/exit 0)))
