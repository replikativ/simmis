(ns is.simm.lab.replay
  "Synthetic host-side S7 rehearsal. The output is privileged operator evidence."
  (:require [clojure.java.io :as io]
            [dvergr.discourse :as d]
            [dvergr.resource :as r]
            [dvergr.room.communication :as comm]
            [dvergr.room.ownership :as own]
            [dvergr.room.store.memory :as memory]
            [dvergr.runtime.ctx :as ctx]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.examples.funding :as funding]
            [is.simm.intake.host :as intake]
            [is.simm.lab.host :as h]
            [is.simm.lab.windows :as windows]
            [is.simm.rooms.journal :as journal]
            [jsonista.core :as json]
            [org.replikativ.spindel.core :as sp]))

(defn check [condition label]
  (when-not condition (throw (ex-info label {}))))

(defn- denied? [f]
  (try (f) false (catch clojure.lang.ExceptionInfo e (= :denied (:type (ex-data e))))))

(def reviewer
  "(require '[org.replikativ.spindel.core :as sp])
   (sp/task (let [[msg _] (sp/await inbox)]
              {:reply (str (:content msg) \" Confirm the preferred language for the call.\")}))")

(defn- close-branch! [room version]
  (let [base (d/messages room)
        child (d/fork-room room {:isolation :ctx :clone-participants? false})
        text "Send the checklist automatically."
        result (try
                 (check (= (mapv :id base) (mapv :id (d/messages child))) "Wrong cut")
                 (d/post! child (d/message :candidate :ben text))
                 {:op :reject :actor :ana :basis version :branch (name (:id child))
                  :parent (name (:id room)) :text (:content (last (d/messages child)))
                  :reason "The team requires a human review before sending."}
                 (finally (d/discard child)))]
    (check (and (= text (:text result)) (= base (d/messages room))) "Branch leaked")
    result))

(defn- scenario [host room control run]
  (let [ana (h/session! host :ana)
        ben (h/session! host :ben)
        frames (atom [])
        reply (promise)
        balance #(get (r/run-balance control run) intake/unit 0M)
        initial (balance)
        pinned-view (atom nil)
        capture (fn [title description]
                  (let [s (h/read-state host)
                        ben-view (try (h/observe host ben :matter)
                                      (catch clojure.lang.ExceptionInfo e
                                        (when-not (= :denied (:type (ex-data e))) (throw e))
                                        nil))]
                    (reset! pinned-view ben-view)
                    (swap! frames conj
                           (assoc (select-keys s [:page :version :task :reader? :epoch :experiment])
                                  :title title :description description :left (balance)
                                  :events (journal/events host)
                                  :ben ben-view :lobby (:title (h/observe host ben :lobby))
                                  :chat (mapv #(select-keys % [:from :to :content :id]) (d/messages room))))))]
    (d/join room (d/participant {:id :ana :on-message (fn [_ _] (sp/task nil))}))
    (d/join room (d/participant {:id :ben :on-message
                                 (fn [_ m] (sp/task (when (= :guide (:from m)) (deliver reply m)) nil))}))
    (comm/join! room {:id :guide :receive-from #{:ben} :source reviewer})
    (h/append! host {:op :write :actor :ana :text "Ask the applicant for a callback time."})
    (let [pinned (h/observe host ben :matter)
          debit (random-uuid)]
      (capture "Ana creates a Memory page" "Both team members can read the initial checklist. No work has been charged.")
      (d/post! room (d/message :ben :ana "Please review the callback checklist in Memory · revision 1."))
      (capture "Ben links the checklist" "A conversation references the saved revision. Reading the page and posting a message cost no assessment units.")
      (check (= :committed (:status (r/consume! control run {:id debit :resources {intake/unit 1M}})))
             "Debit refused")
      (d/post! room (d/message :ben :guide (:page pinned)))
      (let [answer (deref reply 15000 nil)]
        (check (and answer (= :guide (:from answer))) "No SCI reply")
        (h/append! host {:op :propose :actor :guide :basis (:version pinned) :text (:content answer)
                         :message (:id answer) :debit debit}))
      (capture "Guide proposes a revision" "Guide suggests asking about language. The host charged one assessment unit. The shared page still shows the original.")
      (let [task (:task (h/observe host ana :matter))
            command {:command (str (random-uuid)) :basis (:position task)}
            caller (h/mcp host ana)
            reader (h/mcp host ben)]
        (check (= [task] (h/tasks host ana) (h/tasks host ben)) "Different tasks")
        (check (try (h/decide! host ana (assoc command :basis 42)) false
                    (catch clojure.lang.ExceptionInfo e (= "Stale review" (ex-message e))))
               "Stale proposal was accepted")
        (check (true? (get-in (reader command) [:result :isError])) "Reader could decide")
        (let [response (caller command)
              ack (get-in response [:result :content 0 :text])]
          (check (and ack (not (get-in response [:result :isError]))) "MCP failed")
          (capture "Ana approves through MCP" "The decision and new page revision are durable. The rehearsal drops the acknowledgement before the caller can use it.")
          (swap! (:sessions host) dissoc ana)
          (check (denied? #(h/observe host ana :matter)) "Old session survived")
          (let [new-ana (h/session! host :ana)
                before (journal/events host)
                receipt (h/decide! host new-ana command)]
            (check (= (json/read-value ack) (json/read-value (json/write-value-as-string receipt)))
                   "Receipt mismatch")
            (check (= before (journal/events host)) "Retry wrote again")
            (check (try (h/decide! host new-ana (update command :basis inc)) false
                        (catch clojure.lang.ExceptionInfo e (= "Conflicting retry" (ex-message e))))
                   "Conflicting retry passed")
            (capture "A retry returns the same receipt" "Ana reconnects and resubmits the same command. No extra decision, revision or debit appears.")))
        (h/append! host {:op :access :actor :ana :grant false})
        (check (and (denied? #(h/observe host ben :matter)) (= :lobby (:scope (h/observe host ben :lobby)))
                    (true? (get-in (reader command) [:result :isError]))) "Revocation failed")
        (capture "Ben loses matter access" "Ben can still open the office lobby. His matter read and MCP command are refused. This operator replay retains the evidence.")
        (check (empty? (h/tasks host ben)) "Withdrawn matter in tasks")
        (check (nil? @pinned-view) "Pinned matter still visible")
        (h/append! host {:op :access :actor :ana :grant true})
        (let [fresh (h/observe host ben :matter)]
          (check (and (not= (:epoch pinned) (:epoch fresh)) (= (:text task) (:page fresh))) "Regrant failed")
          (capture "Access returns on a new generation" "The old pinned response belongs to a previous generation. Ben receives the approved checklist on a fresh read.")
          (swap! pinned-view (fn [s] (if (= (:epoch s) (:epoch pinned)) pinned s)))
          (check (= fresh @pinned-view) "Late response restored old data")
          (h/append! host (close-branch! room (:version fresh)))
          (check (= fresh (h/observe host ben :matter)) "Rejection changed the matter")
          (capture "Ana rejects an experiment" "A fork of the conversation proposed automatic sending. No message left the simulation. The child was discarded. Its proposal and reason remain in the journal.")))
      (check (= 1M (- initial (balance))) "Incorrect spend")
      {:frames @frames :initial initial :run (str run) :workflow (str (:workflow host))})))

(defn rehearse! [path]
  (ledger/with-room
   path "20000000-0000-4000-8000-000000000001" "Synthetic replay"
   (fn [control]
     (r/install-unit! control {:symbol intake/unit :precision 0})
     (r/mint! control {:id (random-uuid) :resources {intake/unit 500M}})
     (funding/with-run! control nil {intake/unit 500M}
     (fn [run]
     (let [conn (get-in control [:store :conn])
           workflow (random-uuid)]
       (journal/install! conn)
       (own/install! conn)
       (let [ticket (own/acquire! conn workflow (random-uuid) nil)]
         (try
           (let [room (d/make-room {:id :matter :ctx (ctx/world) :store (memory/make)})]
             (try
               (scenario {:sessions (atom {}) :conn conn :ticket ticket :workflow workflow}
                         room control run)
               (finally (d/close-room! room))))
           (finally (own/release! conn ticket))))))))))

(defn -main [path output]
  (try
    (let [report (assoc (rehearse! path) :measurements (windows/experiment))]
      (spit (io/file output) (json/write-value-as-string report))
      (println "Verified" (count (:frames report)) "frames"))
    (finally (shutdown-agents))))
