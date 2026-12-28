(ns is.simm.desktop.memory-tools-test
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.roster :as roster]
            [dvergr.agent.run :as run]
            [dvergr.discourse :as d]
            [dvergr.resource :as r]
            [dvergr.resource.lifecycle :as lifecycle]
            [dvergr.room.capabilities :as caps]
            [dvergr.room.resident :as resident]
            [dvergr.tools :as tools]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.memory-tools :as memory-tools]
            [is.simm.desktop.run-authority :as authority]))

(defn- uuid [] (str (random-uuid)))

(defn- fixture
  "One room with one assignment and one note in its Memory."
  [exercise]
  (c/with-rooms {}
    (fn [{actor :owner :keys [open]}]
      (open
       (fn [host]
         (let [agent (uuid) call (c/as host actor) conn ((:file-conn host) c/memory)]
           (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                           :persona "reviewer" :policy "manual"})))
           (is (:receipt (files/save! conn "owner" {:memory c/memory :generation 1 :command (uuid)
                                                   :basis (files/head conn) :path "Procedures/Intake.md"
                                                   :text "# Intake\nCheck the contract."})))
           (exercise {:host host :call call :actor actor :agent agent
                      :endpoint (get-in @(:state host) [:roster agent :actor])})))))))

(defn- start-control-run!
  "A live Run of endpoint whose trigger was sent by from."
  [{:keys [host]} endpoint from]
  (let [control (:control host)
        id (random-uuid)
        msg (d/message (keyword from) nil "Read the intake procedure." nil {:role :user})]
    (d/post! control msg)
    (run/start! control endpoint msg nil {:id id})
    id))

(defn- start-run!
  "Record the same ceiling as a Simmis turn, alongside the live Dvergr Run."
  [{:keys [host agent actor] :as f} endpoint from]
  (let [pinned (discovery/authority (authority/agent-catalog host actor c/room agent))
        id (start-control-run! f endpoint from)]
    (swap! (:state host) assoc-in [:turns (str id)]
           {:status :running :endpoint endpoint :memory-authority pinned})
    id))

(defn- read! [{:keys [host]} endpoint run-id tool input]
  (let [result (tools/execute tool input {:control-room (:control host) :actor endpoint :run-id run-id
                                          :tools (tools/normalize-tools memory-tools/tool-keys)})]
    (if (= :success (:type result))
      (edn/read-string (:content result))
      (or (:reason (:authorization result)) (:error result)))))

