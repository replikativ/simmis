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
