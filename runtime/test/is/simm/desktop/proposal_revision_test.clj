(ns is.simm.desktop.proposal-revision-test
  "Continuing a draft, responding to feedback and revising a proposal."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.scripted :refer [uuid with-model tool-call budget fixture join! proposed texts decide!]]))

(deftest a-proposal-of-a-later-question-is-discussed-under-it
  (fixture
   (fn [open {:keys [agent] :as req}]
     (open
      (fn [host call]
        (let [session (uuid)
              ask! (fn [reply]
                     (with-model reply
                       (let [run (get-in (call :ask-model (assoc req :command (uuid) :direct session)) [:receipt :run])]
                         (is run)
                         (join! host 60000)
                         run)))]
          (is (:receipt (call :set-agent {:command session :agent agent :basis (:agent-version @(:state host))
                                          :policy "contextual" :route "rehearsal"})))
          (let [first-run (ask! (constantly "Hello"))
                run (ask! (fn [{:keys [step]}]
                            (if (zero? step) (tool-call "write_file" {:path "Notes/Later.md" :content "# Later"} 0) "Ready")))
                turn (get-in @(:state host) [:turns run])
                row (proposed host run)]
            (is (= first-run (:continue-from turn)) "it goes on from the exchange before")
            (is (= (:trigger turn) (:thread row))))))))))

(deftest proposal-thread-revision-and-stack
  (fixture
   (fn [open req]
     (let [actor-call #(c/as % (:owner %))
           path "Notes/Plan.md"
           saved (atom nil)
           write! (fn [host call request prior content]
                    (with-model
                      (fn [{:keys [step results]}]
                        (case step
                          0 (tool-call "read_file" {:path path} 0)
                          1 (do (when prior (is (str/includes? (pr-str results) prior) (pr-str results)))
                                (tool-call "write_file" {:path path :content content} 0))
                          "Ready"))
                      (let [ack (call :ask-model request)
                            run (get-in ack [:receipt :run])]
                        (is run (pr-str ack))
                        (join! host 60000)
                        (is (= ack (call :ask-model request)))
                        (let [r (proposed host run)]
                          (is (= content (get (texts r) path))
                              (pr-str [r (select-keys (get-in @(:state host) [:turns run])
                                                       [:status :reason :review-unavailable])]))
                          r))))
           read! (fn [host row] (c/proposal host (:owner host) (:id row)))]
       (open (fn [host _]
               (let [call (actor-call host)
                     first-cut (write! host call req nil "# Original")
                     comment {:command (uuid) :review (:id first-cut) :text "Please cite sources"}
                     answer (call :post comment)]
                 (is (= answer (call :post comment)))
                 (is (= :conflict (:error (call :post (assoc comment :text "Changed")))))
                 (is (= 1 (count (:turns @(:state host)))))
                 (reset! saved [first-cut (get-in answer [:receipt :thread])]))))
       (open (fn [host _]
               (let [call (actor-call host)
                     [a thread] @saved
                     request #(assoc req :command (uuid) :text "Revise" :review (:id %))
                     b (write! host call (request a) "Original" "# Revised")
                     c (write! host call (assoc (request b) :stack true) "Revised" "# Dependent")
                     conn ((:file-conn host) c/memory)
                     path-main #(files/source conn path (files/head conn))]
                 (testing "a revision is the next version, a change on top is another proposal"
                   (is (= [(:id a) (:branch a) 2] ((juxt :id :branch :version) b)))
                   (is (not= (:id b) (:id c)))
                   (is (= (:id b) (:parent c)))
                   (is (= "# Revised" (get-in c [:changes 0 :before]))))
                 (is (= thread (:thread b)))
                 (is (= ["Ready" "Please cite sources" "Revise" "Ready" "Revise" "Ready"]
                        (mapv :text (:chat (call :workspace {:thread thread})))))
                 (is (= #{(:id b) (:id c)} (set (map :id (c/proposals host (:owner host))))))
                 (with-model (constantly "No further changes")
                   (is (get-in (call :ask-model (request b)) [:receipt :run]))
                   (join! host 60000)
                   (is (= (:tip b) (:tip (read! host b)))))
                 (testing "what somebody has read is decided, nothing newer"
                   (is (= :stale (:error (decide! host a "accepted")))))
                 (testing "the change on top waits for the one below"
                   (is (= :parent (:error (decide! host c "accepted")))))
                 (let [child (write! host call (assoc (request c) :stack true) "Dependent" "# Grandchild")]
                   (is (:receipt (decide! host child "rejected")))
                   (is (= :stale (:error (call :ask-model (request child))))))
                 (is (= "empty" (files/head conn)))
                 (is (:receipt (decide! host b "accepted")))
                 (is (= "# Revised" (path-main)))
                 (is (= :stale (:error (call :ask-model (request a)))))
                 (is (:receipt (decide! host c "accepted")))
                 (is (= "# Dependent" (path-main))))))))))

(deftest a-pinned-revision-request-survives-only-the-same-draft
  (fixture
   (fn [open req]
     (let [saved (atom nil)]
       (open
        (fn [host call]
          (let [conn ((:file-conn host) c/memory)
                path "Plan.md"
                _ (files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                   :path path :text "One\nTwo\nThree\n"})
                save #(get (call :save-draft (merge {:command (uuid) :memory c/memory
                                                     :basis (files/head conn) :path path} %)) :receipt)
                {id :proposal tip :tip} (save {:text "First\nTwo\nThree\n"})
                args (assoc (dissoc req :command) :review id)
                preview #(get (call :model-context args) :context)
                first-view (preview)
                revised (save {:proposal id :text "One\nTwo\nLast\n"})
                second-view (preview)]
            (is (= 2 (:version revised)))
            (is (not= tip (:tip revised)))
            (is (= tip (get-in first-view [:review-basis :tip])))
            (is (= (:tip revised) (get-in second-view [:review-basis :tip])))
            (is (not= (:digest first-view) (:digest second-view)))
            (reset! saved {:args args :original first-view :revised second-view}))))
       (open
        (fn [host call]
          (let [{:keys [args original revised]} @saved
                ask #(call :ask-model (assoc args :command (uuid) :context-digest (:digest %)))
                preview #(get (call :model-context args) :context)
                current (c/proposal host (:owner host) (:review args))]
            (is (= (:digest revised) (:digest (preview))))
            (is (= :stale (:error (ask original))))
            (join! host)
            (is (:receipt (decide! host current "proposed")))
            (is (= (:tip current) (get-in (preview) [:review-basis :tip])))
            (is (= :open (get-in (preview) [:review-basis :status])))
            (is (= :stale (:error (ask revised))))
            (join! host)
            (is (zero? (count (:turns @(:state host)))))
            (is (:receipt (ask (preview))))
            (join! host))))))))