(deftest an-agent-reads-the-book-of-a-memory-and-cannot-post
  (fixture
   (fn [{:keys [endpoint actor call host] :as f}]
     (let [id (start-run! f endpoint actor)
           book (fn [input] (read! f endpoint id "simmis_book" (assoc input :memory c/memory)))
           path {:room c/room :memory c/memory :generation 1}]
       (is (re-find #"missing" (book {})) "no book yet")
       (is (:receipt (call :create-book (assoc path :command (uuid) :title "Northwind" :currency "CAD"))))
       (is (:receipt (call :post-entry (assoc path :command (uuid) :date "2026-12-01" :note "Opening capital"
                                              :lines "Assets:Bank 100\nEquity:Owner -100"))))
       (is (= ["Opening capital"] (map :narration (:rows (book {:view "journal" :through "2026-12-31"})))))
       (is (= "100.00" (get-in (book {:view "ledger" :account "Assets:Bank" :through "2026-12-31"}) [:rows 0 :running])))
       (is (re-find #"invalid" (book {:view "everything"})))
       (is (re-find #"denied" (read! f endpoint id "simmis_book" {:memory c/other-memory})))
       (is (re-find #"denied" (read! f :someone-else id "simmis_book" {:memory c/memory})))
       (is (:book? (discovery/summary ((:file-conn host) c/memory))))
       (run/finish! id :completed)))))

(deftest every-call-is-checked-against-the-live-run-and-its-principals
  (fixture
   (fn [{:keys [endpoint actor agent call] :as f}]
     (let [id (start-run! f endpoint actor)
           files memory-tools/files-tool-name]
       (testing "the assignment reads what its owner may, as the owner's Run"
         (is (= [{:path "Procedures" :folder? true}] (:files (read! f endpoint id files {:memory c/memory :folder "/"}))))
         (is (= "# Intake\nCheck the contract."
                (:text (read! f endpoint id files {"memory" c/memory "path" "Procedures/Intake.md"}))))
         (let [page (read! f endpoint id memory-tools/knowledge-tool-name
                           {:memory c/memory :path "Procedures/Intake.md"})]
           (is (map? (:root page)))
           (is (= (files/head ((get-in f [:host :file-conn]) c/memory)) (:head page)))))
       (testing "refusals"
         (is (re-find #"denied" (read! f endpoint id files {:memory c/other-memory :folder "/"})))
         (is (re-find #"denied" (read! f endpoint id "simmis_wiki" {:memory c/other-memory})))
         (is (re-find #"denied" (read! f :someone-else id files {:memory c/memory :folder "/"})))
         (is (re-find #"denied" (read! f endpoint (random-uuid) files {:memory c/memory :folder "/"})))
         (let [unadmitted (start-control-run! f endpoint actor)]
           (is (re-find #"denied" (read! f endpoint unadmitted files {:memory c/memory :folder "/"}))
               "a live Dvergr Run without a Simmis turn has no Memory access")
           (run/finish! unadmitted :completed))
         (let [stranger (start-run! f endpoint (uuid))]
           (is (re-find #"denied" (read! f endpoint stranger files {:memory c/memory :folder "/"}))
               "a Run started by someone without access to the room")
           (run/finish! stranger :completed)))
       (testing "a paused assignment reads nothing, even in a Run that is still live"
         (is (:receipt (call :set-agent {:command (uuid) :agent agent :policy "pause"
                                         :basis (:agent-version (call :workspace {}))})))
         (is (re-find #"denied" (read! f endpoint id files {:memory c/memory :folder "/"})))
         (is (:receipt (call :set-agent {:command (uuid) :agent agent :policy "manual"
                                         :basis (:agent-version (call :workspace {}))})))
         (is (re-find #"denied" (read! f endpoint id files {:memory c/memory :folder "/"}))
             "resuming the assignment cannot restore the old Run's admission")
         (let [fresh (start-run! f endpoint actor)]
           (is (= "Procedures" (get-in (read! f endpoint fresh files {:memory c/memory :folder "/"}) [:files 0 :path])))
           (run/finish! fresh :completed)
           (is (re-find #"denied" (read! f endpoint fresh files {:memory c/memory :folder "/"})))))
       (testing "an ended Run reads nothing"
         (run/finish! id :completed)
         (is (re-find #"denied" (read! f endpoint id files {:memory c/memory :folder "/"}))))))))

(deftest a-run-reads-through-its-dvergr-operation-table
  (fixture
   (fn [{:keys [host endpoint actor] :as f}]
     (let [control (:control host)
           id (start-run! f endpoint actor)
           _ (r/pay-in! control {:who "Test" :why "This Run" :microdollars 1000})
           _ (r/allocate-run! control id nil {r/microdollars 1000M} allowance/policy)
           ops (caps/operations {:control control :run id :roster (roster/make-roster)
                                 :delegation-policy {:tools memory-tools/tool-keys :providers #{} :sandboxes #{#{}}}}
                                {:files {:tool :simmis-memory-files}})
           resident (resident/open!
                     {:grant {:room (:id control) :actor endpoint :operations ops}
                      :timeout-ms 30000
                      :source "(require '[org.replikativ.spindel.core :as sp] '[room :as room])
                               (sp/task
                                 (loop [cursor inbox]
                                   (when-let [[event tail] (sp/await cursor)]
                                     (let [answer (room/perform (:op event) (:task event))]
                                       (room/commit (:id event) nil answer)
                                       (recur tail)))))"})]
       (try
         (let [answer (resident/step! resident {:id (random-uuid) :op :files :task {:memory c/memory :folder "/"}})]
           (is (= :success (:type answer)))
           (is (= "Procedures" (get-in (edn/read-string (:content answer)) [:files 0 :path]))))
         (is (= :error (:type (resident/step! resident {:id (random-uuid) :op :files :task {:memory c/other-memory :folder "/"}}))))
         (finally
           (resident/close! resident)
           (run/finish! id :completed)
           (lifecycle/close-wallet! control (r/run-wallet-id id))
           (is (= :sealed (:state (lifecycle/await-closed! control (r/run-wallet-id id) 10000))))))))))
