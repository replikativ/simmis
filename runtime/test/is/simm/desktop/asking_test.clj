(ns is.simm.desktop.asking-test
  "Who may start an agent, which messages reach it and what a room may spend."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.memory-fs :as memory-fs]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.scripted :as scripted]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.programs :as programs]))

(defn- view [host actor room] (ops/invoke! host actor :workspace {:room room}))
(defn- desk [host room] ((:lookup host) room))
(defn- run-of [host room run] (get-in @(:state (desk host room)) [:turns run]))
(defn- finish! [host room]
  (when-let [worker (:worker @(get-in (desk host room) [:models :active]))]
    (is (not= :late (deref worker 60000 :late)))))
(defn- money [host actor] (get-in (ops/invoke! host actor :rooms {}) [:settings :personal :credit]))

(defn- held [host room] (credit/open-holds @(:organization host) (parse-uuid room)))


(defn- with-team
  "The team in its open room, and what its people do again and again."
  [f]
  (c/with-company {:prepare c/team}
    (fn [{:keys [room agent open] :as team}]
      (open
       (fn [host]
         (f (assoc team :host host
                   :change! (fn [actor settings]
                              (do! host actor :set-agent (merge {:room room :agent agent :policy "contextual"
                                                                 :basis (:agent-version (view host actor room))} settings)))
                   :request (fn [text] {:room room :agent agent :text text})
                   :ask! (fn [actor text & [more]]
                           (let [run (get-in (do! host actor :ask-model (merge {:room room :agent agent :text text} more)) [:receipt :run])]
                             (finish! host room)
                             (run-of host room run))))))))))

