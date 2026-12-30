(ns is.simm.desktop.left
  "The company of the work tests as they leave it, in a folder that the desktop
   can start with, for desktop/test/work.cjs."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]
            [datahike.api :as d]
            [is.simm.desktop.accounts :as accounts]
            [is.simm.desktop.company :as company]
            [is.simm.desktop.organization :as organization]
            [is.simm.desktop.work-test :as work]))

(defn- let-in!
  "Give everyone a password, in a file like the one of the admin."
  [conn root]
  (doseq [[id name email] (d/q '[:find ?id ?name ?email :where [?p :party/id ?id] [?p :party/display-name ?name] [?p :party/email ?email]] @conn)
          :let [password (str (random-uuid)) file (io/file root (if (= "Ada Admin" name) "account.edn" (str (str/lower-case name) ".edn")))]]
    (organization/set-password! conn id (organization/password-hash @conn id) (accounts/hash-password password))
    (spit file (prn-str {:email email :name name :password password}))))

(defn -main [path]
  (let [root (io/file path) home (io/file root "home")]
    (.mkdirs root)
    (let [passed? (binding [company/*folder* root t/*report-counters* (ref t/*initial-report-counters*)]
                    (t/test-vars [#'work/from-an-inquiry-to-a-tool-that-came-back #'work/an-invoice-is-checked-posted-and-corrected])
                    (work/leave-trials!)
                    (t/successful? @t/*report-counters*))]
      (when passed?
        (company/with-people (company/people-in root) #(let-in! % root))
        ;; The server keeps the people in its Dvergr home, and their store's id beside it.
        (let [{:keys [path id]} (company/people-in root)]
          (.mkdirs home)
          (spit (io/file home "system-db.id") (str id "\n"))
          (when-not (.renameTo (io/file path) (io/file home "system-db")) (throw (ex-info "Not moved" {:from path})))))
      (shutdown-agents)
      (System/exit (if passed? 0 1)))))
