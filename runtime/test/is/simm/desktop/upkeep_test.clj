(ns is.simm.desktop.upkeep-test
  "How agents keep the wiki of a room, and what they take from its meetings."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [is.simm.desktop.automation :as automation]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.large :as large]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.room-journal :as digest]
            [is.simm.desktop.scripted :refer [uuid with-model tool-call budget fixture join! proposed texts decide!]]
            [is.simm.desktop.transcript :as transcript]))

(deftest manual-wiki-maintenance
  (fixture
   (fn [open _]
     (let [wiki (uuid) timer (uuid) saved (atom nil)]
       (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                configure (fn [id action & [activation]]
                            (call :set-monitor (cond-> {:command id :basis (:basis (automation/view host)) :action action}
                                                 activation (assoc :activation activation))))
                conn ((:file-conn host) c/memory)
                before (files/head conn)]
            (is (:receipt (configure timer "start")))
            (is (:receipt (configure wiki "wiki")))
            (is (= :busy (:error (configure (uuid) "wiki"))))
            (is (= :stale (:error (configure (uuid) "pause"))))
            (is (:receipt (configure (uuid) "pause" wiki)))
            (is (:clock @(:monitor-service host)))
            (let [msg (get-in (call :post {:command (uuid) :text "@ada Follow [[Next]]\n```clj"}) [:receipt :message])
                  request {:activation wiki :message msg :command (uuid)}]
              (is (= :stale (:error (call :wiki-note request))))
              (is (:receipt (configure (uuid) "resume" wiki)))
              (is (= :denied (:error (call :wiki-note (assoc request :message (uuid))))))
              (let [ack (call :wiki-note request)
                    id (get-in ack [:receipt :proposal])
                    review (c/proposal host (:owner host) id)]
                (is id (pr-str ack))
                (is (= ack (call :wiki-note request)))
                (is (= :conflict (:error (call :wiki-note (assoc request :command (uuid))))))
                (is (= before (files/head conn)))
                (is (= (str "Notes/" msg ".md") (get-in review [:changes 0 :path])) (pr-str review))
                (is (str/includes? (str (texts review)) (str (str "simmis:message/" c/room "/") msg)))
                (is (= id (:wiki-review (last (:chat (call :workspace {}))))))
                (reset! saved [request ack]))))))
       (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                [request ack] @saved]
            (is (= #{timer wiki} (set (map #(get-in % [:plan :id]) (:activities (automation/view host))))))
            (is (= ack (call :wiki-note request)))
            (is (:receipt (decide! host (c/proposal host (:owner host) (get-in ack [:receipt :proposal])) "accepted"))))))))))

(deftest selected-wiki-synthesis
  (fixture
    (fn [open {:keys [agent route]}]
      (open
        (fn [host _]
          (let [call (c/as host (:owner host))
                conn ((:file-conn host) c/memory)
                before (files/head conn)
                activation (uuid)
                _ (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid)
                                                  :route route :policy "contextual"})))
                _ (is (:receipt (call :set-monitor {:command activation :basis 0 :action "wiki"})))
                post #(get-in (call :post {:command (uuid) :text %}) [:receipt :message])
                ids (mapv post ["Register reports March" "Interview reports May"])
                _ (post "Out of scope")
                request {:activation activation :agent agent :route route :messages (str/join " " ids)}
                ask #(call :ask-model (assoc request :command (uuid) :messages %))
                write #(tool-call "write_file" {:path (str "/memories/" c/memory "/Notes/Dispute.md") :content %} 0)
                linked (str "# Disputed\n[[Missing page|Matter overview]]\n" (str/join "\n" (map #(str (str "[Source](simmis:message/" c/room "/") % ")") ids)))]
            (is (= :invalid (:error (ask (str (first ids) " " (first ids))))))
            (is (= :denied (:error (ask (uuid)))))
            (is (= :invalid (:error (call :model-context (assoc request :text "extra")))))
            (with-model
              (fn [{:keys [step]}] (if (zero? step) (write (str "# Unsourced\n\n~~~\n" linked "\n~~~\n")) "done"))
              (let [run (get-in (ask (first ids)) [:receipt :run])]
                (join! host 60000)
                (is (= :missing-source (get-in @(:state host) [:turns run :review-unavailable])))))
            (with-model
              (fn [{:keys [task step]}]
                (when (zero? step)
                  (is (str/includes? task "Interview reports May"))
                  (is (not (str/includes? task "Out of scope"))))
                (if (zero? step) (write linked) "done"))
              (let [cmd (assoc request :command (uuid))
                    ack (call :ask-model cmd)
                    run (get-in ack [:receipt :run])]
                (is run (pr-str ack))
                (join! host 60000)
                (let [review (proposed host run)]
                  (is (= linked (get (texts review) "Notes/Dispute.md")) (pr-str review))
                  (is (= (sort ids) (get-in review [:wiki-impact 0 :sources])))
                  (is (= :unresolved (get-in review [:wiki-impact 0 :links 0 :status])))
                  (is (= before (files/head conn)))
                  (is (= ids (:wiki-sources (turn/receipt host run))))
                  (is (:receipt (decide! host review "accepted")))
                  (is (= linked (:text (files/document conn {:path "Notes/Dispute.md"}))))
                  (is (= :conflict (:error (ask (first ids)))))
                  (is (= run (get-in (call :ask-model cmd) [:receipt :run]))))))
            ;; A later reminder adds no evidence. Inspect the published graph,
            ;; deliberately try a different revision, then leave the page alone.
            (let [head (files/head conn)
                  message (post "Reminder: the interview still says May")
                  read-page {:memory c/memory :path "Notes/Dispute.md"}
                  seen (atom nil)]
              (with-model
                (fn [{:keys [step results]}]
                  (case step
                    0 (tool-call "simmis_memory_knowledge" read-page 0)
                    1 (tool-call "simmis_memory_knowledge" (assoc read-page :revision before) 0)
                    (do (reset! seen results) "No new evidence.")))
                (let [run (get-in (ask message) [:receipt :run])]
                  (join! host 60000)
                  (is (= head (files/head conn)))
                  (is (= head (:revision (clojure.edn/read-string (first @seen)))) (pr-str @seen))
                  (is (str/includes? (str (second @seen)) "stale"))
                  (is (empty? (:reviews (turn/receipt host run)))))))))))))