(deftest the-owner-decides-who-may-ask
  (with-team
    (fn [{:keys [host sam kim admin room agent change! ask! request]}]
      (scripted/with-model* (constantly {:content "Two cohorts." :usage {:input-tokens 0 :output-tokens 700}})
        (fn []
          (testing "nobody but the owner, unless they say so"
            (is (= :denied (refused host kim :ask-model (request "Compare"))))
            (is (nil? (:models (view host kim room))))
            (is (= ["owner"] (keep :ask (filter :id (:agents (view host kim room)))))))
          (is (= :denied (refused host kim :set-agent {:room room :agent agent :basis (:agent-version (view host sam room))
                                                       :policy "contextual" :ask "room"})))
          (change! sam {:ask "room"})
          (testing "then others ask at the owner's cost"
            (let [before (mapv #(:available (money host %)) [sam kim])
                  {:keys [status published? actor]} (ask! kim "Compare two cohorts")]
              (is (= [:completed true kim] [status published? actor]))
              (is (= [-700 0] (mapv - (mapv #(:available (money host %)) [sam kim]) before)))
              (is (= ["Compare two cohorts" "Two cohorts."] (mapv :text (:chat (view host kim room)))))))
          (testing "they see their Run, not the owner's money or settings"
            (let [{:keys [models agents]} (view host kim room)]
              (is (= #{:personal? :routes :catalog :blocked? :unfunded :runs} (set (keys models))))
              (is (= [["rehearsal"] [true]] [(:routes models) (mapv :mine? (:runs models))]))
              (is (not-any? :instructions agents)))
            (is (= [nil] (mapv :mine? (get-in (view host sam room) [:models :runs])))))
          (testing "they ask the agent as it is set up, and only in words"
            (doseq [more [{:route "luna"} {:review (c/id)} {:handoff (c/id)} {:continue-from (c/id)} {:citation "simmis:memory/x"}]]
              (is (= :denied (refused host kim :ask-model (merge (request "Compare") more))) more))
            (is (= :denied (refused host kim :ask-model (dissoc (assoc (request "") :activation (c/id) :messages (c/id)) :text)))))
          (is (= :denied (refused host admin :ask-model (request "Compare"))) "an admin is nobody special here")
          (testing "the owner can take it back"
            (change! sam {:ask "owner"})
            (is (= :denied (refused host kim :ask-model (request "Again")))))
          (testing "and whoever owns the room next decides again"
            (change! sam {:ask "room"})
            (do! host sam :transfer {:room room :person kim})
            (is (= ["owner"] (keep :ask (filter :id (:agents (view host kim room))))))
            (is (= :denied (refused host sam :ask-model (request "Compare"))))
            (is (= :completed (:status (ask! kim "Compare"))))))))))

(deftest a-run-belongs-to-whoever-started-it
  (with-team
    (fn [{:keys [host sam kim room change! request]}]
      (change! sam {:ask "room"})
      (doseq [[asker other] [[kim sam] [sam kim]]]
        (let [resume (promise) stopped (promise)]
          (with-redefs [turn/perform! (fn [_ _ stop?]
                                        (deref resume 30000 nil)
                                        (deliver stopped @stop?)
                                        {:status (if @stop? :cancelled :completed) :answer "Done"})]
            (let [run (get-in (do! host asker :ask-model (request "Compare")) [:receipt :run])
                  stop {:room room :run run}]
              (is (= :stale (refused host other :steer-model (assoc stop :text "Shorter"))))
              (do! host asker :steer-model (assoc stop :text "Shorter"))
              (if (= other sam)
                (do! host sam :stop-model stop)
                (do (is (= :denied (refused host kim :stop-model stop)))
                    (do! host sam :stop-model stop)))
              (deliver resume true)
              (is (true? (deref stopped 30000 nil)))
              (finish! host room))))))))

(deftest the-owner-reviews-what-an-agent-wrote-for-somebody-else
  (with-team
    (fn [{:keys [host sam kim room change! ask!]}]
      (change! sam {:ask "room"})
      (let [{:keys [memory] :as wiki} (c/native host sam room)]
        (scripted/with-model* (fn [{:keys [step task]}]
                      (if (zero? step)
                        (scripted/tool-call "write_file" {:path (str "/memories/" memory "/" (last (str/split task #" ")) ".md") :content "# Plan"} 0)
                        "Written."))
          #(let [{:keys [run reviews]} (ask! kim "Write Plan")]
             (is (= 1 (count reviews)))
             (is (= ["Plan.md"] (mapv :path (:changes (c/proposal host sam (first reviews))))))
             (testing "it is a draft of who asked. They propose it, but do not decide"
               (let [mine (c/proposal host kim (first reviews))]
                 (is (= [true :draft] ((juxt :mine? :status) mine)))
                 (is (= :draft (:error (c/decide! host sam mine "accepted"))))
                 (is (:receipt (c/decide! host kim mine "proposed")))
                 (is (= :denied (:error (c/decide! host kim mine "accepted"))))))
             (is (:receipt (c/decide! host sam (c/proposal host sam (first reviews)) "accepted")))
             (is (= "# Plan" (get-in (ops/invoke! host kim :files (assoc wiki :path "Plan.md")) [:document :text])))
             (testing "a changed setting doesn't take back what is already proposed"
               (doseq [[actor status] [[kim :draft] [sam :open]]]
                 (let [{:keys [reviews]} (ask! actor (str "Write " actor))]
                   (is (= 1 (count reviews)))
                   (change! sam {:ask "room"})
                   (is (= status (:status (c/proposal host sam (first reviews)))) actor))))))))))

(deftest what-people-asked-for-stays-apart
  ;; The agent has one workspace for all of them.
  (with-team
    (fn [{:keys [host sam kim room agent change! ask!]}]
      (change! sam {:ask "room"})
      (let [{:keys [memory]} (c/native host sam room)
            write! (fn [actor path text & [more]]
                     (scripted/with-model* (fn [{:keys [step]}]
                                             (case (long step)
                                               0 (scripted/tool-call "shell" {:command (str "cat /memories/" memory "/" path " || true")} 0)
                                               1 (scripted/tool-call "write_file" {:path (str "/memories/" memory "/" path) :content text} 0)
                                               "Written."))
                       #(let [{:keys [reviews]} (ask! actor (str "Write " path) more)]
                          (is (= 1 (count reviews)))
                          (c/proposal host actor (first reviews)))))
            what (juxt :status :version (comp (partial mapv (juxt :path :before :after)) :changes))
            hours (write! kim "Hours.md" "Monday")
            prices (write! sam "Prices.md" "Tea 3")]
        (is (= [:draft 1 [["Hours.md" nil "Monday"]]] (what hours)))
        (is (= [:open 1 [["Prices.md" nil "Tea 3"]]] (what prices)) "without Kim's draft")
        (testing "each goes on with their own"
          (let [again (write! kim "Hours.md" "Monday and Friday")]
            (is (= (:id hours) (:id again)))
            (is (= [:draft 2 [["Hours.md" nil "Monday and Friday"]]] (what again)))))
        (testing "a change of the same page builds on the draft that it contains"
          (let [on-top (write! sam "Hours.md" "Monday to Friday")]
            (is (= (:id hours) (get-in on-top [:builds-on :id])))
            (is (= [:draft 1 [["Hours.md" "Monday and Friday" "Monday to Friday"]]] (what on-top)))))
        (testing "in the thread of their own draft everybody can ask, elsewhere not"
          (doseq [[route offered] [["luna" {kim [false ["luna"]], sam [true ["luna"]]}]
                                   ["gone" {kim [false []], sam [true ["luna"]]}]]
                  :let [with-route (fn [desk]
                                     (-> desk (assoc-in [:models :routes] ["luna"])
                                         (update :state #(atom (assoc-in @% [:roster agent :route] route)))))
                        host (update host :lookup #(comp with-route %))]]
            (is (= offered (into {} (for [actor [kim sam] :let [{:keys [manage-agents? agents]} (c/proposal host actor (:id hours))]]
                                      [actor [manage-agents? (mapv :route agents)]])))
                "others only with the model that the owner chose"))
          (is (= [:draft 3 [["Hours.md" nil "Every day"]]] (what (write! kim "Hours.md" "Every day" {:review (:id hours)}))))
          (is (= :denied (refused host kim :ask-model {:room room :agent agent :text "Change it" :review (:id prices)}))))))))

(deftest what-an-agent-keeps-is-not-for-everyone
  ;; Notes were lent to the room and taken back. The agent's workspace and the
  ;; records of its Runs still quote them.
  (with-team
    (fn [{:keys [host sam kim room change! ask!]}]
      (change! sam {:ask "room"})
      (let [notes (get-in (do! host sam :create-memory {:title "Notes"}) [:receipt :id])
            link #(do! host sam :link-memory (merge {:destination room :memory notes} %))
            records "(do (require '[is.simm.room-query :as chat] '[datahike.api :as d]) (count (d/q '[:find ?t :where [_ :message/content ?t]] (chat/db))))"
            seen (atom nil)
            look (fn [{:keys [step results system]}]
                   (case step
                     0 (scripted/tool-call "shell" {:command "cat /private.md || echo nothing"} 0)
                     1 (scripted/tool-call "clojure_eval" {:code records} 0)
                     (do (reset! seen {:system system :results results}) "Looked.")))
            looked (fn [actor] (is (= :completed (:status (ask! actor "Look")))) @seen)]
        (link {:mode "attach" :permission "read"})
        (scripted/with-model* (fn [{:keys [step]}]
                      (if (zero? step) (scripted/tool-call "shell" {:command "echo from-notes > /private.md"} 0) "Kept."))
          #(ask! sam "Read the notes"))
        (scripted/with-model* look
          (fn []
            (testing "while everyone may read them, the agent is the same for everyone"
              (let [{[file rows] :results} (looked kim)]
                (is (re-find #"from-notes" file))
                (is (re-find #"\d" rows))
                (is (not (re-find #"unavailable" rows)))))
            (link {:mode "detach"})
            (testing "afterwards others work without what it kept"
              (let [{[file rows] :results :keys [system]} (looked kim)]
                (is (not (re-find #"from-notes" file)))
                (is (re-find #"unavailable" rows) rows)
                (is (re-find #"cannot query the records" system))))
            (testing "and the owner as before"
              (let [{[file rows] :results} (looked sam)]
                (is (re-find #"from-notes" file))
                (is (not (re-find #"unavailable" rows)))))))))))

(deftest an-agent-reaches-what-its-room-gets-later
  ;; Its workspace was opened before, and keeps its files and definitions.
  (with-team
    (fn [{:keys [host sam room ask! request]}]
      (let [memory! (fn [title]
                      (let [id (get-in (do! host sam :create-memory {:title title}) [:receipt :id])]
                        (files/save! ((:file-conn host) id) sam {:command (c/id) :basis "empty" :generation 1 :memory id
                                                                 :path "Plan.md" :text (str "The plan of " title)})
                        id))
            link (fn [memory permission] {:destination room :memory memory :mode "attach" :permission permission})
            shell! (fn [& commands]
                     (let [seen (atom nil)]
                       (scripted/with-model* (fn [{:keys [step results]}]
                                     (if-let [command (nth commands step nil)]
                                       (scripted/tool-call "shell" {:command command} 0)
                                       (do (reset! seen (vec results)) "Done.")))
                         #(is (= :completed (:status (ask! sam "Go on")))))
                       @seen))
            [notes plans] (map memory! ["Notes" "Plans"])]
        (do! host sam :link-memory (link notes "read"))
        (shell! "echo kept > /private.md")
        (testing "not while it works, since a Run keeps what it began with"
          (let [asked (promise) resume (promise)]
            (scripted/with-model* (fn [_] (deliver asked true) (deref resume 30000 nil) "Done.")
              (fn []
                (do! host sam :ask-model (request "Wait"))
                (is (deref asked 30000 nil))
                (is (= :busy (refused host sam :link-memory (link plans "propose"))))
                (is (= :busy (refused host sam :link-memory (link notes "propose"))))
                (deliver resume true)
                (finish! host room)))))
        (do! host sam :link-memory (link plans "propose"))
        (do! host sam :link-memory (link notes "propose"))
        (let [change #(str "echo changed >> /memories/" % "/Plan.md")
              [private notes-file plans-file] (shell! "cat /private.md" (str "cat /memories/" notes "/Plan.md")
                                                      (str "cat /memories/" plans "/Plan.md") (change notes) (change plans))]
          (is (re-find #"kept" private))
          (is (re-find #"The plan of Notes" notes-file))
          (is (re-find #"The plan of Plans" plans-file)))
        (testing "its changes there are proposed as anywhere, and stay in its workspace"
          (let [run (first (:run-order @(:state (desk host room))))]
            (is (= #{notes plans} (set (map :memory (get-in (ops/invoke! host sam :model-run {:room room :run run}) [:run :changes]))))))
          (is (re-find #"changed" (first (shell! (str "cat /memories/" plans "/Plan.md")))))
          (is (= "The plan of Plans" (files/source ((:file-conn host) plans) "Plan.md" (files/head ((:file-conn host) plans))))))))))

(deftest a-new-owner-starts-with-fresh-agents
  ;; As above, but then the room changes hands. What Sam alone may read must
  ;; not come along with the agent.
  (with-team
    (fn [{:keys [host sam kim room ask! request]}]
      (let [notes (get-in (do! host sam :create-memory {:title "Notes"}) [:receipt :id])
            link #(do! host sam :link-memory (merge {:destination room :memory notes} %))
            keep! (fn [actor text]
                    (scripted/with-model* (fn [{:keys [step]}]
                                  (if (zero? step) (scripted/tool-call "shell" {:command (str "echo " text " > /private.md")} 0) "Kept."))
                      #(is (= :completed (:status (ask! actor "Keep this"))))))
            look (fn [actor]
                   (let [seen (atom nil)]
                     (scripted/with-model* (fn [{:keys [step results system]}]
                                   (case step
                                     0 (scripted/tool-call "shell" {:command "cat /private.md || echo nothing"} 0)
                                     1 (scripted/tool-call "clojure_eval" {:code "(do (require '[is.simm.room-query :as chat]) (some? (chat/db)))"} 0)
                                     (do (reset! seen {:file (first results) :rows (second results)
                                                       :told? (boolean (re-find #"cannot query the records" system))}) "Looked.")))
                       #(is (= :completed (:status (ask! actor "Look")))))
                     @seen))
            hand-over! #(do! host %1 :transfer {:room room :person %2})]
        (link {:mode "attach" :permission "read"})
        (keep! sam "from-notes")
        (link {:mode "detach"})
        (testing "the next owner gets neither its files nor the old records"
          (hand-over! sam kim)
          (is (empty? (:workspaces (:models (view host kim room)))))
          (let [{:keys [file rows told?]} (look kim)]
            (is (re-find #"nothing" file))
            (is (re-find #"unavailable" rows) rows)
            (is told?)))
        (testing "from then on it keeps things as for any owner"
          (keep! kim "from-kim")
          (is (re-find #"from-kim" (:file (look kim)))))
        (testing "and whoever gets the room back reads again what was theirs"
          (hand-over! kim sam)
          (let [{:keys [file rows told?]} (look sam)]
            (is (re-find #"nothing" file))
            (is (not (re-find #"unavailable" rows)) rows)
            (is (not told?))))
        (testing "a Run that is active ends, and is not paid by the old owner any longer"
          (let [asked (promise) resume (promise)]
            (scripted/with-model* (fn [_] (deliver asked true) (deref resume 30000 nil) "Done.")
              (fn []
                (let [run (get-in (do! host sam :ask-model (request "Compare")) [:receipt :run])]
                  (is (deref asked 30000 nil))
                  (hand-over! sam kim)
                  (deliver resume true)
                  (finish! host room)
                  (is (= :cancelled (:status (run-of host room run)))))))
            (is (empty? (held host room)))
            (is (empty? (:workspaces (:models (view host kim room)))))))))))

(deftest programs-do-not-outlast-a-handover
  ;; Programs are saved for the next start of the server, also when it was
  ;; stopped before it could end them.
  (c/with-company {:prepare c/team}
    (fn [{:keys [sam kim room agent open]}]
      (let [forgotten (atom [])]
        (try
          (open (fn [host]
                  (scripted/with-model* (constantly "Here.")
                    #(do! host sam :ask-model {:room room :agent agent :text "Look"}))
                  (finish! host room)
                  (programs/keep-in! {:end! identity :forget! #(swap! forgotten conj %)})
                  (with-redefs [turn/change-hands! (constantly nil)]
                    (do! host sam :transfer {:room room :person kim}))))
          (reset! forgotten [])
          (open (fn [_] (is (some #(str/starts-with? % room) @forgotten))))
          (finally (programs/keep-in! nil)))))))

(deftest what-fails-before-an-agent-starts-stops-nobody-else
  (with-team
    (fn [{:keys [host sam room ask!]}]
      (scripted/with-model* (constantly "Here.")
        (fn []
          (let [{:keys [status]} (with-redefs [memory-fs/catch-up! (fn [& _] (throw (ex-info "The disk is full" {})))]
                                   (ask! sam "Compare"))]
            (is (= :failed status))
            (is (empty? (held host room)) "and costs nothing"))
          (is (= :completed (:status (ask! sam "Compare")))))))))

(deftest an-agent-may-stay-silent
  (with-team
    (fn [{:keys [host sam kim room change! ask!]}]
      (change! sam {:ask "room" :answers "decides"})
      (is (= ["decides"] (keep :answers (:agents (view host kim room)))))
      (do! host kim :post {:room room :text "The venue is booked for May"})
      (let [task (atom nil)
            aside (fn [] {:unaddressed true})]
        (scripted/with-model* (fn [request] (reset! task (:task request)) (if (re-find #"when is it" (:task request)) "In May." "[SKIP]"))
          (fn []
            (testing "it reads along and says nothing"
              (is (:silent? (ask! sam "Great, thanks" (aside))))
              (is (re-find #"The venue is booked for May" @task))
              (is (re-find #"names nobody" @task))
              (let [chat (:chat (view host kim room))]
                (is (= ["The venue is booked for May" "Great, thanks"] (mapv :text chat)))
                (is (every? (comp empty? :audience) chat) "the message was for the room")))
            (testing "or answers"
              (is (:published? (ask! kim "Remind me, when is it" (aside))))
              (is (= "In May." (:text (peek (:chat (view host sam room))))))
              (is (:published? (ask! kim "And the party, when is it" (aside))))
              (is (nil? (:reply (peek (pop (:chat (view host sam room)))))) "it does not look like a reply"))
            (testing "a message that names it is not left to its judgement"
              (ask! kim "@mira when is it")
              (is (not (re-find #"names nobody" @task))))))))))

(deftest a-room-has-its-own-limit
  (with-team
    (fn [{:keys [host sam kim admin room change! ask! request]}]
      (change! sam {:ask "room"})
      (let [limit! (fn [actor n] (ops/invoke! host actor :set-room-limit (cond-> {:command (c/id) :room room} n (assoc :microdollars n))))
            budget #(get-in (view host sam room) [:models :budget])
            other (c/room! host sam "Other")]
        (is (= [:denied :denied] (map #(:error (limit! % 1000)) [kim admin])))
        (is (= {:spent 0 :held 0} (budget)))
        (is (:receipt (limit! sam 1000000)))
        (scripted/with-model* (constantly {:content "Yes." :usage {:input-tokens 0 :output-tokens 4000}})
          (fn []
            (testing "what agents spend here counts, whoever asked"
              (ask! kim "One") (ask! sam "Two")
              (is (= {:spent 8000 :held 0 :limit 1000000} (budget))))
            (testing "once it is used up they stop, and say why"
              (limit! sam 8000)
              (is (= [:room-spent :room-spent] (map #(refused host % :ask-model (request "Three")) [kim sam])))
              (is (= [:room-spent :room-spent] (map #(get-in (view host % room) [:models :unfunded]) [kim sam])))
              (is (< 9000000 (:available (money host sam))) "their owner has credit for other rooms")
              (is (nil? (:error (credit/room-budget @(:organization host) (parse-uuid other)))))
              (do! host kim :post {:room room :text "We go on without"}))
            (testing "a Run that no longer fits says so too"
              (limit! sam 8100)
              (let [run (ask! sam "Four")]
                (is (= :failed (:status run)))
                (is (= :room-limit (:failure (turn/receipt (desk host room) (:run run)))))
                (is (= :room-limit (some #(get-in % [:model-run :failure]) (:chat (view host kim room)))))))
            (testing "without a limit it works again"
              (limit! sam nil)
              (is (= {:spent 8000 :held 0} (budget)))
              (is (= :completed (:status (ask! kim "Five")))))))))))
