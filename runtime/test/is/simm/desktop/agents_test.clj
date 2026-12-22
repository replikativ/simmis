(ns is.simm.desktop.agents-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as dh]
            [dvergr.discourse :as d]
            [is.simm.room-query :as room]
            [is.simm.desktop.agents :as agents]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.operations :as ops]))

(defn- uuid [] (str (random-uuid)))
(defn- cmd [m] (assoc m :command (uuid)))

(deftest attention
  (let [s {:roster {"a" {:actor :a :handle "@ada" :policy "mention" :active true}
                    "b" {:actor :b :handle "@bob" :policy "manual" :active true}}}]
    (let [owner {:handle "@owner" :active true :actor "owner"}
          plan #(agents/attention s [owner] %)]
      (is (= {:targets #{:a} :mentions #{"@owner" "@ada" "@bob"} :audience #{:owner :a :b}}
             (plan "@owner ask @ADA, @ada @bob")))
      (is (= #{:b} (:targets (plan "/ask @bob hi"))))
      (is (= #{} (:targets (plan "a@ada.test"))))
      (is (thrown? Exception (plan "@unknown hello")))
      (is (thrown? Exception (agents/attention s [owner owner] "@owner hello"))))))

(deftest multicast-recovery
  (let [path (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-roster-" (make-array java.nio.file.attribute.FileAttribute 0)))
        owner (uuid) peer (uuid)
        open (fn [f]
               (ledger/with-profile path
                 (fn [room run]
                   (ops/with-workspace room run owner {owner "Owner" peer "Peer"} nil (constantly nil)
                     (fn [host] (f host (partial ops/invoke! host owner) (partial ops/invoke! host peer)))))))
        add (fn [handle policy basis] (cmd {:name handle :handle handle :persona "reviewer" :basis basis :policy policy}))
        ada (add "Ada" "mention" 0)
        bob (add "Bob" "always" 1)
        post (cmd {:text "Please @ada @owner check"})
        root (atom nil)]
    (try
      (open
       (fn [host admin colleague]
         (let [limited (assoc host :limited? true)]
           (is (ops/can? limited owner :manage-agents))
           (is (not (ops/can? limited owner :admin)))
           (is (= :denied (:error (ops/invoke! limited owner :repl (cmd {:text "(+ 1 2)"}))))))
         (is (= :denied (:error (colleague :add-agent ada))))
         (is (:receipt (admin :add-agent ada)))
         (is (:receipt (admin :add-agent ada)))
         (is (= :stale (:error (admin :add-agent (add "Eve" "mention" 0)))))
         (is (= :conflict (:error (admin :add-agent (add "ADA" "mention" 1)))))
         (is (:receipt (admin :add-agent bob)))
         (is (:receipt (admin :add-agent (add "Eve" "manual" 2))))
         (let [respond agents/respond!]
           (with-redefs [agents/respond! (fn [room parent a]
                                           (if (= "Ada" (:name a)) (throw (ex-info "lost" {}))
                                               (respond room parent a)))]
             (is (= :unavailable (:error (colleague :post post))))))
         (let [view (admin :workspace {})]
           (is (= ["Peer" "Bob"] (mapv :author (:chat view))))
           (reset! root (get-in view [:chat 0 :id])))
         (let [db @(:conn host)]
           (is (= #{"@ada" "@bob"}
                  (set (dh/q '[:find [?handle ...] :in $ % ?id
                               :where [?p :message/id ?id] (post-recipient ?p ?a)
                                      (active-agent ?a) [?a :simmis.assignment/handle ?handle]]
                             db room/rules (parse-uuid @root)))))
           (is (= 3 (count (dh/q '[:find ?id ?name ?policy ?active
                                   :where [?a :simmis.assignment/id ?id]
                                          [?a :simmis.assignment/removed false]
                                          [?a :simmis.assignment/name ?name]
                                          [?a :simmis.assignment/policy ?policy]
                                          [?a :simmis.assignment/active ?active]] db))))
           (is (= #{[(parse-uuid (:command ada)) "@ada"] [(parse-uuid (:command bob)) "@bob"]}
                  (set (dh/q '[:find ?assignment ?handle
                               :in $ ?message
                               :where [?m :message/id ?message]
                                      [?m :message/recipients :team]
                                      [?m :message/recipients ?endpoint]
                                      [?a :simmis.assignment/actor ?endpoint]
                                      [?a :simmis.assignment/id ?assignment]
                                      [?a :simmis.assignment/handle ?handle]]
                             db (parse-uuid @root))))))
         (is (:receipt (admin :add-agent (add "New" "always" 3))))
         (is (:receipt (admin :set-agent (cmd {:basis 4 :agent (:command ada) :policy "pause"}))))
         (is (= :paused (:error (colleague :recover (select-keys post [:command])))))
         (is (:receipt (admin :set-agent (cmd {:basis 5 :agent (:command ada) :policy "mention"}))))
         (d/post! (:control host) (d/with-recipients (d/message :internal nil "secret") #{:one :two}))))
      (open
       (fn [host admin colleague]
         (is (:recorded (colleague :recover (select-keys post [:command]))))
         (is (:receipt (colleague :post post)))
         (is (= ["Peer" "Bob" "Ada"] (mapv :author (:chat (admin :workspace {})))))
         (is (= #{"Owner" "Ada" "Bob"} (set (map :author (get-in (admin :workspace {}) [:chat 0 :audience])))))
         (is (= ["Bob" "Ada"] (mapv :author (:chat (admin :workspace {:thread @root})))))
         (is (= ["Peer"] (mapv :author (:chat (admin :workspace {:anchor @root})))))
         (is (:receipt (admin :set-agent (cmd {:basis 6 :agent (:command ada) :policy "remove"}))))
         (is (= :unknown-mention (:error (admin :post (cmd {:text "@ada hello"})))))
         (is (:receipt (colleague :post (cmd {:text "/ask @eve test" :reply @root}))))
         (is (= #{"Bob" "New" "Eve"} (set (map :author (take-last 3 (:chat (admin :workspace {})))))))
         (is (:receipt (admin :add-agent (add "Ada" "manual" 7))))
         (is (= (:command ada) (get-in (admin :workspace {}) [:chat 2 :assignment])))
         (is (= #{(parse-uuid (:command ada))}
                (set (dh/q '[:find [?id ...] :in $ %
                             :where (post-author ?p ?a)
                                    [?a :simmis.assignment/handle "@ada"]
                                    [?a :simmis.assignment/id ?id]]
                           @(:conn host) room/rules))))
         (let [request (cmd {:text "@guide help"})]
           (with-redefs [d/post! (let [post! d/post!]
                                   (fn [room msg]
                                     (if (= :team (:to msg)) (throw (ex-info "interrupted" {})) (post! room msg))))]
             (is (= :unavailable (:error (admin :post request)))))
           (is (:receipt (admin :set-guide (cmd {:basis 0 :enabled false}))))
           (is (= :paused (:error (admin :recover (select-keys request [:command])))))
           (is (= #{"Bob" "New"} (set (map :author (take-last 2 (:chat (admin :workspace {}))))))))))
      (finally (doseq [file (reverse (file-seq path))] (io/delete-file file true))))))

(deftest contextual-attention-is-advisory
  (let [mira {:actor :mira :handle "@mira" :persona "researcher" :active true :policy "contextual"}
        s {:roster {"m" mira}}
        member {:actor "owner" :handle "@owner" :active true}
        plan #(agents/attention s [member] %1 %2 agents/contextual-decision)]
    (doseq [text ["Thanks!" "@owner compare the evidence?" "What time is it?"]]
      (is (empty? (disj (:audience (plan text nil)) :owner))))
    (doseq [[text parent] [["@mira hi" nil] ["Compare cohort data" nil] ["And the other?" :mira]]]
      (is (= [#{:mira} #{}] ((juxt :audience :targets) (plan text parent)))))
    (is (empty? (:audience (plan "Compare cohort data" :owner))))
    (is (= #{:mira} (:audience (agents/attention s [] "trigger" nil (fn [_ _] {:activation :enqueue})))))
    (is (empty? (:targets (agents/attention s [] "/ask @mira hi"))))))

(deftest room-inheritance-and-assignment-overrides
  (let [id (uuid)
        base {:model-session (uuid) :room-route "first"
              :roster {id {:id id :active true :policy "contextual"}}}
        model #(agents/effective % (get-in % [:roster id]))
        change (fn [s policy route]
                 (agents/change s (cmd {:op :set-agent :agent id :policy policy :route route})))
        switch #(assoc % :room-route "second" :model-session (uuid))]
    (is (not= (:session (model base)) (:session (model (switch base)))))
    (doseq [route ["custom" "off"]]
      (let [explicit (change base "contextual" route)
            paused (change (switch explicit) "pause" nil)
            resumed (change paused "contextual" nil)]
        (is (= (model explicit) (model (switch explicit))))
        (is (= route (:override (model resumed))))
        (is (= (when-not (= route "off") route) (:route (model resumed))))
        (is (not= (:session (model explicit)) (:session (model resumed))))
        (is (= "second" (:route (model (change resumed "contextual" "inherit")))))))))

(deftest run-lineage
  (let [parent (random-uuid) other (random-uuid)
        facts [[1 :run/id parent] [2 :run/id other]
               [3 :run/parent parent] [3 :run/caused-by parent] [3 :run/caused-by other]]]
    (is (= #{[1 3 1] [1 3 2]}
           (set (dh/q '[:find ?parent ?child ?cause :in $ %
                        :where (run-child ?parent ?child) (run-dependency ?child ?cause)]
                      facts room/rules))))))
