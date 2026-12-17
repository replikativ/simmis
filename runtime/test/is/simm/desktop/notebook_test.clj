(ns is.simm.desktop.notebook-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.notebook :as nb]
            [is.simm.desktop.operations :as ops]))

(deftest exact-units
  (let [cell "```clojure\r\n(+ 3 4)\r\n```\r\n"
        units (nb/units "a.md" (str "🎨\r\n" cell cell "```clj\n(broken"))]
    (is (= 2 (count units)))
    (is (= 4 (:offset (first units))))
    (is (apply distinct? (map :id units)))
    (is (empty? (nb/units "a.json" cell)))))

(deftest private-evaluation
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "notebook" (make-array java.nio.file.attribute.FileAttribute 0)))
        owner (str (random-uuid)) peer (str (random-uuid))
        command #(str (random-uuid))
        id (command)
        open! (fn [f]
                (ledger/with-studio dir
                  (fn [room]
                    (ops/with-workspace room nil owner {owner "Owner" peer "Peer"} nil (constantly nil)
                      (fn [desk]
                        (files/with-store dir "studio"
                          (fn [c] (f (assoc desk :studio desk :file-conn (constantly c))))))))))]
    (try
      (open!
       (fn [desk]
         (let [invoke (partial ops/invoke! desk owner)
               ref {:room "studio" :generation 2 :memory "studio" :path "Math.clj"}
               save (invoke :save-file (assoc ref :basis "empty" :command (command)
                                              :text "(def x 40) (def chart simmis.report/bars) (+ x 2)"))
               doc (:document (invoke :files ref))
               cmd (assoc ref :command id :basis (:revision doc) :unit (get-in doc [:units 0 :id]))
               join! #(when-let [worker (:worker @(:notebook desk))] (deref worker 10000 :timeout))]
           (is (:receipt save) (pr-str save))
           (is (= :denied (:error (ops/invoke! desk peer :evaluate cmd))))
           (is (= :invalid (:error (invoke :evaluate (assoc cmd :text "other")))))
           (is (= :stale (:error (invoke :evaluate (assoc cmd :basis "empty")))))
           (is (:receipt (invoke :evaluate cmd)))
           (join!)
           (is (= "42" (get-in (invoke :execution {:room "studio" :command id}) [:execution :value])))
           (is (:receipt (invoke :evaluate cmd)))
           (is (= :conflict (:error (invoke :evaluate (assoc cmd :unit (command))))))
           (is (:receipt (invoke :repl {:room "studio" :text "(inc x)" :command (command)})))
           (join!)
           (is (= ["41" "42"] (mapv :value (:executions (invoke :workspace {:room "studio"})))))
           (doseq [kind [:table :bars]]
             (let [code (str "(" (if (= kind :bars) "chart" "simmis.report/table") " [\"Case\" \"Count\"] [[\"Ready\" x]])")]
               (is (:receipt (invoke :repl {:room "studio" :text code :command (command)})))
               (join!)
               (is (= {:kind kind :columns ["Case" "Count"] :rows [["Ready" 40]]}
                      (get-in (invoke :workspace {:room "studio"}) [:executions 0 :report])))))
           (is (nil? (:executions (ops/invoke! desk peer :workspace {})))))))
      (open! (fn [desk]
               (is (= "42" (get-in (ops/invoke! desk owner :execution {:room "studio" :command id})
                                   [:execution :value])))))
      (finally (doseq [f (reverse (file-seq dir))] (io/delete-file f true))))))

(deftest publication-failure-never-reexecutes
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "notebook-failure" (make-array java.nio.file.attribute.FileAttribute 0)))
        owner (str (random-uuid))
        command (str (random-uuid))
        request {:command command :text "(+ 1 2)" :room "studio"}]
    (try
      (ledger/with-studio dir
        (fn [room]
          (ops/with-workspace room nil owner {owner "Owner"} nil (constantly nil)
            (fn [desk]
              (let [host (assoc desk :studio desk)
                    invoke! #(ops/invoke! host owner :repl request)
                    transact! dvergr.room.ownership/transact!]
                (with-redefs [dvergr.room.ownership/transact!
                              (fn [conn ticket tx]
                                (when (:notebook/result (first tx))
                                  (throw (ex-info "Interrupted publication" {})))
                                (transact! conn ticket tx))]
                  (is (:receipt (invoke!)))
                  (when-let [worker (:worker @(:notebook desk))] @worker))
                (let [prior @(:notebook desk)]
                  (is (= :interrupted (get-in (nb/lookup desk owner command) [:execution :status])))
                  (is (:receipt (invoke!)))
                  (is (identical? (:worker prior) (:worker @(:notebook desk))))))))))
      (finally (doseq [f (reverse (file-seq dir))] (io/delete-file f true))))))

(deftest report-shapes-are-bounded-and-inert
  (is (thrown? Exception (#'nb/emit! :table ["X"] [[1]])))
  (doseq [bad [[["a" -1]] [["a" ##Inf]] [[1 2]] [["a"]] [["a" {:on-click "code"}]]]]
    (is (thrown? Exception (nb/report :bars ["Name" "Count"] bad))))
  (is (thrown? Exception (nb/report :table ["Name"] (vec (repeat 51 ["ok"])))))
  (is (thrown? Exception (nb/report :table ["Name"] [["ok"] [(fn [])]])))
  (is (thrown? Exception (nb/report :table ["Name" "Name"] [["a" "b"]]))))
