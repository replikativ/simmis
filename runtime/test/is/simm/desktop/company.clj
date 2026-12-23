(ns is.simm.desktop.company
  "Build an instance the way people do, through ordinary commands. Used by the
   scenarios and by any test that needs open rooms."
  (:require [clojure.java.io :as io]
            [datahike.api :as d]
            [dvergr.system.db :as system]
            [is.simm.desktop.instance :as instance]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]))

(defn id [] (str (random-uuid)))

(defn with-directory [f]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-company-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f root)
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(defn with-organization
  "An organization in memory with its first admin, whose id is `admin`."
  [admin f]
  (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (d/create-database config)
    (let [conn (d/connect config)]
      (try
        (d/transact conn system/schema)
        (organization/install! conn)
        (organization/bootstrap! conn {:id (parse-uuid admin) :home (random-uuid) :memory (random-uuid)
                                       :name "Ada Admin" :email "ada@example.invalid" :password-hash "set"})
        (f conn)
        (finally (d/release conn) (d/delete-database config))))))

(defn call!
  "Run a command that must succeed."
  [host actor op args]
  (let [reply (ops/invoke! host actor op args)]
    (when (or (nil? reply) (:error reply)) (throw (ex-info "Command refused" {:op op :args args :reply reply})))
    reply))

(defn do! [host actor op args] (call! host actor op (merge {:command (id)} args)))
(defn refused [host actor op args] (:error (ops/invoke! host actor op (merge {:command (id)} args))))

(defn add-person! [host admin name]
  (get-in (do! host admin :add-person {:name name :email (str (id) "@example.invalid")}) [:receipt :id]))

(defn room! [host actor title] (get-in (do! host actor :create-room {:title title}) [:receipt :id]))

(defn directory [host actor] (:directory (ops/invoke! host actor :rooms {})))
(defn room [host actor room-id] (some #(when (= room-id (:id %)) %) (directory host actor)))
(defn home [host actor] (:id (some #(when (:personal? %) %) (directory host actor))))
(defn native
  "Arguments naming the room's own Memory."
  [host actor room-id]
  (let [m (some #(when (:native? %) %) (:memories (room host actor room-id)))]
    {:room room-id :memory (:id m) :generation (:generation m)}))

(defn with-company
  "Call `(f {:host :admin :open})`. `(open g)` restarts the instance and calls
   `(g host)` on the same data."
  ([f] (with-company {} f))
  ([options f]
   (with-directory
     (fn [root]
       (let [admin (id)]
         (with-organization admin
           (fn [conn]
             (let [open (fn [g] (instance/with-instance root (merge {:organization conn :budgets {:home 1000000 :project 1000000}} options) g))]
               (f {:admin admin :organization conn :root root :open open})))))))))