(deftest an-agent-continues-a-draft-without-proposing-it
  (fixture
   (fn [open req]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              path "Plan.md"
              _ (doseq [p [path "Budget.md"]]
                  (files/save! conn (:owner host) {:command (uuid) :basis (files/head conn) :path p :text "# Plan"}))
              save (fn [request] (:receipt (call :save-draft (merge {:command (uuid) :memory c/memory :basis (files/head conn) :path path} request))))
              {draft :proposal} (save {:text "# Plan\n\nFirst"})
              read! #(c/proposal host (:owner host) %)
              ask! (fn [text more meanwhile]
                     (with-model
                       (fn [{:keys [step]}]
                         (case step
                           0 (tool-call "read_file" {:path path} 0)
                           1 (do (meanwhile) (tool-call "write_file" {:path path :content text} 0))
                           "Ready"))
                       (let [run (get-in (call :ask-model (merge req {:command (uuid) :review draft :text "Go on"} more)) [:receipt :run])]
                         (is run)
                         (join! host 60000)
                         (proposed host run))))]
          (is (= [draft :draft 2] ((juxt :id :status :version) (ask! "# Plan\n\nSecond" {} (constantly nil)))))
          (testing "what it adds beside the draft is a draft too"
            (is (= [:draft draft] ((juxt :status :parent) (ask! "# Plan\n\nOn top" {:stack true} (constantly nil)))))
            (let [edit! #(is (c/save-in! host (:owner host) c/memory draft path %))
                  beside (ask! "# Plan\n\nToo late" {} #(edit! "# Plan\n\nMine"))]
              (is (not= draft (:id beside)))
              (is (= [:draft :draft] (map :status [beside (read! draft)])))
              (is (= "# Plan\n\nMine" (get (texts (read! draft)) path)))
              (edit! "# Plan\n\nSecond")))
          (testing "what somebody saves in the draft while it works stays, unless they changed the same lines"
            (let [before (:version (read! draft))
                  both (ask! "# Plan\n\nThird" {} #(is (save {:proposal draft :path "Budget.md" :text "# Budget"})))]
              (is (= [draft :draft (+ 2 before)] ((juxt :id :status :version) both)))
              (is (= {path "# Plan\n\nThird" "Budget.md" "# Budget"} (texts both)))))
          (testing "nothing is lost when the draft was discarded meanwhile"
            (let [beside (ask! "# Plan\n\nAfter all" {} #(is (:receipt (decide! host (read! draft) "discarded"))))]
              (is (= [:draft :discarded] (map :status [beside (read! draft)])))))
          (is (= "# Plan" (files/source conn path (files/head conn))))))))))

(deftest a-failed-revision-keeps-the-last-proposal
  (fixture
   (fn [open request]
     (let [path "Broadway/Notes.md"
           saved (atom nil)
           ask! (fn [host call req]
                  (let [ack (call :ask-model req) run (get-in ack [:receipt :run])]
                    (is run (pr-str ack))
                    (join! host)
                    (is (= ack (call :ask-model req)))
                    (turn/receipt host run)))]
       (open
        (fn [host call]
          (with-model (fn [{:keys [step]}]
                        (if (zero? step)
                          (tool-call "write_file" {:path path :content "Three choices."} 0)
                          "Ready for review"))
            (let [run (ask! host call request)
                  proposal (proposed host (:run run))]
              (is (= {path "Three choices."} (texts proposal)))
              (is (= (:trigger run) (:thread proposal)))
              (reset! saved proposal)))
          (let [revision (assoc request :command (uuid) :review (:id @saved) :text "Check the counts")
                calls (atom 0)]
            (c/allow! host 4096)
            (with-model (fn [_]
                          (swap! calls inc)
                          (tool-call "write_file" {:path path :content "Unverified draft."} 1))
              (let [run (ask! host call revision)]
                (is (= 1 @calls))
                (is (= [:failed :credit :discarded 1 true]
                       ((juxt :status :failure :settlement-status :charged :settled?) run)))
                (is (empty? (:reviews run)))
                (is (= 4095 (:microdollars (turn/view host (:owner host)))))))
            (c/allow! host budget))))
       (open
        (fn [host call]
          (let [prior @saved
                conn ((:file-conn host) c/memory)
                current (c/proposal host (:owner host) (:id prior))]
            (is (= (:tip prior) (:tip current)))
            (is (= {path "Three choices."} (texts current)))
            (is (= "empty" (files/head conn)))
            (with-model (fn [{:keys [step results]}]
                          (case step
                            0 (tool-call "read_file" {:path path} 0)
                            1 (do (is (str/includes? (str results) "Three choices."))
                                  (tool-call "write_file" {:path path :content "Two switched. One was new."} 0))
                            "Revised"))
              (let [run (ask! host call (assoc request :command (uuid) :review (:id prior) :text "Try again"))
                    revision (proposed host (:run run))]
                (is (= [(:id prior) (:thread prior) 2] ((juxt :id :thread :version) revision)))
                (is (= :stale (:error (decide! host prior "accepted"))))
                (is (= "empty" (files/head conn)))
                (is (:receipt (decide! host revision "accepted")))
                (is (= "Two switched. One was new." (files/source conn path (files/head conn)))))))))))))

(deftest required-check-feedback-on-request
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [conn ((:file-conn host) c/memory)
              save #(files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                     :path %1 :text %2})
              seen (atom nil)
              propose (fn [request n]
                        (with-model
                          (fn [{:keys [step task system]}]
                            (if (zero? step)
                              (do (reset! seen [task system])
                                  (tool-call "write_file" {:path "src/shop.clj"
                                                          :content (str "(ns shop) (def total " n ")")} 0))
                              "Ready"))
                          (let [run (get-in (call :ask-model request) [:receipt :run])]
                            (join! host)
                            (proposed host run))))]
          (save "test/shop_test.clj" "(ns shop-test (:require [clojure.test :refer [deftest is]] [shop]))
                                      (deftest invoice (is (= 42 shop/total)))")
          ;; The project's policy alone cannot spend the owner's credit.
          (save "simmis-checks.edn" "{:checks {:total {:runner :sci :namespaces [shop-test] :required true}}
                                      :repair {:automatic true :max-attempts 2}}")
          (let [p (propose req 41)]
            (is (= :failed (get-in p [:merge :results 0 :status])))
            (is (= 1 (count (:turns @(:state host)))))
            (is (str/includes? (second @seen) "SPEC.md"))
            (let [next-version (propose (assoc req :command (uuid) :review (:id p) :text "Fix the total") 42)]
              (is (str/includes? (first @seen) "expected: (= 42 shop/total)"))
              (is (= (:id p) (:id next-version)))
              (is (= :passed (get-in next-version [:merge :results 0 :status])))))))))))

