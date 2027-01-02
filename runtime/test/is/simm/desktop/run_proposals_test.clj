(ns is.simm.desktop.run-proposals-test
  "What a Run proposes, and what a decision about it does."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.checkpoint :as checkpoint]
            [dvergr.agent.workspace :as ws]
            [dvergr.discourse :as d]
            [dvergr.room.store :as store]
            [geschichte.repo :as repo]
            [geschichte.workspace :as gw]
            [is.simm.desktop.collections :as collections]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.discovery :as discovery]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.office-test :as office]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.scripted :refer [uuid with-model tool-call budget fixture join! proposed texts decide! with-composite write-both!]]
            [is.simm.memory :as memory]
            [is.simm.schema.managed :as managed]
            [jsonista.core :as json]))

(deftest office-proposal-survives-restart
  (fixture
   (fn [open request]
     (let [decision (atom nil)
           base (atom nil)
           call-for (fn [host] (c/as host (:owner host)))
           path "Budget.xlsx"
           documents (office/documents)
           edit (str "(do (require '[simmis.memory :as mem] '[datahike.api :as d]
                              '[simmis.office :as office] '[babashka.fs :as fs])
                     (let [db (:db (mem/open \"" c/memory "\"))
                           previous (d/q '[:find ?v . :where [?c :code.form/name \"Budget!B1\"] [?c :code.form/text ?v]] db)
                           path \"/memories/" c/memory "/Budget.xlsx\"
                           bytes (fs/read-all-bytes path)
                           wb (office/workbook bytes)
                           study (office/analyze wb {:ranges [\"Budget!B5\"] :inputs {\"Budget!B1\" 0.21}})]
                       (assert (= 21.0 (get-in study [:cells 1 :value :v])))
                       (fs/write-bytes path (office/edit bytes [{:sheet \"Budget\" :cell \"B1\" :number 0.21}]))
                       (doseq [name [\"Brief.docx\" \"Slides.pptx\" \"Brief.odt\" \"Slides.odp\" \"Data.ods\"]]
                         (let [p (str \"/memories/" c/memory "/\" name)
                               raw (fs/read-all-bytes p)
                               edited (office/correct raw (first (office/runs raw)) \"New plan\")]
                           (assert (= \"New plan\" (get-in (office/inspect p edited) [:entries 0 :text])))
                           (fs/write-bytes p edited)))
                       (str \"Prior value \" previous)))")]
       (open
        (fn [host _]
          (let [call (call-for host)
                conn ((:file-conn host) c/memory)
                result (atom nil)]
            (doseq [[file raw] (cons [path (office/workbook)] documents)]
              (files/save! conn (:owner host) (office/upload conn file raw)))
            (reset! base (files/head conn))
            (with-model
              (fn [{:keys [step results]}]
                (if (zero? step) (tool-call "clojure_eval" {:code edit} 7)
                    (do (reset! result (last results)) "Review Budget!B1")))
              (let [run (get-in (call :ask-model request) [:receipt :run])]
                (join! host 60000)
                (is (= :completed (:status (turn/receipt host run))) (pr-str (select-keys (get-in @(:state host) [:turns run]) [:run :reason :status :review-unavailable])))
                (is (str/includes? (str @result) "Prior value 0.19") (subs (str @result) 0 (min 320 (count (str @result)))))
                (let [review (proposed host run)
                      report (some #(when (= path (:path %)) (:office %)) (:changes review))]
                  (is (= (conj (set (map first documents)) path) (set (map :path (:changes review)))) (pr-str (select-keys review [:error])))
                  (is (not-any? (fn [change] (string? (:after change))) (:changes review)) "bytes are not text")
                  (is (= ["Budget!B1" "0.19" "0.21"] ((juxt :name :before :after) (first (:changes report)))))
                  (is (= ["Budget!B5"] (mapv :name (:affected report))))
                  (is (= @base (files/head conn)))
                  (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (office/dependencies @conn)))
                  (reset! decision review)))))))
       (open
        (fn [host _]
          (let [call (call-for host)
                conn ((:file-conn host) c/memory)
                snapshot @conn
                {:keys [id memory] :as report} (c/proposal host (:owner host) (:id @decision))]
            (is (= "0.21" (some #(when (= path (:path %)) (get-in % [:office :changes 0 :after])) (:changes report))))
            (let [fetch #(call :read-proposal {:memory memory :proposal id :path %1 :side %2})]
              (doseq [[side text] [["before" "Old plan"] ["after" "New plan"]]]
                (let [doc (:document (fetch "Brief.docx" side))
                      raw (.decode (java.util.Base64/getDecoder) ^String (:base64 doc))]
                  (is (= text (-> (is.simm.desktop.office/preview "Brief.docx" raw) :rows first :text)))))
              (is (= :missing (:error (fetch "Unrelated.docx" "after")))))
            (is (:receipt (decide! host @decision "accepted")))
            (let [head (files/head conn)]
              (is (not= @base head))
              (doseq [[file] documents]
                (is (= "New plan" (get-in (files/document conn {:path file}) [:office :rows 0 :text])) file))
              (is (= #{["Budget!B1" "0.21" "Budget!B5"]} (office/dependencies @conn)))
              (is (= #{["Budget!B1" "0.19" "Budget!B5"]} (office/dependencies snapshot)))
              (is (= id (files/publishing-review conn head)))
              (is (:receipt (decide! host @decision "accepted")))
              (is (= head (files/head conn)))))))))))

(deftest a-proposal-holds-a-whole-set-of-files
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              code "(doseq [i (range 60)] (spit (str \"Case/\" i \".md\") (str \"# Record \" i)))"]
          (with-model
            (fn [{:keys [step]}] (if (zero? step) (tool-call "clojure_eval" {:code code} 7) "Ready"))
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (join! host 60000)
              (is (nil? (get-in @(:state host) [:turns run :review-unavailable])))
              (is (= 60 (count (:changes (proposed host run)))))))))))))

(deftest a-proposal-survives-restart
  (doseq [decision ["accepted" "rejected"]]
    (fixture
     (fn [open request]
       (let [saved (atom nil)
             text "# A proposal\nKeep this private until adoption."
             path "Notes/Proposal.md"]
         (open
          (fn [host _]
            (let [call (c/as host (:owner host))]
              (with-model
                (fn [{:keys [step]}]
                  (if (zero? step)
                    (tool-call "write_file" {:path path :content text} 17)
                    "Ready"))
                (let [run (get-in (call :ask-model request) [:receipt :run])]
                  (join! host 60000)
                  (let [row (get-in @(:state host) [:turns run])
                        review (proposed host run)]
                    (is (= :completed (:status row)))
                    (is (= 17 (:charged (turn/receipt host run))))
                    (is (= (- budget 17) (:microdollars (turn/view host (:owner host)))))
                    (is (= {path text} (texts review)) (pr-str [review (:review-unavailable row)]))
                    (is (= [:open :ready "ada" (:owner host) [run]]
                           ((juxt :status (comp :state :merge) :agent :author :runs) review)))
                    (is (= {:state :base} (:main (first (:changes review)))))
                    (is (= ["Check draft" (:trigger row)] ((juxt :title :thread) review)))
                    (let [entry (first (c/proposals host (:owner host)))]
                      (is (= [[run] [path] :open] ((juxt :runs :paths :status) entry)))
                      (is (not (contains? entry :changes))))
                    (is (= "empty" (files/head ((:file-conn host) c/memory))))
                    (reset! saved {:run run :review review})))))))
         (open
          (fn [host _]
            (let [{:keys [review]} @saved
                  conn ((:file-conn host) c/memory)]
              (is (= {path text} (texts (c/proposal host (:owner host) (:id review)))))
              (is (= :stale (:error (decide! host (assoc review :tip (apply str (repeat 40 "0"))) decision))))
              (let [reply (decide! host review decision)] (is (:receipt reply) (pr-str reply)))
              (let [head (files/head conn)]
                ;; As after a lost acknowledgement.
                (is (:receipt (decide! host review decision)))
                (is (= (- budget 17) (:microdollars (turn/view host (:owner host)))))
                (is (= head (files/head conn)))
                (is (= (when (= decision "accepted") text) (files/source conn path head))))
              (is (= :decided (:error (decide! host review ({"accepted" "rejected" "rejected" "accepted"} decision))))))))
         (open
          (fn [host _]
            (let [call (c/as host (:owner host))
                  {:keys [run review]} @saved
                  view (proposed host run)
                  receipt (:run (call :model-run {:run run}))
                  refs (:changes receipt)
                  change (first refs)
                  graph (call :file-history {:room c/room :memory c/memory :generation 1})
                  commits (:history graph)]
              (is (= [(:id review) (keyword decision) {path text}] ((juxt :id :status texts) view)))
              (is (= 17 (:charged receipt)))
              (is (= (- budget 17) (:microdollars (turn/view host (:owner host)))))
              (is (= 1 (count refs)))
              (is (= [(:id review) [run] (keyword decision) [path]] ((juxt :id :runs :status :paths) change)))
              (is (not-any? change [:changes :text :main]))
              (is (= refs (get-in (call :run-history {:room c/room}) [:rows 0 :changes])))
              (let [linked (filter #(= run (get-in % [:model-run :run])) (:rows (call :message-history {:room c/room})))]
                (is (= #{(:trigger receipt) (:message receipt)} (set (map :id linked))))
                (is (every? #(= refs (:changes %)) linked)))
              (if (= decision "accepted")
                (do (is (empty? (:forks graph)))
                    (is (= (:revision view) (:revision (first commits))))
                    (is (= refs (:changes (first commits)))))
                (do (is (= (map :id refs) (map :id (:forks graph))))
                    (is (nil? (:revision view)))
                    (is (empty? commits))))))))))))

(deftest a-proposal-meets-later-changes-of-its-memory
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              path "Example.md"
              save #(files/save! conn (:owner host) {:command (uuid) :memory c/memory :generation 1
                                                     :basis (files/head conn) :path path :text %})]
          (save "Original")
          (with-model
            (fn [{:keys [step]}]
              (if (zero? step)
                (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") path) :content "Proposed"} 0)
                "Ready"))
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (join! host 60000)
              (let [review (proposed host run)]
                (is (= [["Original" "Proposed" path]] (mapv (juxt :before :after :path) (:changes review))))
                (save "Concurrent")
                (let [now (proposed host run)]
                  (is (= [:conflict [path]] ((juxt :state :paths) (:merge now))))
                  (is (= {:state :changed :text "Concurrent"} (:main (first (:changes now))))))
                (is (= :conflict (:error (decide! host review "accepted"))))
                (is (= "Concurrent" (files/source conn path (files/head conn))))
                ;; Whoever may decide about the Memory can still do so once the
                ;; agent may no longer work.
                (is (:receipt (call :set-agent {:agent (:agent request) :basis 1 :command (uuid) :policy "pause"})))
                (is (= [run] (:runs (proposed host run))))
                (is (:receipt (decide! host review "rejected")))
                (is (= "Concurrent" (files/source conn path (files/head conn)))))))))))))

(deftest refresh-after-review-does-not-drop-newer-work
  (doseq [decision ["accepted" "rejected"]]
    (fixture
     (fn [open request]
       (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                conn ((:file-conn host) c/memory)
                agent (:agent request)
                ask (fn []
                      (let [id (get-in (call :ask-model (assoc request :command (uuid))) [:receipt :run])]
                        (join! host 60000) id))
                run (with-model (fn [{:keys [step]}]
                                  (if (zero? step)
                                    (tool-call "write_file" {:path (str "/memories/" c/memory "/Story.md") :content "draft"} 0)
                                    "Ready"))
                      (ask))
                review (proposed host run)
                reset-cmd (fn [] (let [{:keys [position workspaces]} (turn/view host (:owner host))]
                                   {:command (uuid) :agent agent :workspace (workspaces agent) :basis position}))
                old (reset-cmd)]
            (is (:id review))
            (files/save! conn (:owner host) {:command (uuid) :memory c/memory :generation 1
                                           :basis (files/head conn) :path "Other.md" :text "human"})
            (is (:receipt (decide! host review decision)))
            (is (:receipt (decide! host review decision)))
            (is (= "human" (files/source conn "Other.md" (files/head conn))))
            (is (= (when (= decision "accepted") "draft") (files/source conn "Story.md" (files/head conn))))
            (with-model (constantly "ok")
              (let [next-run (ask)]
                (is (nil? (:reviews (turn/receipt host next-run))))
                (is (= :stale (:error (call :refresh-workspace old)))))
              (let [cmd (reset-cmd)]
                (is (:receipt (call :refresh-workspace cmd)))
                (is (empty? (:workspaces (turn/view host (:owner host)))))
                (ask)
                (is (:receipt (call :refresh-workspace cmd)))
                (is (not= (:workspace cmd) (:workspace (reset-cmd))))
                (is (= (keyword decision) (:status (proposed host run)))))))))))))

(deftest a-worker-record-and-removal-are-reviewed-together
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              save (fn [path text]
                     (files/save! conn "owner" {:command (uuid) :basis (files/head conn) :path path :text text}))
              _ (save "Outdated.md" "old")
              _ (collections/write! conn "owner" {:command (uuid) :basis (files/head conn) :memory c/memory :op :install-crm :path managed/path})
              pin (files/head conn)
              {:keys [ids] :as definition} (managed/read-definition conn pin)
              id (random-uuid)
              path (managed/record-path id)
              text (managed/record-text definition id {:roles #{(ids :person)} :values {(ids :party/name) "Maya"} :body "Follow up"})
              code "(defn main [_] false)"
              run (with-model (fn [{:keys [step]}]
                                (case step
                                  0 (tool-call "write_file" {:path (str "/memories/" c/memory "/worker.clj") :content code} 0)
                                  1 (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") path) :content text} 0)
                                  2 (tool-call "shell" {:command (str "rm /memories/" c/memory "/Outdated.md")} 0)
                                  "Ready"))
                    (let [id (get-in (call :ask-model (assoc request :room c/room)) [:receipt :run])]
                      (join! host 60000)
                      id))]
          (let [review (proposed host run)]
            (is (= pin (files/head conn)))
            (let [table (some (comp :properties :comparison) (:changes review))]
              (is (= [nil nil "Maya"] (:values (some #(when (= "party/name" (:label %)) %) (:rows table))))))
            (is (= #{"worker.clj" "Outdated.md" path} (set (keys (texts review)))) (pr-str [review (turn/receipt host run)]))
            (let [ack (decide! host review "accepted")]
              (is (:receipt ack) (pr-str ack)))
            (is (nil? (files/source conn "Outdated.md" (files/head conn))))
            (is (= code (files/source conn "worker.clj" (files/head conn))))
            (is (= text (files/source conn path (files/head conn))))
            (is (nil? (:installed @(:state host)))))))))))

(deftest interrupted-composite-checkpoint
  (with-composite
    (fn [open agent]
      (let [run (open (fn [host call]
                        (write-both! host call agent #(throw (ex-info "Provider stopped" {})))))]
        (open
          (fn [{:keys [control file-conn] :as host} call]
            (is (empty? (get-in (call :model-run {:run run}) [:run :changes])))
            (let [st (:store control)
                  cid (store/conversation-id control)
                  {:keys [record messages]} (store/-load-run-checkpoint st cid (parse-uuid run))
                  bases (:checkpoint/bases record)]
              (is (seq messages))
              (is (= (set (keys bases)) (set (keys (:checkpoint/review-basis record)))))
              (is (= #{(str "simmis-memory-" c/memory) (str "simmis-memory-" c/other-memory) (str "simmis-scratch-private-" c/room)}
                     (set (keys bases))))
              (is (= :dvergr.agent.checkpoint/checkpoint-systems-changed
                     (try (checkpoint/preflight! control control record) nil
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
              (let [w (#'ops/agent-workspace host c/room (get-in @(:state host) [:turns run :endpoint]) nil)]
                (is (nil? (checkpoint/preflight! control (ws/room-of w) record)))
                (is (= :dvergr.agent.checkpoint/checkpoint-systems-changed
                       (try (checkpoint/preflight! control control record) nil
                            (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
              (is (empty? (:deleted (checkpoint/sweep-embedded! control))))
              (doseq [[id path content] [[c/memory "Plan.md" "First"] [c/other-memory "Study.md" "Second"]]]
                (let [conn (file-conn id)
                      origin (get-in bases [(str "simmis-memory-" id) :checkpoint])]
                  (is (= "empty" (files/head conn)))
                  (is (= content (String. ^bytes (repo/read (atom (gw/resolve-checkpoint conn origin)) path) "UTF-8")))))
              (store/-release-run-checkpoint! st cid (parse-uuid run) (:checkpoint/id record))
              (is (= 3 (count (:deleted (checkpoint/sweep-embedded! control)))))
              (is (empty? (:deleted (checkpoint/sweep-embedded! control)))))))))))

(deftest an-authorized-attachment-beyond-the-prompt-can-be-proposed
  ;; Make the second mount fall outside the prompt without opening 17 stores.
  (with-redefs [discovery/limits (assoc discovery/limits :memories 1)]
    (with-composite
      (fn [open agent]
        (open
          (fn [host call]
            (let [run (write-both! host call agent (constantly "Ready"))
                  shown (call :agent-memories {:agent agent})]
              (is (:truncated? shown))
              (is (= [c/memory] (mapv :id (:memories shown))))
              (is (not (contains? shown :bounds)))
              (is (= #{c/memory c/other-memory}
                     (set (map :memory (get-in (call :model-run {:run run}) [:run :changes]))))))))))))

(deftest composite-publication-has-independent-history
  (with-composite
    (fn [open agent]
      (let [run (open (fn [host call] (write-both! host call agent (constantly "Ready"))))
            summary (fn [call] (get-in (call :model-run {:run run}) [:run :changes]))
            decide (fn [host {:keys [memory] :as row}]
                     (decide! host row (if (= c/memory memory) "accepted" "rejected")))
            stated (fn [row] (dissoc row :main :decide? :mine? :memory-title))
            saved
            (open
              (fn [{:keys [file-conn] :as host} call]
                (let [rows (summary call)]
                  (is (= #{c/memory c/other-memory} (set (map :memory rows))))
                  (is (= [[run]] (distinct (map :runs rows))))
                  (is (= 2 (count (set (map :id rows)))))
                  (doseq [row rows]
                    (is (= "empty" (files/head (file-conn (:memory row)))))
                    (is (:receipt (decide host row))))
                  (map stated (summary call)))))]
        (open
          (fn [{:keys [file-conn] :as host} call]
            (doseq [row saved] (is (:receipt (decide host row))))
            (is (= saved (map stated (summary call)) (map stated (get-in (call :run-history {:room c/room}) [:rows 0 :changes]))))
            (doseq [{:keys [memory status revision] :as row} saved]
              (let [history (call :file-history {:room c/room :memory memory :generation (if (= c/memory memory) 1 2)})]
                (if (= c/memory memory)
                  (do (is (= :accepted status))
                      (is (= revision (files/head (file-conn memory))))
                      (is (= [row] (map stated (:changes (first (:history history)))))))
                  (do (is (= :rejected status))
                      (is (nil? revision))
                      (is (= [row] (map stated (:forks history))))
                      (is (= "empty" (files/head (file-conn memory))))))))))))))

(deftest a-conflict-or-revocation-is-local-to-one-memory
  (with-composite
    (fn [open agent]
      (open
        (fn [{:keys [file-conn owner] :as host} call]
          (let [run (write-both! host call agent (constantly "Ready"))
                receipt #(get-in (call :model-run {:run run}) [:run])
                changes (into {} (map (juxt :memory identity)) (:changes (receipt)))
                approve #(decide! host (changes %) "accepted")
                studio (file-conn c/other-memory)]
            (is (:receipt (files/save! studio owner {:command (uuid) :basis "empty" :generation 1
                                                     :memory c/other-memory :path "Study.md" :text "Concurrent"})))
            (is (= :conflict (:error (approve c/other-memory))))
            (is (:receipt (approve c/memory)))
            (is (= "First" (files/source (file-conn c/memory) "Plan.md" (files/head (file-conn c/memory)))))
            (is (= "Concurrent" (files/source studio "Study.md" (files/head studio))))
            (let [change {:command (uuid) :destination c/room :memory c/other-memory
                          :mode "attach" :permission "read"}]
              (is (:receipt (call :link-memory change))))
            ;; Its owner still decides about it, whatever this room may do.
            (is (= #{c/memory c/other-memory} (set (map :memory (:changes (receipt))))))
            (is (= :conflict (:error (approve c/other-memory))))
            (is (:receipt (decide! host (changes c/other-memory) "rejected")))))))))

(deftest agent-prepares-a-named-contact-in-its-fork
  (fixture
   (fn [open request]
     (open
      (fn [host _]
        (let [call (c/as host (:owner host))
              conn ((:file-conn host) c/memory)
              ref {:room c/room :memory c/memory :generation 1}
              path (str "Entities/" (uuid) ".md")
              _ (is (:receipt (call :install-crm (assoc ref :command (uuid) :basis (files/head conn)
                                                       :path "Schema/managed.edn"))))
              rev (files/head conn)
              edit "{\"roles\":[\"customer\"],\"set\":{\"party/name\":\"Elena\",\"customer/status\":\"Active\"},\"card\":[\"customer/status\"]}"
              seen (atom [])]
          (with-model
            (fn [{:keys [step results]}]
              (reset! seen results)
              (case step
                0 (tool-call "simmis_wiki" {:memory c/memory :path path :kind "create" :revision rev :text edit} 0)
                1 (let [{:keys [destination text]} (clojure.edn/read-string (first results))]
                    (tool-call "write_file" {:path destination :content text} 0))
                "Review the new contact."))
            (let [run (get-in (call :ask-model request) [:receipt :run])]
              (join! host 60000)
              (let [review (proposed host run)]
                (is (= [path] (mapv :path (:changes review))) (pr-str [@seen review]))
                (is (some #(and (= "customer/status" (:label %)) (= [nil nil "Active"] (:values %)))
                          (get-in review [:changes 0 :comparison :properties :rows])))
                (is (= rev (files/head conn)))
                (is (empty? (:rows (call :wiki ref))))
                (is (:receipt (decide! host review "accepted")))
                (is (= ["Elena"] (mapv :title (:rows (call :wiki ref)))))
                (let [record (call :wiki (assoc ref :path path))]
                  (is (= ["customer/status"] (:card record)))
                  (is (= (str (str "simmis:memory/" c/memory "/1/") (:revision record) "/Entities%2F" (subs path 9))
                         (:citation record))))
                (let [change (assoc ref :command (uuid) :basis (files/head conn) :path path
                                    :kind "patch" :text "{\"append\":\"Do not keep this\"}")
                      ack (call :propose-file change)
                      id (get-in ack [:receipt :proposal])]
                  (is id (pr-str ack))
                  (is (= ack (call :propose-file change)))
                  (is (:receipt (decide! host (c/proposal host (:owner host) id) "rejected")))
                  (is (= "" (:body (call :wiki (assoc ref :path path)))))))))))))))

(deftest agent-prepares-a-claim-and-its-source-together
  (fixture
    (fn [open request]
      (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                conn ((:file-conn host) c/memory)
                route {:room c/room :memory c/memory :generation 1}
                install #(call % (assoc route :command (uuid) :basis (files/head conn)
                                        :path "Schema/managed.edn"))
                _ (is (:receipt (install :install-crm)))
                _ (is (:receipt (install :install-evidence)))
                before (files/head conn)
                source (uuid)
                source-path (str "Entities/" source ".md")
                claim-path (str "Entities/" (uuid) ".md")
                batch [{:kind "create" :path claim-path
                        :edit {:roles ["claim"] :set {"claim/statement" "Letter still missing"
                                                      "claim/status" "reported" "claim/sources" [source]}}}
                       {:kind "create" :path source-path
                        :edit {:roles ["evidence"] :set {"evidence/locator" "fixture:interview"
                                                         "evidence/revision" "1"}}}]
                outputs (atom nil)]
            (with-model
              (fn [{:keys [step results]}]
                (case step
                  0 (tool-call "simmis_wiki" {:memory c/memory :kind "batch" :revision before
                                              :text (json/write-value-as-string batch)} 0)
                  (1 2) (do
                          (when (= 1 step)
                            (reset! outputs (:files (clojure.edn/read-string (first results)))))
                          (let [{:keys [destination text]} (nth @outputs (dec step))]
                            (tool-call "write_file" {:path destination :content text} 0)))
                  "Please review the two proposed records."))
              (let [run (get-in (call :ask-model request) [:receipt :run])]
                (join! host 60000)
                (let [review (proposed host run)]
                  (is (= #{claim-path source-path} (set (keys (texts review)))) (pr-str review))
                  (is (= before (files/head conn)))
                  (is (:receipt (decide! host review "accepted")))
                  (is (= [claim-path] (mapv :path (:incoming (call :wiki (assoc route :path source-path)))))))))))))))
