(ns is.simm.desktop.notebook-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.company :as c]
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
  (c/with-rooms {:peers ["Peer"]}
   (fn [{owner :owner [peer] :peers open! :open}]
  (let [command #(str (random-uuid))
        id (command)]
    (do
      (open!
       (fn [desk]
         (let [invoke (partial ops/invoke! desk owner)
               ref {:room c/room :generation 1 :memory c/memory :path "Math.clj"}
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
           (is (= "42" (get-in (invoke :execution {:room c/room :command id}) [:execution :value])))
           (is (:receipt (invoke :evaluate cmd)))
           (is (= :conflict (:error (invoke :evaluate (assoc cmd :unit (command))))))
           (is (:receipt (invoke :repl {:room c/room :text "(inc x)" :command (command)})))
           (join!)
           (is (= ["41" "42"] (mapv :value (:executions (invoke :workspace {:room c/room})))))
           (doseq [kind [:table :bars]]
             (let [code (str "(" (if (= kind :bars) "chart" "simmis.report/table") " [\"Case\" \"Count\"] [[\"Ready\" x]])")]
               (is (:receipt (invoke :repl {:room c/room :text code :command (command)})))
               (join!)
               (is (= {:kind kind :columns ["Case" "Count"] :rows [["Ready" 40]]}
                      (get-in (invoke :workspace {:room c/room}) [:executions 0 :report])))))
           (let [base (dissoc ref :path)
                 head #(get-in (invoke :files base) [:head])
                 run-card (command)
                 code "(let [result (simmis.wiki/find {:as-type \"customer\"})]
                         (simmis.ui/card \"Portfolio\" [[\"Customers\" (str (count (:rows result)))]]))"]
             (is (:receipt (invoke :install-crm (assoc base :basis (head) :command (command)
                                                       :path "Schema/managed.edn"))))
             (is (:receipt (invoke :save-file (assoc ref :basis (head) :command (command) :text code))))
             (let [file (:document (invoke :files ref))]
               (is (:receipt (invoke :evaluate (assoc ref :basis (:revision file) :command run-card
                                                     :unit (get-in file [:units 0 :id]))))))
             (join!)
             (let [execution (:execution (invoke :execution {:room c/room :command run-card}))]
               (is (= {:kind :card :title "Portfolio" :rows [["Customers" "0"]]} (:report execution))
                   (pr-str execution)))
             (let [show (command)
                   view [[:card "Summary" [["Count" "1"]]] [:bars ["Stage" "Count"] [["Ready" 1]]]]
                   text (str "(simmis.ui/show " (pr-str view) ")")]
               (is (:receipt (invoke :repl {:room c/room :command show :text text})))
               (join!)
               (is (= (nb/compose view)
                      (get-in (invoke :execution {:room c/room :command show}) [:execution :report]))))
             (let [scratch (command)]
               (is (:receipt (invoke :repl {:room c/room :command scratch :text "(simmis.wiki/find {})"})))
               (join!)
               (is (= :failed (get-in (invoke :execution {:room c/room :command scratch}) [:execution :status])))))
           (is (nil? (:executions (ops/invoke! desk peer :workspace {:room c/room})))))))
      (open! (fn [desk]
               (is (= "42" (get-in (ops/invoke! desk owner :execution {:room c/room :command id})
                                   [:execution :value]))))))))))

(deftest publication-failure-never-reexecutes
  (c/with-rooms {}
   (fn [{:keys [owner open]}]
     (let [command (str (random-uuid)) request {:command command :text "(+ 1 2)" :room c/room}]
       (open
            (fn [desk]
              (let [invoke! #(ops/invoke! desk owner :repl request)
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
                  (is (identical? (:worker prior) (:worker @(:notebook desk))))))))))))

(deftest report-shapes-are-bounded-and-inert
  (is (thrown? Exception (#'nb/emit! :table ["X"] [[1]])))
  (doseq [bad [[["a" -1]] [["a" ##Inf]] [[1 2]] [["a"]] [["a" {:on-click "code"}]]]]
    (is (thrown? Exception (nb/report :bars ["Name" "Count"] bad))))
  (is (thrown? Exception (nb/report :table ["Name"] (vec (repeat 51 ["ok"])))))
  (is (thrown? Exception (nb/report :table ["Name"] [["ok"] [(fn [])]])))
  (is (thrown? Exception (nb/report :table ["Name" "Name"] [["a" "b"]]))))

(deftest named-session-input-is-one-pinned-delegation
  (c/with-rooms {:rooms [c/room c/other-room]}
   (fn [{actor :owner :keys [open]}]
     (let [id #(str (random-uuid)) agent (id)]
       (open
            (fn [host]
                  (let [conn ((:file-conn host) c/other-memory)
                        desk host
                        call (partial ops/invoke! host actor)
                        link! #(call :link-memory {:command (id) :destination c/room :memory c/other-memory
                                                  :mode %})
                        submit #(do (is (:receipt (call :repl %)))
                                    (deref (:worker @(:notebook desk)) 12000 :timeout)
                                    (:execution (nb/lookup desk actor (:command %))))
                        file {:room c/other-room :memory c/other-memory :generation 1 :path "Note.md"}]
                    (is (:receipt (call :save-file (assoc file :command (id) :basis "empty" :text "Pinned"))))
                    (is (:receipt (call :add-agent {:room c/room :command agent :basis 0 :handle "ada"
                                                    :name "Ada" :persona "reviewer" :policy "contextual"})))
                    (is (:receipt (link! "attach")))
                    (let [rev (files/head conn)
                          citation (str "simmis:memory/" c/other-memory "/2/" rev "/Note.md")
                          cmd {:room c/room :command (id) :agent agent :citation citation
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
                      (is (:receipt (link! "detach")))
                      (is (= :denied (:error (call :repl (assoc cmd :command (id))))))
                      (is (:receipt (link! "attach")))
                      (is (= :stale (:error (call :repl (assoc cmd :command (id))))))
                      (is (:receipt (call :repl cmd)))))))))))

(deftest assignment-draft
  (c/with-rooms {}
   (fn [{actor :owner reopen :open}]
  (let [id #(str (random-uuid))
        agent (id) command (id) alternate (id)
        target {:room c/room :command command}
        open (fn [exercise]
               (reopen (fn [desk]
                         (let [call (partial ops/invoke! desk actor)
                               run (fn [args]
                                     (is (:receipt (call :repl args)))
                                     (deref (:worker @(:notebook desk)) 30000 :timeout)
                                     (:execution (call :execution (select-keys args [:room :command]))))]
                           (exercise call run ((:file-conn desk) c/memory))))))]
    (do
      (open
       (fn [call run conn]
         (is (:receipt (call :add-agent {:room c/room :command agent :basis 0 :handle "mira"
                                         :name "Mira" :persona "researcher" :policy "contextual"})))
         (files/save! conn actor {:command (id) :path "Note.md" :basis "empty" :text "Original"})
         (let [base (files/head conn)
               req (assoc target :agent agent :draft true
                          :citation (str "simmis:memory/" c/memory "/1/" base "/Note.md")
                          :text "(swap! counter inc) (simmis.memory/save! (str (:text (simmis.memory/read)) \" revised\")) (:text (simmis.memory/read))")
               plain #(run {:command (id) :room c/room :agent agent :text %})]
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
           (is (:receipt (call :set-agent {:room c/room :command (id) :agent agent :basis 1 :policy "pause"})))
           (is (= :denied (:error (call :adopt-draft target))))))))))))

(deftest explicit-memory-mount
  (c/with-rooms {:peers ["Reader"] :rooms [c/room c/other-room]}
   (fn [{owner :owner [peer] :peers open :open}]
     (open
            (fn [host]
                  (let [id #(str (random-uuid))
                        conn ((:file-conn host) c/other-memory)
                        call (partial ops/invoke! host peer)
                        link (fn [mode permission]
                               (cond-> {:command (id) :destination c/room :memory c/other-memory :mode mode}
                                 permission (assoc :permission permission)))
                        manage #(ops/invoke! host owner :link-memory %)
                        path {:room c/room :memory c/other-memory :generation 2}
                        save (fn [generation] (call :save-file (assoc path :generation generation :basis "empty"
                                                                      :path "Shared.md" :text "Shared" :command (id))))
                        grant (link "attach" "read")]
                    (is (= :denied (:error (call :link-memory grant))))
                    (is (= :denied (:error (call :files path))))
                    (is (= :denied (:error (call :file-history path))))
                    (is (= :denied (:error (call :run-history {:room c/room}))))
                    (is (:receipt (manage grant)))
                    (is (:receipt (manage grant)))
                    (is (= [c/room] (:rooms (call :rooms {}))))
                    (is (:files-only? (call :document path)))
                    (is (= :denied (:error (call :files (assoc path :room c/other-room :generation 1)))))
                    (is (= :denied (:error (save 2))))
                    (is (:receipt (manage (link "attach" "propose"))))
                    (is (= :stale (:error (call :files path))))
                    (is (= :denied (:error (save 3))))
                    (is (:receipt (manage (link "attach" "write"))))
                    (is (= :stale (:error (save 3))))
                    (is (:receipt (save 4)))
                    (is (= "Shared" (get-in (call :files (assoc path :generation 4 :path "Shared.md")) [:document :text])))
                    (is (:receipt (manage (link "attach" "propose"))))
                    (let [ref (assoc path :generation 5 :path "Shared.md")
                          text #(get-in (call :files ref) [:document :text])
                          suggest (assoc ref :text "Amended" :basis (files/head conn) :command (id))
                          first-reply (call :propose-file suggest)
                          review (get-in first-reply [:receipt :review])
                          decision {:room c/room :review review :run (:command suggest)
                                    :command review :decision "approved"}
                          decide #(ops/invoke! host owner :decide-workspace %)]
                      (is (string? review) (pr-str first-reply))
                      (is (= first-reply (call :propose-file suggest)))
                      (is (= "Shared" (text)))
                      (let [args (assoc path :generation 5)
                            graph (ops/invoke! host owner :file-history args)]
                        (is (= [review] (mapv :review (:forks graph))))
                        (is (= (:basis suggest) (get-in graph [:forks 0 :basis])))
                        (is (nil? (:forks (call :file-history args)))))
                      (is (= :denied (:error (call :decide-workspace decision))))
                      (is (= review (-> (ops/invoke! host owner :rooms {}) :workspace-reviews first :review)))
                      (is (:receipt (decide decision)))
                      (is (:receipt (decide decision)))
                      (is (= "Amended" (text)))
                      (let [[latest prior] (:history (call :file-history (assoc path :generation 5)))]
                        (is (= (files/head conn) (:revision latest)))
                        (is (= [(:revision prior)] (:parents latest))))
                      (is (= :conflict (:error (decide (assoc decision :decision "rejected")))))
                      (is (:receipt (manage (link "detach" nil))))
                      (is (= :denied (:error (call :propose-file suggest)))))
                    (is (= :denied (:error (call :files (assoc path :generation 4)))))))))))

(deftest composed-receipts
  (let [item [:table ["Name"] [["First"]]]
        view (nb/compose [item [:card "Summary" [["Count" "1"]]]])]
    (is (= :stack (:kind view)))
    (is (= [:table :card] (mapv :kind (:items view))))
    (doseq [bad [[] (repeat item) (vec (repeat 7 item)) [item [:stack [] []]]
                 [item [:action "Run" []]] [(conj item identity)]
                 [[:table ["Name"] [[identity]]]]
                 (vec (repeat 6 [:table ["Name"] (vec (repeat 15 [(apply str (repeat 200 "x"))]))]))]]
      (is (thrown? Exception (nb/compose bad))))))
