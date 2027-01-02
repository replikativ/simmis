(ns is.simm.desktop.conversation-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [is.simm.room-query :as room-query]
            [dvergr.room.store :as room-store]
            [dvergr.discourse :as d]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.projection :as projection]
            [is.simm.desktop.receipts :as receipts]
            [is.simm.desktop.maintenance :as maintenance]
            [is.simm.rooms.journal :as journal]
            [is.simm.desktop.conversation :as conversation]
            [is.simm.desktop.speaker :as speaker]))

(defn- with-desk [open owner f]
  (open (fn [host] (f (:control host) (c/as host owner)))))

(deftest public-window-and-addressed-replay
  (c/with-rooms {:owner-name "Example"}
   (fn [{actor :owner open :open}]
  (let [sender (keyword actor)
        root (d/message sender :team "Project")
        thread (str (:id root))
        secret (d/reply :manager :_runs "private" root)
        request {:command (str (random-uuid)) :text "@guide intake name contact" :reply thread}
        expected (atom nil)]
    (do
      (with-desk open actor
        (fn [room invoke!]
          (d/post! room root)
          ;; All 51 replies and the hidden message tie in wall clock time.
          ;; Their append order is the durable writer's local order.
          (let [ts (:ts root)]
            (doseq [i (range 51)]
              (d/post! room (assoc (d/reply sender :team (str i) root) :ts ts))
              (when (>= i 48)
                (let [view (invoke! :workspace {:thread thread})]
                  (is (= (min 50 (inc i)) (count (:chat view))))
                  (is (= (= i 50) (some? (:older view)))))))
            (d/post! room (assoc secret :ts ts)))
          (let [day (is.simm.desktop.room-journal/day (:ts root))
                first-page (invoke! :calendar {:date day})
                next-page (invoke! :calendar {:date day :after (:after first-page)})
                rows (concat (:rows first-page) (:rows next-page))]
            (is (= 30 (count (:rows first-page))) (pr-str (keys first-page)))
            (is (= 22 (count (:rows next-page))))
            (is (= 52 (count (distinct (map :id rows)))))
            (is (= thread (:id (first rows))))
            (let [instant (java.time.Instant/ofEpochMilli (:time (first rows)))
                  zone "Asia/Tokyo"
                  local {:date (str (java.time.LocalDate/ofInstant instant (java.time.ZoneId/of zone))) :zone zone}
                  page (invoke! :calendar local)
                  more (invoke! :calendar (assoc local :after (:after page)))]
              (is (= zone (:zone page) (:zone more)))
              (is (= rows (concat (:rows page) (:rows more))))
              (is (= :invalid (:error (invoke! :calendar (assoc local :date (:next page) :after thread))))))
            (let [skipped (invoke! :calendar {:date "2011-12-30" :zone "Pacific/Apia"})]
              (is (= [] (:rows skipped)))
              (is (= "2011-12-31" (:next skipped))))
            (is (empty? (:rows (invoke! :calendar {:date (:next first-page)}))))
            (is (= :invalid (:error (invoke! :calendar {:date "2025-02-29"}))))
            (is (= :invalid (:error (invoke! :calendar {:date day :after (str (:id secret))}))))
            (is (= :invalid (:error (invoke! :calendar {:date (:next first-page) :after thread}))))
            (is (= 5 (count (:rows (invoke! :briefing {})))))
            (is (not-any? #(= "private" (:summary %)) (:rows (invoke! :briefing {})))))
          (let [find! #(invoke! :search {:query (str "type:message " %)})
                results (find! "proj")]
            (is (= [thread] (mapv :id (mapcat :messages (:groups results)))))
            (is (= [thread] (mapv :id (mapcat :messages (:groups (find! "from:Example project"))))))
            (is (empty? (mapcat :messages (:groups (find! "private")))))
            (is (empty? (mapcat :messages (:groups (find! "from:other project"))))))
          (is (= (mapv str (range 51))
                 (mapv :text (:chat (invoke! :workspace {:thread thread :limit 100})))))
          (is (= :invalid (:error (invoke! :workspace {:limit 201}))))
          (let [latest (invoke! :message-history {:room c/room})
                earlier (invoke! :message-history {:room c/room :before (:older latest)})
                rows (concat (:rows latest) (:rows earlier))]
            (is (= 30 (count (:rows latest))))
            (is (= (conj (mapv str (reverse (range 51))) "Project") (mapv :summary rows)))
            (is (= latest (invoke! :message-history {:room c/room})))
            (is (= :invalid (:error (invoke! :message-history {:room c/room :before (str (:id secret))})))))
          (let [hidden (str (:id secret))]
            (is (= :invalid (:error (invoke! :workspace {:before hidden}))))
            (is (= :invalid (:error (invoke! :workspace {:anchor hidden}))))
            (is (= ["Project"] (mapv :text (:chat (invoke! :workspace {:anchor thread})))))
            (is (= :denied (:error (invoke! :post (assoc request :reply hidden))))))
          (let [latest (invoke! :workspace {})
                ;; A newer public append between pages must not shift the cut.
                _ (d/post! room (d/message sender :team "Another thread"))
                earlier (invoke! :workspace {:before (:older latest)})]
            (is (= (mapv str (range 1 51)) (mapv :text (:chat latest))))
            (is (= (-> latest :chat first :id) (:older latest)))
            (is (= ["Project" "0"] (mapv :text (:chat earlier))))
            (is (nil? (:older earlier)))
            ;; Return to the same next page even after another root arrived.
            (is (= (-> latest :chat last :id) (:newer earlier)))
            (is (= (:chat latest) (:chat (invoke! :workspace {:anchor (:newer earlier)}))))
            (let [first-page (invoke! :workspace {:anchor thread :limit 20})
                  advance #(invoke! :workspace {:anchor (:newer %) :limit 20})
                  pages (take 4 (iterate advance first-page))]
              (is (= (concat ["Project"] (map str (range 51)) ["Another thread"])
                     (distinct (mapcat #(map :text (:chat %)) pages))))
              (is (nil? (:newer (last pages)))))
            (is (= {:author "Example" :text "Project"} (-> latest :chat first :parent))))
          (let [ack (invoke! :post request)
                request-id (get-in ack [:receipt :message])]
            (is (string? request-id))
            (is (= ack (invoke! :post request)))
            (is (= :conflict (:error (invoke! :post (dissoc request :reply)))))
            (is (:recorded (invoke! :receipt {:command (:command request)})))
            (let [latest (invoke! :workspace {:thread thread})
                  earlier (invoke! :workspace {:thread thread :before (:older latest)})
                  all (into (:chat earlier) (:chat latest))
                  reply (last all)]
              (is (= {:author "Example" :id thread :text "Project"} (:root latest) (:root earlier)))
              (is (= :denied (:error (invoke! :workspace {:thread (str (:id secret))}))))
              (is (= 53 (count all)))
              (is (every? #(= thread (:thread %)) all))
              (is (= speaker/label (:author reply)))
              (is (integer? (:time reply)))
              (is (some? (parse-uuid (get-in reply [:guide-activity :source-id]))))
              (is (= {:current? true :model-calls 0 :tool-calls 0}
                     (dissoc (:guide-activity reply) :source-id)))
              (is (not-any? :guide-activity (butlast all)))
              (is (= request-id (:reply reply)))
              (is (= [(:id reply)] (mapv :id (filter :direct? (:rows (invoke! :briefing {}))))))
              (is (re-find #"confirm summary" (:text reply)))
              (reset! expected all)))))
      (with-desk open actor
        (fn [_ invoke!]
          (is (:receipt (invoke! :post request)))
          (let [latest (invoke! :workspace {:thread thread})
                earlier (invoke! :workspace {:thread thread :before (:older latest)})]
            (is (= @expected (into (:chat earlier) (:chat latest))))))))))))

(deftest guide-admission-survives-reopen
  (c/with-rooms {:peers ["Colleague"]}
   (fn [{owner :owner [peer] :peers reopen :open}]
  (let [open (fn [f] (reopen (fn [host] (f (c/as host owner) (c/as host peer)))))
        command #(assoc % :command (str (random-uuid)))
        completed (command {:text "@guide intake contact"})
        interrupted (command {:text "@guide research callbacks"})
        pinned (command {:text "@guide check contact"})
        fresh (command {:text "@guide help"})
        pause (command {:enabled false :basis 0})
        original (atom nil)
        paused (atom nil)]
    (do
      (open
       (fn [admin colleague]
         (is (= {:guide-enabled true :guide-version 0 :name speaker/label
                 :source speaker/source :operations []}
                (admin :program {})))
         (is (= :denied (:error (colleague :program {}))))
         (is (= :denied (:error (colleague :set-guide pause))))
         (let [before (admin :workspace {})
               activity (:automations before)]
           (is (nil? (:automations (colleague :workspace {}))))
           (is (uuid? (parse-uuid (get-in activity [:guide :source-id]))))
           (is (zero? (get-in activity [:guide :position])))
           (is (= [] (:plans activity) (:outstanding activity)))
           (is (= before (admin :workspace {}))))
         (reset! original (colleague :post completed))
         (is (:receipt @original))
         ;; Commit the request but interrupt the worker before its reply.
         (with-redefs [speaker/respond! (fn [& _] (throw (ex-info "interrupted" {})))]
           (is (= :unavailable (:error (colleague :post interrupted)))))
         (reset! paused (admin :set-guide pause))
         (is (:receipt @paused))
         (let [view (admin :workspace {})]
           (is (false? (:guide-enabled view)))
           (is (= 1 (get-in view [:automations :guide :position]))))
         (is (= @paused (admin :set-guide pause)))
         (is (= :conflict (:error (admin :set-guide (assoc pause :enabled true)))))
         (is (= :stale (:error (admin :set-guide (command {:enabled true :basis 0})))))
         (let [view (colleague :workspace {})]
           (is (false? (:guide-enabled view)))
           (is (= (get-in @paused [:receipt :position]) (:guide-version view)))
           (is (= ["Colleague" speaker/label "Colleague"] (mapv :author (:chat view))))
           (is (= @original (colleague :post completed)))
           (is (= :conflict (:error (colleague :post (assoc completed :text "@guide help")))))
           (is (= :paused (:error (colleague :post interrupted))))
           (is (= :paused (:error (colleague :post fresh))))
           (is (= {:recorded false} (colleague :receipt (select-keys fresh [:command]))))
           (is (= (:chat view) (:chat (colleague :workspace {}))))
           (is (:receipt (colleague :post (command {:text "Discussion continues"})))))))
      (open
       (fn [admin colleague]
         (let [program (admin :program {})
               resume (command {:enabled true :basis (:guide-version program)})]
           (is (false? (:guide-enabled program)))
           (is (= @paused (admin :set-guide pause)))
           (is (= @original (colleague :post completed)))
           (is (= :paused (:error (colleague :post fresh))))
           (is (= :denied (:error (colleague :set-guide resume))))
           (is (:receipt (admin :set-guide resume)))
           (is (true? (:guide-enabled (colleague :workspace {}))))
           ;; Replaying an old pause receipt must not apply it a second time.
           (is (= @paused (admin :set-guide pause)))
           (is (true? (:guide-enabled (admin :program {}))))
           (is (:receipt (colleague :post interrupted)))
           (is (:receipt (colleague :post fresh)))
           (is (= ["Colleague" speaker/label "Colleague" "Colleague"
                   speaker/label "Colleague" speaker/label]
                  (mapv :author (:chat (colleague :workspace {}))))))))
      (open
       (fn [admin colleague]
         (is (true? (:guide-enabled (admin :program {}))))
         (is (= @original (colleague :post completed)))
         (is (= 7 (count (:chat (colleague :workspace {})))))
         (let [install #(command {:basis (:guide-version (admin :program {})) :text %})
               first-cmd (install "contact summary")]
           (is (= :denied (:error (colleague :install-checklist first-cmd))))
           (is (= :invalid (:error (admin :install-checklist (install "a a")))))
           (is (:receipt (admin :install-checklist first-cmd)))
           (is (= :stale (:error (admin :install-checklist (command first-cmd)))))
           (with-redefs [speaker/respond! (fn [& _] (throw (ex-info "interrupted" {})))]
             (is (= :unavailable (:error (colleague :post pinned)))))
           (is (:receipt (admin :install-checklist (install "name"))))
           (is (:receipt (admin :install-checklist first-cmd))))))
      (open
       (fn [admin colleague]
         (is (= ["name"] (get-in (admin :program {}) [:checklist :fields])))
         (is (:receipt (colleague :post pinned)))
         (is (= ["contact" "summary"]
                (-> (colleague :workspace {}) :chat last :guide-activity :checklist :fields)))
         (is (= "Checklist — confirm summary." (:text (last (:chat (colleague :workspace {})))))))))))))

(deftest public-replies-do-not-expose-private-ancestors
  (c/with-rooms {:owner-name "Example"}
   (fn [{actor :owner open :open}]
  (let [hidden (d/message :manager :_runs "private prompt")
        response (d/reply (keyword actor) :team "public outcome" hidden)]
    (do
      (with-desk open actor
        (fn [room invoke!]
          (d/post! room hidden)
          (d/post! room response)
          (d/post! room (d/message :agent :team "Finished" nil
                                   {:role :assistant
                                    :activities [{:activity/id (random-uuid)
                                                  :activity/kind :tool :activity/verb :invoke
                                                  :activity/status :failed :activity/tool-name "lookup"
                                                  :activity/outcome "private detail"}]}))
          (let [view (invoke! :workspace {})
                row (first (:chat view))]
            (is (empty? (dh/q '[:find ?child ?parent :in $ % :where (reply ?child ?parent)]
                               @(room-store/room-connection room) room-query/rules)))
            (is (= {:kind :tool :verb :invoke :tool "lookup" :status :failed}
                   (dissoc (get-in view [:chat 1 :work 0]) :id)))
            (is (not (.contains (pr-str view) "private detail")))
            (is (= "public outcome" (:text row)))
            (is (nil? (:parent row)))
            (is (nil? (:reply row)))
            (is (nil? (:thread row)))
            (is (not (.contains (pr-str view) (str (:id hidden)))))
            (is (not (.contains (pr-str view) "private prompt")))))))))))

(deftest internal-hits-cannot-truncate-a-room-search
  (c/with-rooms {:owner-name "Example"}
   (fn [{actor :owner open :open}]
  (let []
    (do
      (with-desk open actor
        (fn [room invoke!]
          (dotimes [_ 15] (d/post! room (d/message :manager :_runs "receipt")))
          (d/post! room (d/message (keyword actor) :team "A longer message about a receipt"))
          (let [find! #(first (:groups (invoke! :search {:query (str "type:message " %)})))
                result (find! "receipt")]
            (is (= ["A longer message about a receipt"] (mapv :summary (:messages result))))
            (is (false? (:limited? result)))
            (is (empty? (:messages (find! "from:manager receipt"))))
            (dotimes [_ 13] (d/post! room (d/message (keyword actor) :team "receipt")))
            (let [result (find! "receipt")]
              (is (= 12 (count (:messages result))))
              (is (:limited? result)))))))))))

(deftest post-rule-agrees-with-envelope-routing
  (c/with-rooms {:owner-name "Example"}
   (fn [{actor :owner open :open}]
  (let [post #(d/message (keyword actor) %1 %2)
        messages [(post :team "team") (post :guide "guide") (post :_runs "trigger")
                  (post nil "broadcast") (post :ada "internal")
                  (d/with-recipients (post nil "shared") #{:team :ada})
                  (d/with-recipients (post nil "direct") #{:ada :bob})]]
    (do
      (with-desk open actor
        (fn [room invoke!]
          (doseq [m messages] (d/post! room m))
          (let [db @(room-store/room-connection room)
                expected #{"team" "guide" "shared"}]
            (is (= expected (set (map :text (:chat (invoke! :workspace {}))))))
            (is (= expected (set (for [m messages
                                       :when (room-query/post? (:to m) (get-in m [:metadata :dvergr/recipients]))]
                                   (:content m)))))
            (is (= expected (set (dh/q '[:find [?text ...] :in $ %
                                          :where (post ?m) [?m :message/content ?text]]
                                        db room-query/rules))))))))))))

(deftest paging-agrees-with-the-room-relation
  ;; Many hidden envelopes between posts, two rooms and an absent cursor.
  ;; Compare against the complete Datalog result, outside the timed UI path.
  (let [config {:store {:backend :memory :id (random-uuid)} :schema-flexibility :write}]
    (dh/create-database config)
    (let [conn (dh/connect config)]
      (try
        (dh/transact conn
          (mapv (fn [[a t]] {:db/ident a :db/valueType t :db/cardinality :db.cardinality/one})
                [[:message/chat :db.type/ref] [:message/id :db.type/uuid]
                 [:message/to :db.type/keyword] [:message/recipients :db.type/keyword]]))
        (dh/transact conn
          (into [{:db/id -1 :message/id (random-uuid)} {:db/id -2 :message/id (random-uuid)}]
                (for [i (range 1024)]
                  {:message/chat (if (zero? (mod i 5)) -1 -2)
                   :message/to (if (< 300 i 700) :_runs :team) :message/id (random-uuid)})))
        (let [db @conn
              room (apply min (map first (dh/q '[:find ?r :where [_ :message/chat ?r]] db)))
              rows (sort-by first (dh/q (into '[:find ?m ?id :in $ ?chat :where] room-query/post-clauses) db room))
              cursor (first (nth rows (quot (count rows) 2)))
              page (partial #'conversation/page db room nil)]
          (is (= (take 51 (reverse rows)) (page Long/MAX_VALUE :older 51)))
          (is (= (take 51 (reverse (take-while #(< (first %) cursor) rows))) (page cursor :older 51)))
          (is (= (take 51 (drop-while #(<= (first %) cursor) rows)) (page cursor :newer 51)))
          (is (= rows (page 0 :newer 1025))))
        (finally (dh/release conn) (dh/delete-database config))))))

(deftest conversations-by-latest-visible-post
  (c/with-rooms {:owner-name "Example"}
    (fn [{actor :owner open :open}]
      (with-desk open actor
        (fn [room invoke!]
          (let [sender (keyword actor)
                old (d/message sender :team "Quote")
                recent (d/message sender :team "Schedule")
                hidden (d/message sender :_runs "Internal")
                page #(invoke! :workspace {:conversations true :limit 1})
                change! #(invoke! :change-message (merge {:message (str (:id old))
                                                         :command (str (random-uuid))} %))]
            (is (= [] (:conversations (page))))
            (doseq [m [old recent hidden (d/reply sender :team "Hidden root" hidden)]]
              (d/post! room m))
            (is (= "Schedule" (-> (page) :conversations first :text)))
            (doseq [i (range 51)]
              (d/post! room (assoc (d/reply sender :team (str "Offer " i) old) :ts (dec (:ts old)))))
            (let [{:keys [conversations older]} (page)]
              (is (= [{:id (str (:id old)) :text "Quote" :excerpt "Offer 50" :replies 50 :more? true}]
                     (mapv #(select-keys % [:id :text :excerpt :replies :more?]) conversations)))
              (is (some? older))
              (d/post! room (d/reply sender :_runs "secret" recent))
              (is (= older (:older (page))))
              (d/post! room (d/reply sender :team "Tomorrow" recent))
              (let [second-page (invoke! :workspace older)]
                (is (:new-activity? second-page))
                (is (= [["Schedule" 0]] (mapv (juxt :text :replies) (:conversations second-page))))
                (is (nil? (:older second-page))))
              (is (= "Tomorrow" (-> (page) :conversations first :excerpt)))
              (is (:receipt (change! {:text "New quote"})))
              (is (:stale? (invoke! :workspace older)))
              (let [next-page (:older (page))]
                (is (= "New quote" (-> (invoke! :workspace next-page) :conversations first :text)))
                (is (:receipt (change! {:delete true})))
                (is (:stale? (invoke! :workspace next-page)))
                (is (= [conversation/deleted "Offer 50"]
                       ((juxt :text :excerpt) (-> (invoke! :workspace (:older (page))) :conversations first))))))
            (is (= :invalid (:error (invoke! :workspace {:conversations true :thread (str (:id old))}))))))))))

(deftest a-local-discussion-survives-interruption
  (c/with-rooms {:peers ["Kim"] :rooms [c/room c/other-room]}
    (fn [{:keys [open owner peers]}]
      (let [memory (c/id)
            request {:command (c/id) :room c/room :memory memory :generation 1}
            discuss #(ops/discuss-conversation! %1 %2 %3 (constantly true))
            binding (conversation/discussion-key c/room memory 1)
            root (str (conversation/discussion-root binding))]
        (open
         (fn [host]
           (let [invoke! (c/as host owner)]
             (is (thrown? Exception (ops/discuss-conversation! host owner request (constantly false))))
             (is (empty? (journal/events host)))
             (with-redefs [conversation/ensure-discussion! (fn [& _] (throw (ex-info "interrupted" {})))]
               (is (thrown? Exception (discuss host owner request))))
             (is (= [:claim-discussion] (map :op (journal/events host))))
             (doseq [op [:receipt :recover]]
               (is (false? (:recorded (invoke! op (select-keys request [:command]))))))
             (is (empty? (:chat (invoke! :workspace {})))))))
        (open
         (fn [host]
           (let [invoke! (c/as host owner)
                 record! journal/record!]
             (is (thrown? Exception (ops/discuss-conversation! host owner request (constantly false))))
             (is (thrown? Exception (discuss host owner (assoc request :generation 2))))
             (is (thrown? Exception (discuss host (first peers) request)))
             (with-redefs [journal/record! (fn [desk f event]
                                             (if (= :discuss-conversation (:op event))
                                               (throw (ex-info "lost receipt" {}))
                                               (record! desk f event)))]
               (is (thrown? Exception (discuss host owner request))))
             (is (= [root] (mapv :id (:chat (invoke! :workspace {}))))))))
        (open
         (fn [host]
           (let [invoke! (c/as host owner)
                 result (discuss host owner request)
                 events (journal/events host)
                 rows (conversation/room-batch host 0)]
             (is (= root (get-in result [:receipt :thread])))
             (is (= result (discuss host owner request)))
             (is (= events (journal/events host)))
             (is (= [:claim-discussion :discuss-conversation] (map :op events)))
             (is (not (str/includes? (pr-str events) memory)))
             (is (:recorded (invoke! :receipt (select-keys request [:command]))))
             (is (= [true] (mapv :generated? rows)))
             (is (= {:cursor (:cursor (first rows)) :ids []} (maintenance/next-batch @(:state host) rows)))
             (is (empty? (:turns @(:state host))))
             (is (:source-discussion? (:root (invoke! :workspace {:thread root}))))
             (doseq [path [(assoc request :room c/other-room)
                           (assoc request :command (c/id) :generation 2)]]
               (let [other (get-in (discuss host owner path) [:receipt :thread])]
                 (is (string? other))
                 (is (not= root other))))
             (is (thrown? Exception (discuss host owner (assoc request :memory (c/id)))))
             (let [prior (speaker/lookup-message (:control host) (parse-uuid root))]
               (doseq [object [{:kind :other :id binding} {:kind ::conversation/discussion :id (random-uuid)}]]
                 (with-redefs [speaker/lookup-message (fn [_ _] (assoc-in prior [:metadata :object] object))]
                   (is (thrown? Exception (conversation/ensure-discussion! (:control host) binding (parse-uuid root))))))))))))))

(deftest simultaneous-discussions-share-one-neutral-root
  (c/with-rooms {:peers ["Kim"]}
    (fn [{:keys [open owner peers]}]
      (open
       (fn [host]
         (let [start (promise)
               path {:room c/room :memory (c/id) :generation 1}
               writers (mapv (fn [actor]
                               (future
                                 @start
                                 (let [reply (ops/discuss-conversation! host actor (assoc path :command (c/id)) (constantly true))
                                       thread (get-in reply [:receipt :thread])]
                                   [thread ((c/as host actor) :post {:command (c/id) :reply thread :text actor})])))
                             [owner (first peers)])]
           (deliver start true)
           (let [results (mapv #(deref % 30000 nil) writers)
                 root (ffirst results)
                 replies (:chat ((c/as host owner) :workspace {:thread root}))]
             (is (every? (comp :receipt second) results))
             (is (= [root root] (mapv first results)))
             (is (= #{owner (first peers)} (set (map :text replies))))
             (is (= 1 (count (filter #(= :claim-discussion (:op %)) (journal/events host))))))))))))

(deftest recent-commands-follow-the-journal
  (let [rows (concat (for [i (range 25)] {:command i :op :set-guide :enabled (even? i)})
                     [{:command 32 :op :claim-discussion :binding :b :root "id"}
                      {:command 33 :op :ask-model :run "r" :trigger "t"}
                      {:command 34 :op :steer-model :run "r"}
                      {:op :guidance-taken :run "r" :step 2}
                      {:command 32 :op :discuss-conversation}
                      {:command 35 :op :stop-model :run "r"}
                      {:command 36 :op :change-message :message "t" :text "edited"}
                      {:command 37 :op :monitor-tick}
                      {:command 38 :op :observation-result}
                      {:command 36 :op :monitor-tick}])]
    (doseq [s (reductions #'ops/fold ops/initial (map-indexed #(assoc %2 :position (inc %1)) rows))]
      (is (= (->> (vals (:receipts s))
                  (remove #(#{:monitor-tick :observation-result} (:op %)))
                  (sort-by :position) (take-last 12)
                  (mapv #(select-keys % [:op :position :actor :enabled :decision])))
             (receipts/recent s))))))

(deftest shared-page-keeps-only-timeline-facts
  (let [a {:activity/id "a" :activity/kind :tool :activity/verb :start :activity/outcome "secret"}
        msg {:id 1 :from :a :to :team :content "hello" :reasoning "secret"
             :metadata {:object {:kind :card :id 2 :private "secret"}
                        :dvergr/recipients #{:team} :activities (repeat 33 a)}
             :tool-uses [{:input "secret"}]}
        item (#'conversation/page-item msg)]
    (is (= (assoc (select-keys msg [:id :from :to :content])
                  :metadata {:object {:kind :card :id 2} :dvergr/recipients #{:team}}
                  :work (vec (repeat 32 {:id "a" :kind :tool :verb :start}))
                  :work-truncated? true) item)))
  (let [large {:items [{:content (str (String. (char-array 524288)) "x")}]}
        slot (atom nil)]
    (is (identical? large (projection/at slot (Object.) (constantly large) #'conversation/retain-page?)))
    (is (nil? @slot))))

(defn- capture [desk actor]
  (conversation/capture-window (merge desk (journal/read-basis desk)) {:actor actor}))

(deftest an-edit-retires-even-a-late-preparation
  (c/with-rooms {}
    (fn [{owner :owner open :open}]
      (let [cached (atom nil)]
        (open
         (fn [host]
           (let [call (c/as host owner)
                 id (get-in (call :post {:command (str (random-uuid)) :text "before"}) [:receipt :message])
                 change! #(call :change-message (assoc % :command (str (random-uuid)) :message id))
                 cache (:latest-page host)
                 late (capture host owner)]
             (reset! cached cache)
             (is (string? id))
             (is (:receipt (change! {:text "after"})))
             (is (= "before" (get-in (late) [:chat 0 :text])))
             (is (nil? @@cache))
             (is (= "after" (get-in ((capture host owner)) [:chat 0 :text])))
             (is (some? @@cache))
             (is (:receipt (change! {:delete true})))
             (is (nil? @@cache))
             (is (= conversation/deleted (get-in ((capture host owner)) [:chat 0 :text]))))))
        (is (nil? @@@cached))))))

(deftest only-public-references-are-shared
  (c/with-rooms {}
    (fn [{owner :owner open :open}]
      (open
       (fn [{:keys [control] :as desk}]
         (let [sender (keyword owner)
               hidden (d/message :manager :_runs "private")
               root (d/message sender :team "visible")
               reply (d/reply sender :team "second" root)
               imported (assoc (d/reply sender :team "third" hidden) :thread-root-id (:id hidden))
               page #(conversation/window % {:actor owner})
               lookup @#'conversation/public-message
               calls (atom [])]
           (doseq [msg [hidden root reply imported]] (d/post! control msg))
           (let [full (page desk)
                 [_ second-row third-row] (:chat full)]
             (is (= (str (:id root)) (:reply second-row)))
             (is (nil? (:parent second-row)))
             (is (every? nil? (map third-row [:parent :reply :thread])))
             (with-redefs-fn {#'conversation/public-message (fn [db chat id]
                                                              (swap! calls conj id)
                                                              (lookup db chat id))}
               (fn []
                 (dotimes [_ 3]
                   (is (= full ((capture desk owner)))))
                 (is (= [(:id hidden)] @calls)))))))))))

(deftest latest-page-follows-the-tracked-room-value
  (c/with-rooms {:peers ["Colleague"]}
    (fn [{:keys [open owner peers]}]
      (open
       (fn [{:keys [conn control latest-page] :as host}]
         (let [root (d/message (keyword owner) :team "original")
               viewer (first peers)
               check! (fn [actor reuse?]
                        (let [prior @@latest-page
                              result ((capture host actor))]
                          (is (= (conversation/window host {:actor actor}) result))
                          (is (= reuse? (identical? prior @@latest-page)))
                          (:chat result)))
               admin (c/as host owner)
               set-guide! #(admin :set-guide {:command (c/id) :enabled %
                                              :basis (:guide-version @(:state host))})]
           (d/post! control root)
           (is (:own-post? (first (check! owner false))))
           (let [before @conn]
             (is (:receipt (set-guide! false)))
             (is (not (identical? before @conn)))
             (is (not (:own-post? (first (check! viewer true))))))
           (d/post! control (d/reply (keyword viewer) :team "reply" root))
           (is (= 1 (get-in (check! owner false) [0 :discussion :replies])))
           ;; Direct store changes bypass the desktop's explicit retirement.
           (dh/transact conn [[:db/add [:message/id (:id root)] :message/content "edited"]])
           (is (= "edited" (:text (first (check! viewer false)))))
           (d/post! control (d/message :agent :team "working" nil
                                       {:role :assistant
                                        :activities [{:activity/id (random-uuid) :activity/kind :tool
                                                      :activity/verb :invoke :activity/tool-name "lookup"}]}))
           (is (= "lookup" (get-in (check! owner false) [2 :work 0 :tool])))
           (let [activity (dh/q '[:find ?e . :where [?e :activity/tool-name "lookup"]] @conn)]
             (dh/transact conn [[:db/add activity :activity/tool-name "search"]]))
           (is (= "search" (get-in (check! owner false) [2 :work 0 :tool])))
           ;; A replacement policy must not certify a later edit, even if
           ;; the new policy's token itself remains identical.
           (dh/transact conn {:tx-data [] :tx-options {:track-dependencies
                                                       {::conversation/latest {:namespaces #{"room"}}}}})
           (check! owner false)
           (dh/transact conn [[:db/add [:message/id (:id root)] :message/content "again"]])
           (is (= "again" (:text (first (check! owner false)))))
           (dh/transact conn {:tx-data [] :tx-options {:track-dependencies {::conversation/latest nil}}})
           (check! owner false)
           (is (:receipt (set-guide! true)))
           (check! owner false)
           (check! viewer true))))
      ;; Opening an existing room enrolls again without a separate write.
      (open
       (fn [{:keys [conn control latest-page] :as host}]
         (let [before ((capture host owner))
               entry @@latest-page]
           (dh/transact conn [[:db/add (#'conversation/chat-id @conn (:id control))
                               :chat/updated-at (java.util.Date. 3)]])
           (is (= before ((capture host owner))))
           (is (identical? entry @@latest-page))))))))

(deftest latest-rows-follow-the-journal-and-directory-independently
  (c/with-rooms {:peers ["Colleague"]}
    (fn [{:keys [open owner peers]}]
      (open
       (fn [{:keys [control] :as desk}]
         (let [post (d/message (keyword owner) :team "original")
               _ (d/post! control post)
               host (merge desk (journal/read-basis desk))
               renamed (assoc-in host [:people owner] "Renamed")
               changed (assoc renamed :state (delay (assoc-in @(:state host)
                                                              [:changed (str (:id post)) :at] 12)))
               reads (atom 0)
               lookups (atom 0)
               lookup @#'conversation/chat-id
               build @#'conversation/public-rows
               check! (fn [desk actor]
                        (let [opts {:actor actor :admin? (= actor owner)}
                              expected (conversation/window desk opts)
                              result (with-redefs-fn
                                       {#'conversation/chat-id
                                        (fn [& args] (swap! lookups inc) (apply lookup args))
                                        #'conversation/public-rows
                                        (fn [& args] (swap! reads inc) (apply build args))}
                                       (conversation/capture-window desk opts))]
                          (is (= expected result))
                          (first (:chat result))))]
           (is (= #{:edit :delete} (:may (check! host owner))))
           (is (nil? (:may (check! host (first peers)))))
           (is (= 1 @reads))
           (is (= "Renamed" (:author (check! renamed owner))))
           (is (= 2 @reads))
           (is (= 12 (:edited (check! changed (first peers)))))
           (is (= 3 @reads))
           ;; A late reader can replace the slot but cannot change its basis.
           (is (nil? (:edited (check! host owner))))
           (is (= 12 (:edited (check! changed owner))))
           (is (= 1 @lookups))))))))