(deftest bounded-automatic-repair
  (fixture
   (fn [open req]
     (open
      (fn [host call]
        (let [conn ((:file-conn host) c/memory)
              save #(files/save! conn (:owner host) {:command (uuid) :basis (files/head conn)
                                                     :path %1 :text %2})
              seen (atom [])]
          (save "test/shop_test.clj" "(ns shop-test (:require [clojure.test :refer [deftest is]] [shop]))
                                      (deftest invoice (is (= 42 shop/total)))")
          (save "simmis-checks.edn" "{:checks {:total {:runner :sci :namespaces [shop-test] :required true}}
                                      :repair {:automatic true :max-attempts 1}}")
          (with-model
            (fn [{:keys [step task]}]
              (if (zero? step)
                (let [n (count (swap! seen conj task))]
                  (tool-call "write_file" {:path "src/shop.clj" :content (str "(ns shop) (def total " n ")")} 0))
                "Ready"))
            (let [run (get-in (call :ask-model (assoc req :repair 2)) [:receipt :run])]
              (dotimes [_ 3] (join! host))
              (is (= 2 (count @seen)))
              (is (str/includes? (str (second @seen)) "expected: (= 42 shop/total)"))
              (let [p (proposed host run)]
                (is (= 2 (:version p)))
                (is (= :open (:status p)))
                (is (= :failed (get-in p [:merge :failure :status]))))))))))))

