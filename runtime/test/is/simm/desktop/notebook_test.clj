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

(deftest named-session-input-is-one-pinned-delegation
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "delegation" (make-array java.nio.file.attribute.FileAttribute 0)))
        id #(str (random-uuid))
        actor (id) agent (id)]
    (try
      (ledger/with-studio dir
        (fn [control]
          (ops/with-workspace control nil actor {actor "Owner"} nil (constantly nil)
            (fn [desk]
              (files/with-store dir "team"
                (fn [conn]
                  (let [host (assoc desk :studio desk :file-conn #(when (= "team" %) conn))
                        call (partial ops/invoke! host actor)
                        link! #(call :link-memory {:command (id) :destination "studio" :memory "team"
                                                  :basis %1 :mode %2})
                        submit #(do (is (:receipt (call :repl %)))
                                    (deref (:worker @(:notebook desk)) 12000 :timeout)
                                    (:execution (nb/lookup desk actor (:command %))))
                        file {:room "team" :memory "team" :generation 1 :path "Note.md"}]
                    (is (:receipt (call :save-file (assoc file :command (id) :basis "empty" :text "Pinned"))))
                    (is (:receipt (call :add-agent {:room "studio" :command agent :basis 0 :handle "ada"
                                                    :name "Ada" :persona "reviewer" :policy "contextual"})))
                    (is (:receipt (link! 0 "attach")))
                    (let [rev (files/head conn)
                          citation (str "simmis:memory/team/3/" rev "/Note.md")
                          cmd {:room "studio" :command (id) :agent agent :citation citation
                               :text "(def later simmis.memory/input) (= \"Pinned\" (:text (later)))"}]
                      (is (:receipt (call :save-file (assoc file :command (id) :basis rev :text "New"))))
                      (is (= :invalid (:error (call :repl (dissoc cmd :agent)))))
                      (is (= :denied (:error (call :repl (assoc cmd :draft true :command (id))))))
                      (is (= :denied (:error (call :ask-model (assoc cmd :route "rehearsal")))))
                      (let [receipt (submit cmd)]
                        (is (= "true" (:value receipt)) (pr-str receipt))
                        (is (= rev (get-in receipt [:input :revision])))
                        (is (not (contains? (:input receipt) :text))))
                      (is (= "true" (:value (submit (-> cmd (dissoc :citation)
                                                        (assoc :command (id) :text "(nil? (later))"))))))
                      (is (:receipt (link! 1 "detach")))
                      (is (= :denied (:error (call :repl (assoc cmd :command (id))))))
                      (is (:receipt (link! 2 "attach")))
                      (is (= :stale (:error (call :repl (assoc cmd :command (id))))))
                      (is (:receipt (call :repl cmd)))))))))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file true))))))

(deftest assignment-draft
  (let [root (.toFile (java.nio.file.Files/createTempDirectory "draft" (make-array java.nio.file.attribute.FileAttribute 0)))
        id #(str (random-uuid))
        actor (id) agent (id) command (id) alternate (id)
        target {:room "studio" :command command}
        open (fn [exercise]
               (files/with-stores root
                 (fn [lookup]
                   (ledger/with-studio root
                     (fn [room]
                       (ops/with-workspace room nil actor {actor "Owner"} nil (constantly nil)
                         (fn [desk]
                           (let [host (assoc desk :studio desk :file-conn lookup)
                                 call (partial ops/invoke! host actor)
                                 run (fn [args]
                                       (is (:receipt (call :repl args)))
                                       (deref (:worker @(:notebook desk)) 30000 :timeout)
                                       (:execution (call :execution (select-keys args [:room :command]))))]
                             (exercise call run (lookup "studio"))))))))))]
    (try
      (open
       (fn [call run conn]
         (is (:receipt (call :add-agent {:room "studio" :command agent :basis 0 :handle "mira"
                                         :name "Mira" :persona "researcher" :policy "contextual"})))
         (files/save! conn actor {:command (id) :path "Note.md" :basis "empty" :text "Original"})
         (let [base (files/head conn)
               req (assoc target :agent agent :draft true
                          :citation (str "simmis:memory/studio/2/" base "/Note.md")
                          :text "(swap! counter inc) (simmis.memory/save! (str (:text (simmis.memory/read)) \" revised\")) (:text (simmis.memory/read))")
               plain #(run {:command (id) :room "studio" :agent agent :text %})]
           (is (= :complete (:status (plain "(def counter (atom 1))"))))
           (is (= :invalid (:error (call :repl (dissoc req :citation)))))
           (let [result (run req)]
             (is (= :complete (:status result)) (pr-str result))
             (is (= "\"Original revised\"" (:value result)))
             (is (= "Original revised" (get-in result [:draft :text])))
             (is (nil? (:grants result)))
             (is (false? (:adopted result)))
             (is (= result (run req))))
           (is (= {:recorded false} (call :execution (assoc target :adoption true))))
           (let [failed (run (assoc req :command (id) :text "(simmis.memory/save! \"aborted\") (throw (ex-info \"failed\" {}))"))]
             (is (= :failed (:status failed)))
             (is (nil? (:draft failed))))
           (is (:draft (run (assoc req :command alternate :text "(simmis.memory/save! \"other\")"))))
           (is (= "1" (:value (plain "@counter"))))
           (is (= "nil" (:value (plain "(simmis.memory/read)"))))
           (is (= base (files/head conn)))
           (is (= :denied (:error (call :adopt-draft (assoc target :command (id)))))))))
      (open
       (fn [call _ conn]
         (let [receipt (call :adopt-draft target)]
           (is (:receipt receipt) (pr-str receipt))
           (is (= "Original revised" (:text (files/document conn {:path "Note.md"}))))
           (is (= receipt (call :adopt-draft target)))
           (is (= {:recorded true} (call :execution (assoc target :adoption true))))
           (is (= :stale (:error (call :adopt-draft (assoc target :command alternate)))))
           (is (:receipt (call :set-agent {:room "studio" :command (id) :agent agent :basis 1 :policy "pause"})))
           (is (= :denied (:error (call :adopt-draft target)))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))
