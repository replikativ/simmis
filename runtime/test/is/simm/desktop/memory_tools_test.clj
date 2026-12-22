(ns is.simm.desktop.memory-tools-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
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
            [is.simm.desktop.files :as files]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.memory-tools :as memory-tools]
            [is.simm.desktop.operations :as ops]))

(defn- uuid [] (str (random-uuid)))

(defn- temp [prefix]
  (.toFile (java.nio.file.Files/createTempDirectory prefix (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- fixture
  "A studio desk with one assignment, a file store holding one note in the
   team Memory, and the Memory tools bound to the host."
  [exercise]
  (let [path (temp "simmis-tools-") root (temp "simmis-tools-memory-")
        actor (uuid) agent (uuid)]
    (try
      (ledger/with-studio path
        (fn [room]
          (ops/with-workspace room nil actor {actor "Owner"} nil (constantly nil)
            (fn [desk]
              (files/with-stores root
                (fn [lookup]
                  (let [host (assoc desk :file-conn lookup)
                        call (partial ops/invoke! host actor)
                        conn (lookup "team")]
                    (is (:receipt (call :add-agent {:command agent :basis 0 :name "Ada" :handle "ada"
                                                    :persona "reviewer" :policy "manual"})))
                    (is (:receipt (files/save! conn "owner" {:memory "team" :generation 1 :command (uuid)
                                                            :basis (files/head conn) :path "Procedures/Intake.md"
                                                            :text "# Intake\nCheck the contract."})))
                    (ops/with-memory-tools host
                      #(exercise {:host host :call call :actor actor :agent agent
                                  :endpoint (get-in @(:state host) [:roster agent :actor])})))))))))
      (finally (doseq [dir [path root] file (reverse (file-seq dir))] (io/delete-file file true))))))

(defn- start-run!
  "A live Run of endpoint whose trigger was sent by from."
  [{:keys [host]} endpoint from]
  (let [control (:control host)
        id (random-uuid)
        msg (d/message (keyword from) nil "Read the intake procedure." nil {:role :user})]
    (d/post! control msg)
    (run/start! control endpoint msg nil {:id id})
    id))

(defn- read! [{:keys [host]} endpoint run-id tool input]
  (let [result (tools/execute tool input {:control-room (:control host) :actor endpoint :run-id run-id
                                          :tools (tools/normalize-tools memory-tools/tool-keys)})]
    (if (= :success (:type result))
      (edn/read-string (:content result))
      (or (:reason (:authorization result)) (:error result)))))

(deftest every-call-is-checked-against-the-live-run-and-its-principals
  (fixture
   (fn [{:keys [endpoint actor agent call] :as f}]
     (let [id (start-run! f endpoint actor)
           files memory-tools/files-tool-name]
       (testing "the assignment reads what its owner may, as the owner's Run"
         (is (= [{:path "Procedures" :folder? true}] (:files (read! f endpoint id files {:memory "team" :folder "/"}))))
         (is (= "# Intake\nCheck the contract."
                (:text (read! f endpoint id files {"memory" "team" "path" "Procedures/Intake.md"}))))
         (let [page (read! f endpoint id memory-tools/knowledge-tool-name
                           {:memory "team" :path "Procedures/Intake.md"})]
           (is (map? (:root page)))
           (is (= (files/head ((get-in f [:host :file-conn]) "team")) (:head page)))))
       (testing "refusals"
         (is (re-find #"denied" (read! f endpoint id files {:memory "studio" :folder "/"})))
         (is (re-find #"denied" (read! f endpoint id "simmis_wiki" {:memory "studio"})))
         (is (re-find #"denied" (read! f :someone-else id files {:memory "team" :folder "/"})))
         (is (re-find #"denied" (read! f endpoint (random-uuid) files {:memory "team" :folder "/"})))
         (let [stranger (start-run! f endpoint (uuid))]
           (is (re-find #"denied" (read! f endpoint stranger files {:memory "team" :folder "/"}))
               "a Run started by someone without access to the room")
           (run/finish! stranger :completed)))
       (testing "a paused assignment reads nothing, even in a Run that is still live"
         (is (:receipt (call :set-agent {:command (uuid) :agent agent :policy "pause"
                                         :basis (:agent-version (call :workspace {}))})))
         (is (re-find #"denied" (read! f endpoint id files {:memory "team" :folder "/"})))
         (is (:receipt (call :set-agent {:command (uuid) :agent agent :policy "manual"
                                         :basis (:agent-version (call :workspace {}))})))
         (is (= "Procedures" (get-in (read! f endpoint id files {:memory "team" :folder "/"}) [:files 0 :path]))))
       (testing "an ended Run reads nothing"
         (run/finish! id :completed)
         (is (re-find #"denied" (read! f endpoint id files {:memory "team" :folder "/"}))))))))

(deftest a-run-reads-through-its-dvergr-operation-table
  (fixture
   (fn [{:keys [host endpoint actor] :as f}]
     (let [control (:control host)
           id (start-run! f endpoint actor)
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
         (let [answer (resident/step! resident {:id (random-uuid) :op :files :task {:memory "team" :folder "/"}})]
           (is (= :success (:type answer)))
           (is (= "Procedures" (get-in (edn/read-string (:content answer)) [:files 0 :path]))))
         (is (= :error (:type (resident/step! resident {:id (random-uuid) :op :files :task {:memory "studio" :folder "/"}}))))
         (finally
           (resident/close! resident)
           (run/finish! id :completed)
           (lifecycle/close-wallet! control (r/run-wallet-id id))
           (is (= :sealed (:state (lifecycle/await-closed! control (r/run-wallet-id id) 10000))))))))))