(deftest a-coordinator-reviews-a-helper-before-a-person-reviews-the-proposal
  (doseq [decision [:merge :discard]]
    (fixture
     (fn [open request]
       (open
        (fn [host call]
          (let [folder (str "/memories/" c/memory)
                path (str folder "/Rules.md")
                conn ((:file-conn host) c/memory)
                live #(files/source conn "Rules.md" (files/head conn))
                child "(ns child) (defn main [path & _] (spit path \"Count thrice.\") :written)"
                steps
                [(str "(do (require '[dvergr.agent :as agent] '[dvergr.room :as room])"
                      "(def path " (pr-str path) ")"
                      "(def team (agent/make-agent (agent/roster) {:id :writer :tools #{} :sandbox #{}"
                      " :program {:kind :sci :entrypoint 'child/main :timeout-ms 30000 :source " (pr-str child) "}}))"
                      "(def h (agent/hire! team :writer {:task path :access {" (pr-str folder) " :fork} :settlement :review}))"
                      "(def answer @(agent/result h)) (def fork (:run/world answer))"
                      " [(:run/status answer) (:run/value answer) (:run/settlement-status answer)])")
                 "(do (def review (room/review fork))
                      (def evidence [(slurp path) (agent/read-file h path) (:tier review)
                                     (vec (vals (:pending-repositories review)))])
                      evidence)"
                 "(try (room/merge! (agent/room-id) fork \"old\")
                       (catch Exception e
                         [(:type (ex-data e)) (= (:state review) (:actual (ex-data e)))
                          (:run/settlement-status (agent/observe (agent/run-id h))) (slurp path)]))"
                 (if (= decision :merge)
                   "(if (= evidence [\"Count twice.\" \"Count thrice.\" :reviewable [1]])
                      (room/merge! (agent/room-id) fork (:state review))
                      (room/discard! fork))"
                   "(room/discard! fork)")
                 "[(slurp path) (:run/settlement-status (agent/observe (agent/run-id h)))]"]
                seen (atom nil)]
            (is (:receipt (files/save! conn "owner" {:command (uuid) :path "Rules.md"
                                                      :text "Count twice." :basis (files/head conn)})))
            (with-model (fn [{:keys [step results]}]
                          (reset! seen results)
                          (if-let [code (get steps step)] (tool-call "clojure_eval" {:code code} 0) "Done"))
              (let [id (get-in (call :ask-model request) [:receipt :run])]
                (join! host 120000)
                (let [run (turn/receipt host id)
                      outputs (mapv str @seen)]
                  (is (= :completed (:status run)) (pr-str outputs))
                  (let [children (get-in (call :model-run {:run id :family true}) [:family :children])]
                    (is (= [:completed] (mapv :status children)))
                    (is (= [(if (= :merge decision) :merged :discarded)] (mapv :settlement children))))
                  (is (= ["=> [:completed :written :review]"
                          "=> [\"Count twice.\" \"Count thrice.\" :reviewable [1]]"
                          "=> [:dvergr.rooms.forks/fork-changed true :review \"Count twice.\"]"]
                         (take 3 outputs)))
                  (is (= "Count twice." (live)))
                  (if (= decision :merge)
                    (let [proposal (proposed host id)]
                      (is (= "=> [\"Count thrice.\" :merged]" (last outputs)))
                      (is (= {"Rules.md" "Count thrice."} (texts proposal)))
                      (is (= (:trigger run) (:thread proposal)))
                      (is (:receipt (decide! host proposal "accepted")))
                      (is (= "Count thrice." (live))))
                    (do (is (= "=> [\"Count twice.\" :discarded]" (last outputs)))
                        (is (empty? (:reviews run)))))))))))))))