(deftest wiki-citation-and-identity-contract
  (let [batch {:memory "project" :basis "old" :posts [{:link (str "simmis:message/" c/room "/1")}]}
        source (str "[Report](simmis:message/" c/room "/1)")
        old (str "---\nsimmis-id: " (uuid) (str "\n---\n# Original\n\n[Earlier](simmis:message/" c/room "/2)\n"))
        assess (fn [text]
                 (try
                   (maintenance/assess batch [{:memory "project" :basis "old"
                                               :notes [{:path "Case.md" :before old :after text}]}])
                   (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
    (is (= :preservation (assess source)))
    (is (= :preservation (assess (str (first (str/split old #"\[Earlier")) source))))
    (is (= :missing-source (assess (str old "!" source))))
    (is (= :missing-source (assess (str old source (str "\n[Other](simmis:message/" c/room "/3)")))))
    (is (contains? (assess (str old source)) :answer))))

(deftest authored-room-requests-remain-selectable
  (let [post {:id (random-uuid) :from :owner :to nil
              :metadata {:dvergr/recipients #{:team :ada}
                         :object {:kind :is.simm.desktop.model-turn/request}}}
        snapshot {:trigger-run {(str (:id post)) "run"}}]
    (is (conversation/own-public-post? snapshot "owner" post))
    (is (not (conversation/own-public-post? snapshot "other" post)))
    (is (not (conversation/own-public-post? snapshot "owner" (assoc-in post [:metadata :dvergr/recipients] #{:ada}))))
    (is (not (conversation/own-public-post? (assoc-in snapshot [:turns "run" :maintenance] {}) "owner" post)))))

(defn- journal-step [pages step summary subject citations]
  (if (<= 0 step 2)
    (let [child (if (zero? step) subject (nth pages (dec step)))
          content (str "# " summary "\n\n" summary " · [[" (str/replace child #"\.md$" "") "]]\n"
                       (when (zero? step) citations))]
      (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") (nth pages step)) :content content} 0))
    "ready"))

(deftest hourly-wiki-room-default
  (fixture
   (fn [open {:keys [agent route]}]
     (open
      (fn [desk _]
        (let [root desk
              call (c/as desk (:owner desk))
              id (uuid)
              cmd {:command id :basis 0 :agent agent :route route :coverage "room" :monitor-basis 0}
              plan #(get-in @(:state desk) [:activities id :plan])
              monitor #(call :set-monitor {:command (uuid) :basis (:basis (automation/view desk))
                                           :action % :activation id})
              calls (atom 0)
              tick (fn [ts]
                     (#'automation/tick! (assoc desk :drive-wiki! (fn [& _] (swap! calls inc) :waiting))
                                         #'ops/fold (:clock @(:monitor-service desk)) (java.util.Date. ts)))]
          (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid)
                                          :route "inherit" :policy "contextual"})))
          (is (= :stale (:error (call :set-room-model (assoc cmd :monitor-basis 42)))))
          (is (nil? (:room-route @(:state desk))))
          (is (:receipt (call :set-room-model cmd)))
          (is (:receipt (call :set-room-model cmd)))
          (is (= agent (get-in (plan) [:follow :agent])))
          (is (= route (get-in (plan) [:follow :route])))
          (let [due (:next-fire (plan))]
            (tick (dec due))
            (is (zero? @calls))
            (tick due)
            (tick (+ due 60000))
            (is (= 1 @calls))
            (is (= (+ due 3600000) (get-in (automation/view desk) [:activities 0 :plan :next-fire])))
            (is (:receipt (monitor "now")))
            (tick due)
            (is (= 2 @calls))
            (is (:receipt (monitor "pause")))
            (tick (+ due 7200000))
            (is (= 2 @calls))
            (is (:receipt (monitor "resume")))
            (is (:receipt (monitor "stop")))
            (is (= :stopped (:state (plan)))))))))))

(defn- meeting []
  {:command (uuid) :room c/room :title "Juniper House"
   :text (slurp (io/resource "meetings/juniper.vtt"))})

(deftest jigasi-delivery
  (fixture
   (fn [open _]
     (let [conference (uuid)
           event {:event "SPEECH" :timestamp 1704067202000 :participant {:name "Jo"}
                  :transcript [{:text "@guide is quoted here."}]}
           final {:room_name (str conference "@muc.meet.jitsi")
                  :start_time "2024-01-01T00:00:00Z" :end_time "2024-01-01T00:02:12Z"
                  :events [(assoc event :is_interim true) event]}
           parsed (transcript/jigasi final)
           route #(when (= % c/room) conference)
           deliver #(ops/receive-meeting! % route parsed)]
       (is (= 1 (count (:parts parsed))))
       (is (= 1 (count (re-seq #"@guide" (first (:parts parsed))))))
       (is (thrown? Exception (transcript/jigasi (dissoc final :end_time))))
       (let [long (:parts (transcript/jigasi (assoc final :events (repeat 700 event))))]
         (is (< 1 (count long)))
         (is (every? #(<= (count %) 12000) long))
         (is (= 700 (count (re-seq #"@guide" (apply str long))))))
       (open
        (fn [host call]
          (is (thrown? Exception (ops/receive-meeting! host route (assoc parsed :conference (uuid)))))
          (is (= (deliver host) (deliver host)))
          (is (thrown? Exception (ops/receive-meeting! host route (assoc parsed :parts ["Changed"]))))))
       (open
        (fn [host call]
          (deliver host)
          (let [rows (filter :transcript? (:chat (call :workspace {})))]
            (is (= 1 (count rows)))
            (is (= "Room meeting" (:author (first rows))))
            (is (str/includes? (:text (first rows)) "Jo: @guide")))
          (let [batch (assoc parsed :start "2024-02-01T00:00:00Z" :parts ["Part one" "Part two"])
                submit #(ops/receive-meeting! host route batch)
                posts (submit)
                root (get-in posts [0 :receipt :message])]
            (is (= posts (submit)))
            (let [view (call :workspace {:thread root})]
              (is (= "Part one" (get-in view [:root :text])))
              (is (= ["Part two"] (mapv :text (filter :reply (:chat view)))))))))))))

(deftest meeting-transcript
  (fixture
   (fn [open _]
     (let [cmd (meeting)
           post (atom nil)]
       (open
        (fn [desk call]
          (let [submit #(call :import-transcript %)]
            (doseq [bad ["" "WEBVTT" "WEBVTT\n\nNOTE hello" "WEBVTT\n\n00:70.000 --> 00:80.000\nx"
                         "WEBVTT\n\n00:02.000 --> 00:01.000\nx" "WEBVTT\n\n00:00.000 --> 00:01.000\nx\n00:02.000 --> 00:03.000\ny"]]
              (is (= :invalid (:error (submit (assoc cmd :text bad))))))
            (is (= :denied (:error (ops/invoke! desk (uuid) :import-transcript cmd))))
            (is (= :denied (:error (ops/invoke! desk (:owner desk) :import-transcript (dissoc cmd :room)))))
            (is (= :limit (:error (submit (assoc cmd :text (str "WEBVTT\n\n00:01.000 --> 00:02.000\n"
                                                                (apply str (repeat 11960 "x"))))))))
            (is (empty? (filter :transcript? (:chat (call :workspace {})))))
            (reset! post (submit cmd))
            (is (get-in @post [:receipt :message]))
            (is (= :conflict (:error (submit (assoc cmd :title "Other")))))
            (is (= @post (submit cmd)))
            (is (:recorded (call :receipt {:command (:command cmd)}))))))
       (open
        (fn [_ call]
          (is (= @post (call :import-transcript cmd)))
          (let [chat (:chat (call :workspace {}))
                row (first (filter :transcript? chat))]
            (is (= 1 (count (filter :transcript? chat))))
            (is (= (get-in @post [:receipt :message]) (:id row)))
            (is (str/includes? (str (:text row)) "00:00:08.000 – 00:00:12.000  Sam: I will place"))
            (is (not-any? #(= (:id row) (:reply %)) chat)))))))))

(deftest wiki-follows-room-after-activation
  (fixture
   (fn [open {:keys [agent route]}]
     (let [id (uuid) original (atom nil)]
       (open
        (fn [desk _]
          (let [root desk
                call (c/as desk (:owner desk))
                monitor #(call :set-monitor (merge {:command (uuid) :basis (:basis (automation/view desk))
                                                    :activation id :action %1} %2))
                share #(get-in (call :post {:command (uuid) :text %})
                                [:receipt :message])
                drive #(ops/drive-wiki! root desk id (:clock @(:monitor-service desk)))]
            (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid)
                                            :route route :policy "contextual" :listen false})))
            (is (:receipt (call :set-monitor {:command id :basis 0 :action "wiki"})))
            (is (share "Old report"))
            (is (= :denied (:error (monitor "follow" {:agent agent :route route}))))
            (is (:receipt (monitor "follow" {:coverage "room" :agent agent :route route})))
            (d/post! (:control desk) (d/message :private :other "Internal traffic"))
            (is (= :waiting (drive)))
            (let [before (:turns @(:state desk))]
              (is (:receipt (ops/discuss-conversation! root (:owner desk)
                              {:command (uuid) :room c/room :memory (uuid) :generation 1}
                              (constantly true))))
              (is (= :caught-up (drive)))
              (is (= :waiting (drive)))
              (is (= before (:turns @(:state desk)))))
            (let [msg (get-in (call :import-transcript (meeting)) [:receipt :message])
                  colleague (d/message :colleague :team "Other participant")
                  other (str (:id colleague))
                  pages (digest/paths c/room (:ts colleague))
                  citations (str (str "[Source](simmis:message/" c/room "/") msg (str ")\n[Source](simmis:message/" c/room "/") other ")")]
              (d/post! (:control desk) colleague)
              (with-model
                (fn [{:keys [task step]}]
                  (if (zero? step)
                    (do (is (str/includes? task "Juniper House approved ordering"))
                        (is (str/includes? task "Speaker labels are unverified"))
                        (is (str/includes? task "only a suggestion"))
                        (is (not (re-find #"Old report|Internal traffic" task)))
                        (is (str/includes? task "Other participant"))
                        (is (str/includes? task (pr-str pages)))
                        (tool-call "write_file" {:path (str "/memories/" c/memory "/Report.md")
                                                 :content (str "# Report\n" citations)} 0))
                    (if (<= step 3)
                      (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") (nth pages (dec step)))
                                               :content (if (= step 1) "# Evidence\n[[Report]]" "# Overview")} 0)
                      "ready")))
                (let [host (assoc desk :drive-wiki! (partial ops/drive-wiki! root))]
                  (#'automation/tick! host #'ops/fold (:clock @(:monitor-service desk))
                                      (java.util.Date. (get-in @(:state desk) [:activities id :plan :next-fire])))
                  (is (= :running (get-in (automation/view desk) [:activities 0 :progress]))))
                (join! desk 60000))
              (let [plan (get-in @(:state desk) [:activities id :plan])
                    run (:last-run plan)
                    review (proposed desk run)]
                (reset! original plan)
                (let [texts (texts review)]
                  (is (str/includes? (str (texts (first pages))) (str (str "simmis:message/" c/room "/") other)))
                  (doseq [[child parent] (partition 2 1 pages)]
                    (is (str/includes? (str (texts parent)) (str "[[" (str/replace child #"\.md$" "") "]]")))))
                (is (some #(= {:activation id :run run} (:schedule-ref %)) (:chat (call :workspace {}))))
                (is (= run (:wiki-run (first (filter :transcript? (:chat (call :workspace {})))))))
                (is (= [msg other] (:wiki-sources (turn/receipt desk run))))
                (is (= [true 0] ((juxt :settled? :charged) (turn/receipt desk run))))
                (let [swapped (assoc-in desk [:models :aliases route] "different-model")]
                  (is (= :configuration (ops/drive-wiki! (assoc root :lookup {c/room swapped}) swapped id
                                                         (:clock @(:monitor-service desk))))))
                (is (= :review (drive)))
                (is (:receipt (decide! desk review "rejected")))
                (is (= :caught-up (drive)))
                (is (= :waiting (drive)))
                (let [again (share "Same information, still no new facts")]
                  (with-model (constantly "No changes needed")
                    (is (= :running (drive)))
                    (join! desk 60000))
                  (let [current (get-in @(:state desk) [:activities id :plan])
                        receipt (turn/receipt desk (:last-run current))]
                    (is (= [again] (:wiki-sources receipt)))
                    (is (= [:completed true true 0]
                           ((juxt :status :silent? :settled? :charged) receipt)))
                    (is (empty? (:reviews receipt)))
                    (is (= :waiting (drive)))
                    (reset! original current)))
                (is (:receipt (monitor "pause" {})))
                (is (share "Paused evidence"))
                (is (:receipt (monitor "resume" {})))
                (is (= :waiting (drive)))
                (is (:receipt (call :set-agent {:agent agent :basis (:agent-version @(:state desk))
                                                :policy "contextual" :command (uuid) :route "off"})))
                (is (= :configuration (drive))))))))
       (open
        (fn [desk _]
          (let [plan (get-in @(:state desk) [:activities id :plan])]
            (is (some? (:last-run @original)))
            (is (= (:last-run @original) (:last-run plan)))
            (is (< (:cursor @original) (:cursor plan))))))))))

(deftest wiki-batch-bounds
  (let [rows [{:cursor 1 :id "a" :size 7000} {:cursor 2 :id "b" :size 6000}]]
    (is (= {:cursor 1 :ids ["a"]} (maintenance/next-batch {} rows)))
    (is (= {:cursor 2 :ids ["b"]} (maintenance/next-batch {:wiki-runs {"a" "done"}} rows)))
    (is (= {:cursor 2 :ids []} (maintenance/next-batch {:wiki-notes {"a" 1 "b" 2}} rows)))
    (is (nil? (maintenance/next-batch {} [])))))

(defn- exercise-wiki-recovery [open {:keys [agent route]}]
   (let [saved (atom nil)]
     (open
      (fn [desk _]
        (let [root desk
              call (c/as desk (:owner desk))
              conn ((:file-conn desk) c/memory)
              save! #(files/save! conn "owner" {:command (uuid) :path %1 :text %2 :basis (files/head conn)})
              activation (uuid)
              start {:command activation :basis 0 :action "wiki" :coverage "room" :agent agent :route route}
              drive #(ops/drive-wiki! root desk activation (:clock @(:monitor-service desk)))
              share #(get-in (call :post {:command (uuid) :text %})
                             [:receipt :message])]
          (is (= :denied (:error (call :set-monitor (assoc start :command (uuid))))))
          (is (:receipt (call :set-agent {:agent agent :basis 1 :command (uuid)
                                          :route route :policy "contextual" :listen true})))
          (is (:receipt (save! "Cases/Atlas.md" "---\naliases: [R-017]\n---\n# Atlas\n")))
          (is (:receipt (save! "Research.md" "See [[Cases/Atlas]].")))
          (is (:receipt (save! "Methods.md" "Cohort recruitment guidelines")))
          (is (:receipt (save! "Unrelated.md" "Confidential draft")))
          (let [basis (files/head conn)]
            (is (share "Prior discussion"))
            (is (:receipt (call :set-monitor start)))
            (is (= :waiting (drive)))
            (let [ids [(share "R-017 has 120 samples") (share "R-017 actually has 210 samples")]
                  timestamp (:ts (first (d/messages (:control desk) {:message-ids [(parse-uuid (first ids))] :limit 1})))
                  pages (digest/paths c/room timestamp)
                  calendar #(call :calendar {:date (digest/day timestamp) :level % :memory c/memory :generation 1})
                  link #(str (str "[Source](simmis:message/" c/room "/") % ")")
                  result (str "---\naliases: [R-017]\n---\n# Atlas\nDisputed.\n120 " (link (first ids))
                              "\n210 " (link (second ids)) "\n")]
              (with-model
                (fn [{:keys [task step results]}]
                  (case step
                    0 (do
                        (doseq [fragment ["Cases/Atlas.md" "Research.md" "120 samples" "210 samples"]]
                          (is (str/includes? task fragment)))
                        (is (not (re-find #"Prior discussion|Unrelated|Confidential draft" task)))
                        (tool-call "simmis_memory_knowledge" {:memory c/memory :query "cohort recr"} 17))
                    1 (do (is (str/includes? (str results) "Methods.md"))
                          (is (not (str/includes? (str results) "Unrelated.md")))
                          (tool-call "write_file" {:path (str "/memories/" c/memory "/Cases/Atlas.md") :content result} 0))
                    2 (tool-call "write_file" {:path (str "/memories/" c/memory "/Research.md")
                                               :content "See [[Cases/Atlas]]. Cohort size disputed."} 0)
                    6 "1 | R-017 disputed cohort: 120 or 210 samples."
                    (journal-step pages (- step 3) "Disputed cohort" "Cases/Atlas.md" (str/join "\n" (map link ids)))))
                (is (= :running (drive)))
                (join! desk 60000))
              (let [activity (first (:activities (automation/view desk)))
                    run (get-in activity [:plan :last-run])
                    receipt (turn/receipt desk run)
                    review (proposed desk run)]
                (is (= ids (:wiki-sources receipt)))
                (let [batches (call :wiki-history {})]
                  (is (= run (get-in batches [:rows 0 :node])))
                  (is (nil? (get-in batches [:rows 0 :summary])))
                  (is (= ids (mapv :id (:rows (call :wiki-history {:node run})))))
                  (is (= :invalid (:error (call :wiki-history {:node (uuid)})))))
                (is (= basis (get-in receipt [:wiki-basis :basis])))
                (is (= maintenance/contract (get-in receipt [:wiki-basis :policy])))
                (is (= {:posts 2 :hints 2 :status :completed :reviews 1} (:last-batch activity)))
                (is (= :review (drive)))
                (is (= basis (files/head conn)))
                (is (nil? (get-in (calendar "day") [:journal :page])))
                (is (= :stale (:error (call :calendar {:memory c/memory :generation 2}))))
                (is (:receipt (decide! desk review "accepted")))
                (is (= "R-017 disputed cohort: 120 or 210 samples." (get-in (call :wiki-history {}) [:rows 0 :summary])))
                (doseq [[level page child] (map vector ["year" "month" "day"] (reverse pages) [(second pages) (first pages) nil])]
                  (let [view (:journal (calendar level))]
                    (is (= (files/head conn) (:revision view)))
                    (is (= page (get-in view [:page :path])))
                    (is (= child (get-in view [:children 0 :path])))))
                (is (= result (:text (files/document conn {:path "Cases/Atlas.md"}))))
                (is (= :caught-up (drive)))
                (is (= pages (get-in receipt [:wiki-basis :journal])))
                (is (= #{"Research.md" (first pages)} (set (files/backlinks conn (files/head conn) "Cases/Atlas.md"))))
                (doseq [[child parent] (partition 2 1 pages)]
                  (is (= [parent] (files/backlinks conn (files/head conn) child))))
                ;; A later detail can reuse both adopted rollups. A
                ;; maintenance response never triggers another Run.
                (let [path (first pages)
                      original (:text (files/document conn {:path path}))
                      ;; This batch extends the same day even when the test spans midnight UTC.
                      msg (assoc (d/message :other-agent :team "Another observation" nil {:role :assistant})
                                 :ts timestamp)
                      text (str original "\nLater observation " (link (str (:id msg))))]
                  (d/post! (:control desk) msg)
                  (with-model
                    (fn [{:keys [step task]}]
                      (if (zero? step)
                        (do (is (str/includes? task "Another observation"))
                            (is (str/includes? task "R-017 disputed cohort: 120 or 210 samples."))
                            (tool-call "write_file" {:path (str (str "/memories/" c/memory "/") path) :content text} 0))
                        "1 | Another observation.\n2 | R-017 remains disputed."))
                    (is (= :running (drive)))
                    (join! desk 60000))
                  (let [run (get-in @(:state desk) [:activities activation :plan :last-run])
                        review (proposed desk run)]
                    (is (= [path] (mapv :path (:changes review))))
                    (is (:receipt (decide! desk review "accepted")))
                    (is (str/starts-with? (:text (files/document conn {:path path})) text))
                    (let [group (first (:rows (call :wiki-history {})))]
                      (is (= "R-017 remains disputed." (:summary group)))
                      (is (= ["Another observation." "R-017 disputed cohort: 120 or 210 samples."]
                             (mapv :summary (:rows (call :wiki-history {:node (:node group)}))))))
                    (is (= :caught-up (drive)))))
                (is (= :waiting (drive)))
                (reset! saved {:activation activation :run run :review review
                               :revision (files/head conn) :ids ids :result result
                               :journal (first pages) :history (call :wiki-history {})})))))))
     ;; A lost acknowledgment for the first review arrives after a second
     ;; batch has been adopted and the host has reopened all stores.
     (open
      (fn [desk _]
        (let [{:keys [activation run review revision ids result journal history]} @saved
              root desk
              call (c/as desk (:owner desk))
              conn ((:file-conn desk) c/memory)]
          (is (= revision (files/head conn)))
          (is (:receipt (decide! desk review "accepted")))
          (is (= :decided (:error (decide! desk review "rejected"))))
          (is (= :waiting (ops/drive-wiki! root desk activation (:clock @(:monitor-service desk)))))
          (is (= history (call :wiki-history {})))
          (is (= ids (:wiki-sources (turn/receipt desk run))))
          (is (= 17 (:charged (turn/receipt desk run))))
          (is (= (- budget 17) (:microdollars (turn/view desk (:owner desk)))))
          (is (= revision (files/head conn)))
          (is (= result (files/source conn "Cases/Atlas.md" revision)))
          (is (= #{"Research.md" journal} (set (files/backlinks conn revision "Cases/Atlas.md")))))))))

(deftest scheduled-wiki-uses-published-neighborhood
  (fixture exercise-wiki-recovery))

(deftest calendar-journal-contract
  (let [midnight (inst-ms #inst "2027-01-01T00:00:00Z")
        [day month year :as paths] (digest/paths c/room (dec midnight))
        source (str (str "simmis:message/" c/room "/") (uuid))
        citation (str "[Source](" source ")")
        batch {:memory c/memory :basis "cut" :posts [{:id "m" :link source}] :journal paths}
        docs {day (str "# Review\n[[Cases/Atlas]] " citation)
              month (str "# December\n[[Journal/" c/room "/2026/12/31]] [[Journal/" c/room "/2026/12/22]]")
              year (str "# Year\n[[Journal/" c/room "/2026/12]]")
              "Cases/Atlas.md" (str "# Atlas\n" citation)}
        assess (fn [docs]
                 (try
                   (maintenance/assess batch [{:memory c/memory :basis "cut"
                                               :notes (for [[path text] docs]
                                                        {:path path :after text
                                                         :before (when (= path month)
                                                                   (str "[[Journal/" c/room "/2026/12/22]]"))})}])
                   (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))]
    (is (= [(str "Journal/" c/room "/2026/12/31.md") (str "Journal/" c/room "/2026/12.md") (str "Journal/" c/room "/2026.md")] paths))
    (is (= (str "Journal/" c/room "/2027/01/01.md") (first (digest/paths c/room midnight))))
    (is (= {:cursor 1 :ids ["a"]}
           (maintenance/next-batch {} [{:cursor 1 :id "a" :size 1 :day (digest/day (dec midnight))}
                                       {:cursor 2 :id "b" :size 1 :day (digest/day midnight)}])))
    (is (contains? (assess docs) :answer))
    (doseq [bad [(dissoc docs year)
                 (assoc docs day "[[Cases/Atlas]]")
                 (assoc docs day (str "No subject " citation))
                 (assoc docs year (str "`[[Journal/" c/room "/2026/12]]`"))
                 (assoc docs month (str "[[Journal/" c/room "/2026/12/31]]"))
                 (assoc docs "Journal/other/2026.md" "extra")]]
      (is (= :journal (assess bad)) (keys bad)))))

(deftest a-long-transcript-takes-several-files
  (let [said (map #(str "9:00  Jo: " % " " (str/join (repeat 990 "ä"))) (range 300))
        pages (transcript/pages (map #(str "Meeting · then – later · 1/2\n" (str/join "\n" %)) (partition-all 10 said)))]
    (is (< 2 (count pages)))
    (is (every? #(<= (alength (.getBytes ^String % "UTF-8")) files/max-text-bytes) pages))
    (is (every? #(str/starts-with? % "# Meeting · then – later\n\n9:00") pages))
    (is (= said (mapcat #(drop 2 (str/split % #"\n+")) (map #(str "x\n" %) pages))) "nothing is lost or said twice")))

(deftest a-recording-comes-into-the-memory
  (fixture
   (fn [open _]
     (open
      (fn [host call]
        (let [memory (:native-id host) conn ((:file-conn host) memory)
              paths #(set (map :path (:files (files/tree conn))))
              film (doto (java.io.File/createTempFile "film" ".mp4") (spit "moving pictures"))
              card #(some :call (:chat (call :workspace {})))
              _ (ops/call-presence! host c/room (:owner host) :joined)
              _ (ops/call-presence! host c/room (:owner host) :video)
              _ (is (= {:transcript false :video true} (:call-goes-on (some #(when (= c/room (:id %)) %) (:directory (call :rooms {}))))) "for who joins later")
              start (:start (card)) before (paths)
              found {:conference "sample" :at start :file film}
              deliver! #(ops/receive-recording! host (constantly "sample") %)]
          (is (thrown? Exception (deliver! (assoc found :conference "another"))))
          (is (= before (paths)))
          (ops/call-presence! host c/room (:owner host) :finished)
          (with-redefs [ops/call-event! (fn [& _] (throw (ex-info "Stopped" {})))]
            (is (thrown? Exception (deliver! found)) "in the Memory, and not yet on the card"))
          (dotimes [_ 2] (deliver! found))
          (let [[path & more] (map :path (:recordings (card)))]
            (is (nil? more) "delivered once")
            (is (re-matches #"Calls/\d{4}-\d\d-\d\d [^/]+/\d\d\.\d\d recording\.mp4" path))
            (is (= [(.length film) nil] ((juxt :size (comp :state :large)) (files/document conn {:path path}))) "beside the history, though it is small")
            (testing "a second part has a name of its own"
              (deliver! (assoc found :at (inc start)))
              (is (= [path (str/replace path "recording" "recording 2")] (map :path (:recordings (card))))))
            (testing "a delivery again does not copy the video again"
              (with-redefs [large/put! (fn [& _] (throw (ex-info "Copied" {})))]
                (deliver! found))
              (is (= 2 (count (:recordings (card))))))
            (testing "the transcript lies next to it"
              (dotimes [_ 2]
                (ops/receive-meeting! host (constantly "sample")
                  {:conference "sample" :start (str (java.time.Instant/ofEpochMilli start))
                   :parts ["Meeting · then – later · 1/2\nParticipants · Jo, Kim\n9:00  Jo: *We* take it" "Meeting · then – later · 2/2\nParticipants · Jo, Kim\n9:01  Kim: Fine"]}))
              (let [page (str/replace path "recording.mp4" "transcript.md")]
                (is (= "# Meeting · then – later\n\nParticipants · Jo, Kim\n\n9:00  Jo: \\*We\\* take it\n\n9:01  Kim: Fine\n"
                       (:text (files/document conn {:path page}))))
                (is (= 3 (count (remove before (disj (paths) ".gitattributes")))))))
            (.delete film))))))))

(deftest room-call-history
  (fixture
   (fn [open _]
     (let [root (atom nil)]
       (open
        (fn [host call]
          (let [join #(ops/call-presence! host c/room % :joined)
                settings {:command (uuid) :room c/room :enabled false :basis 0}
                room #(some (fn [r] (when (= c/room (:id r)) r)) (:directory (call :rooms {})))]
            (is (true? (:offer-captions? (room))) "a call is written down unless somebody turns it off")
            (is (nil? (join (uuid))))
            (is (:receipt (call :set-call-default settings)))
            (is (false? (:offer-captions? (room))))
            (is (= :stale (:error (call :set-call-default (assoc settings :command (uuid))))))
            (is (= (join (:owner host)) (join (:owner host))))
            (let [tell #(do (ops/call-presence! host c/room (:owner host) %) (:call-off (room)))]
              (is (= ["Owner" "Owner" nil] (map tell [:transcript-off :transcript-off :transcript-on]))))
            (testing "its video is a matter of its own"
              (is (true? (:offer-video? (room))))
              (is (:receipt (call :set-call-default (assoc settings :command (uuid) :kind "video" :basis (:call-version (room))))))
              (is (= [false false] ((juxt :offer-video? :offer-captions?) (room))))
              (let [tell #(do (ops/call-presence! host c/room (:owner host) %)
                              (let [r (room)] [(:video-off r) (:video-busy? r) (:video (:call-goes-on r)) (contains? (:call-wished r) :video) (:call-off r)]))]
                (is (= [["Owner" nil false false nil] [nil nil false true nil] [nil true false true nil] [nil nil false true nil]
                        [nil nil true true nil] ["Owner" nil true false nil] ["Owner" nil false false nil]]
                       (map tell [:video-off :video-on :video-busy :video-on :video :video-off :video-ended]))
                    "it goes on until Jitsi says that it ended")))
            (let [card (last (:chat (call :workspace {})))
                  start (get-in card [:call :start])
                  event {:conference "sample" :start (str (java.time.Instant/ofEpochMilli start))
                         :parts ["One" "Two"]}]
              (reset! root (:id card))
              (is (= #{"Owner"} (get-in card [:call :participants])))
              (is (nil? (get-in card [:call :end])))
              (ops/call-presence! host c/room (:owner host) :captions)
              (ops/call-presence! host c/room (:owner host) :finished)
              (dotimes [_ 2] (ops/receive-meeting! host (constantly "sample") event))
              (is (= ["One" "Two"] (mapv :text (filter :reply (:chat (call :workspace {:thread @root}))))))))))
       (open
        (fn [_ call]
          (let [cards (keep :call (:chat (call :workspace {})))]
            (is (= 1 (count cards)))
            (is (every? (first cards) [:end :captioned? :transcript])))))))))

(deftest schedule-health-distinguishes-a-deadline-from-a-review
  (let [fixed {:interval 60000 :state :enabled :next-fire 1000}
        state (atom {:activities {:a {:plan fixed}
                                  :b {:plan (assoc fixed :follow {:agent "agent"})}
                                  :c {:plan (assoc fixed :state :paused)}
                                  :d {:plan (assoc fixed :state :held)}}})
        service (atom {:faults #{:a :c :d} :wiki {:b :review}})
        read-at #(set (automation/schedule-health {:state state :monitor-service service} %))]
    (is (= #{{:fault? true :late-ms 0} {:fault? false}} (read-at 999)))
    (is (= #{{:fault? true :late-ms 500} {:fault? false}} (read-at 1500)))
    (reset! service {:wiki {:b :fault}})
    (is (= #{{:fault? false :late-ms 500} {:fault? true}} (read-at 1500)))
    (swap! state assoc-in [:activities :b :plan :state] :stopped)
    (is (= #{{:fault? false :late-ms 500}} (read-at 1500)))))
