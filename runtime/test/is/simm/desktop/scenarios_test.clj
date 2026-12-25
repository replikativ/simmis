(ns is.simm.desktop.scenarios-test
  "What people do with an instance, from its first admin on."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.credit :as credit]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.instance :as instance]
            [is.simm.desktop.model-turn :as turn]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.organization :as organization]))

(defn- texts [host actor room] (mapv :text (:chat (ops/invoke! host actor :workspace {:room room}))))

(deftest small-company
  (c/with-company
    (fn [{:keys [admin open]}]
      (let [seen (atom nil)]
        (open
         (fn [host]
           (testing "the first admin starts with one private room and its assistant"
             (is (= [true] (map :personal? (c/directory host admin))))
             (is (= #{"@guide" "@var"} (set (map :handle (:agents (ops/invoke! host admin :workspace {:room (c/home host admin)})))))))
           (let [sam (c/add-person! host admin "Sam Partner")
                 kim (c/add-person! host admin "Kim Helper")
                 project (c/room! host sam "Launch")
                 wiki (c/native host sam project)]
             (testing "everyone gets their own"
               (is (= 3 (count (set (map #(c/home host %) [admin sam kim]))))))
             (testing "anyone starts a project and brings in others, including the admin"
               (do! host sam :add-member {:room project :person kim})
               (do! host kim :post {:room project :text "Hello @sam-partner"})
               (is (= ["Hello @sam-partner"] (texts host sam project)))
               (is (= "Kim Helper" (-> (ops/invoke! host sam :workspace {:room project}) :chat first :author)))
               (is (= :unknown-mention (refused host kim :post {:room project :text "Hello @ada-admin"})))
               (is (= :denied (refused host admin :workspace {:room project})))
               (do! host sam :add-member {:room project :person admin})
               (is (= ["Hello @sam-partner"] (texts host admin project))))
             (testing "members propose, the owner decides"
               (is (:manage-room? (c/entry host sam project)))
               (is (not (:manage-room? (c/entry host kim project))))
               (is (= :denied (refused host kim :save-file (assoc wiki :path "Plan.md" :basis "empty" :text "# Plan"))))
               (is (= :denied (refused host kim :add-agent {:room project :basis 0 :name "Mira" :handle "mira" :persona "researcher" :policy "manual"})))
               (let [basis (:revision (ops/invoke! host sam :files wiki))]
                 (do! host sam :save-file (assoc wiki :path "Plan.md" :basis basis :text "# Plan\n")))
               (is (re-find #"# Plan" (get-in (ops/invoke! host kim :files (assoc wiki :path "Plan.md")) [:document :text]))))
             (testing "a person shares a Memory of their own with a project they are in"
               (let [notes (get-in (do! host kim :create-memory {:title "Kim's notes"}) [:receipt :id])]
                 (is (= :denied (refused host sam :link-memory {:destination project :memory notes :mode "attach"})))
                 (do! host kim :link-memory {:destination project :memory notes :mode "attach" :permission "propose"})
                 (let [shared (some #(when (= notes (:id %)) %) (:memories (c/entry host sam project)))]
                   (is (= ["Kim's notes" "propose"] ((juxt :title :permission) shared)))
                   (is (not (:error (ops/invoke! host sam :files {:room project :memory notes :generation (:generation shared)}))))
                   (do! host kim :link-memory {:destination project :memory notes :mode "detach"})
                   (is (= {:error :denied} (ops/invoke! host sam :files {:room project :memory notes :generation (:generation shared)}))))))
             (reset! seen {:sam sam :kim kim :project project :wiki wiki}))))
        (testing "after a restart everything is as it was"
          (open
           (fn [host]
             (let [{:keys [sam kim project wiki]} @seen]
               (is (= ["Hello @sam-partner"] (texts host kim project)))
               (is (= "Launch" (:title (c/entry host sam project))))
               (is (re-find #"# Plan" (get-in (ops/invoke! host kim :files (assoc wiki :path "Plan.md")) [:document :text])))
               (is (= 1 (count (filter #(= "@var" (:handle %))
                                       (:agents (ops/invoke! host sam :workspace {:room (c/home host sam)}))))))))))))))

(deftest private-stays-private
  (c/with-company
    (fn [{:keys [admin open]}]
      (open
       (fn [host]
         (let [sam (c/add-person! host admin "Sam") kim (c/add-person! host admin "Kim")
               home (c/home host sam) hidden (c/room! host sam "Merger talks")
               memory (get-in (do! host sam :create-memory {:title "Merger numbers"}) [:receipt :id])
               words "zanzibar" secret (str "The " words " figure")
               message (get-in (do! host sam :post {:room hidden :text secret}) [:receipt :message])
               _ (do! host sam :post {:room home :text secret})
               file (c/native host sam hidden)
               saved (do! host sam :save-file (assoc file :path "Numbers.md" :text secret
                                                     :basis (:revision (ops/invoke! host sam :files file))))
               agent (:id (some #(when (= "@var" (:handle %)) %) (:agents (ops/invoke! host sam :workspace {:room home}))))
               ;; Every command, aimed at each private thing with real ids. An
               ;; admin's commands about people name nothing private, and would
               ;; really suspend the person whose attempts come next.
               attempts (for [[op [_ _ props required]] (apply dissoc (ops/catalog) contract/people-ops)
                              target [{:room hidden} {:room home}]
                              :let [ids {:memory (:memory file) :generation (:generation file) :path "Numbers.md"
                                         :agent agent :message message :person kim :destination (:room target)}
                                    sample (fn [{:keys [type format enum minimum]}]
                                             (cond enum (first enum) (= format "uuid") (c/id)
                                                   (= type "string") "x" (= type "integer") (or minimum 0) (= type "array") [] :else true))]]
                          [op (into (cond-> (select-keys (merge ids target) (keys props))
                                      (= op :transfer) (dissoc :memory))
                                    (for [k required :when (not (or (ids k) (target k)))] [k (sample (props k))]))])]
           (testing "the owner finds it"
             (let [found (pr-str (:groups (ops/invoke! host sam :search {:query words})))]
               (doseq [id [hidden home message]] (is (re-find (re-pattern id) found)))
               (is (re-find #"Numbers\.md" found))))
           (doseq [outsider [admin kim]]
             (testing (if (= outsider admin) "an admin" "another person")
               (doseq [[op args] attempts :let [reply (ops/invoke! host outsider op args)]]
                 (is (not (re-find (re-pattern (str words "|Merger")) (pr-str (dissoc reply :receipt)))) (pr-str op))
                 (when (or (:room args) (:destination args))
                   ;; Refused for lack of access, not because this
                   ;; test built a request nobody could make.
                   (is (#{:denied :private :no-access} (:error reply)) (pr-str op args reply))))
               (is (= outsider (:actor (:receipt (do! host outsider :create-room {:title "Still active"})))))
               (testing "finds no trace in listings, search or MCP"
                 (doseq [reply [(ops/invoke! host outsider :rooms {}) (ops/invoke! host outsider :briefing {})
                                (ops/invoke! host outsider :search {:query words}) (ops/invoke! host outsider :search {:query "Merger"})]]
                   (is (not (re-find (re-pattern (str words " figure|Merger (talks|numbers)|" hidden "|" home "|" memory)) (pr-str reply)))))
                 (is (not (re-find #"Merger" (pr-str (mcp/handle! (mcp/session host outsider)
                                                                  {:jsonrpc "2.0" :id 1 :method "tools/call"
                                                                   :params {:name "simmis_workspace" :arguments {:room hidden}}}))))))
               (testing "cannot let themselves in"
                 (is (= :denied (refused host outsider :add-member {:room hidden :person outsider})))
                 (is (refused host outsider :transfer {:room hidden :person outsider}))
                 (is (refused host outsider :transfer {:memory memory :person outsider})))))
           (testing "suspending the owner opens nothing"
             (do! host admin :set-status {:person sam :status "suspended"})
             (is (= :no-access (refused host admin :transfer {:room hidden :person admin})))
             (is (= :private (refused host admin :transfer {:room home :person admin})))
             (is (= :denied (:error (ops/invoke! host admin :workspace {:room hidden}))))
             (is (= {:error :denied} (ops/invoke! host sam :workspace {:room hidden}))))
           (testing "and restoring them brings back what was theirs"
             (do! host admin :set-status {:person sam :status "active"})
             (is (= [secret] (texts host sam hidden)))
             (is (:receipt saved))
             (is (= #{home hidden} (set (map :id (c/directory host sam))))))
           (testing "their private room cannot be shared even by them"
             (is (= :private (refused host sam :add-member {:room home :person kim}))))))))))

(deftest moving-an-instance
  ;; Datahike still recreates its disposable search cache at the old path.
  (c/with-directory
    (fn [elsewhere]
      (c/with-company
        (fn [{:keys [admin organization root open]}]
          (let [seen (atom nil)]
            (open (fn [host]
                    (let [home (c/home host admin) wiki (c/native host admin home)]
                      (do! host admin :post {:room home :text "Before the move"})
                      (do! host admin :save-file (assoc wiki :path "Plan.md" :basis (:revision (ops/invoke! host admin :files wiki)) :text "# Orchard"))
                      (reset! seen [home wiki]))))
            (doseq [f (.listFiles root)]
              (java.nio.file.Files/move (.toPath f) (.toPath (clojure.java.io/file elsewhere (.getName f)))
                                        (make-array java.nio.file.CopyOption 0)))
            (instance/with-instance elsewhere {:organization organization}
              (fn [host]
                (let [[home wiki] @seen]
                  (is (= ["Before the move"] (texts host admin home)))
                  (is (re-find #"Orchard" (get-in (ops/invoke! host admin :files (assoc wiki :path "Plan.md")) [:document :text])))
                  (is (re-find (re-pattern home) (pr-str (:groups (ops/invoke! host admin :search {:query "move"})))))
                  (is (re-find #"Plan\.md" (pr-str (:groups (ops/invoke! host admin :search {:query "orchard"}))))))))))))))

(defn- workspace [host actor room] (ops/invoke! host actor :workspace {:room room}))
(defn- finish! [host room]
  (when-let [worker (:worker @(get-in ((:lookup host) room) [:models :active]))]
    (is (not= :late (deref worker 60000 :late)))))
(defn- add-agent! [host actor room handle]
  (get-in (do! host actor :add-agent {:room room :basis (:agent-version (workspace host actor room))
                                      :name "Mira" :handle handle :persona "researcher" :policy "manual"})
          [:receipt :command]))
(defn- ask! [host actor room agent]
  (get-in (do! host actor :ask-model {:room room :agent agent :route "rehearsal" :text "Summarize the plan"})
          [:receipt :run]))

(deftest nothing-is-shared-before-someone-joined
  ;; Until then an admin can sign in as them.
  (c/with-company
    (fn [{:keys [admin open]}]
      (open
       (fn [host]
         (let [sam (c/add-person! host admin "Sam") project (c/room! host sam "Launch")
               pending (get-in (do! host admin :add-person {:name "Kim" :email "kim@example.invalid"}) [:receipt :id])
               offered #(set (map :id (get-in (ops/invoke! host sam :rooms {}) [:settings :people])))]
           (is (= :not-joined (refused host sam :add-member {:room project :person pending})))
           (is (= #{sam admin} (offered)))
           (organization/join! (:organization host)
                               (organization/digest (:invitation (do! host admin :invite {:person pending}))) "set")
           (is (= #{sam admin pending} (offered)))
           (is (:receipt (do! host sam :add-member {:room project :person pending})))
           (is (= :joined (refused host admin :invite {:person pending})))
           (testing "what a private room remembers cannot be lent either"
             (is (= :private (refused host sam :link-memory {:destination project :mode "attach"
                                                             :memory (:memory (c/native host sam (c/home host sam)))}))))))))))

(deftest a-handle-means-one-party
  (c/with-company
    (fn [{:keys [admin open]}]
      (open
       (fn [host]
         (let [sam (c/add-person! host admin "Sam") project (c/room! host sam "Launch")
               add {:room project :basis 0 :name "Mira" :handle "sam" :persona "researcher" :policy "mention"}]
           (is (= :conflict (refused host sam :add-agent add)))
           (do! host sam :add-agent (assoc add :handle "mira"))
           (let [mira (c/add-person! host admin "Mira")]
             (do! host sam :add-member {:room project :person mira})
             (testing "a person who comes later is the one mentioned"
               (do! host sam :post {:room project :text "Hello @mira"})
               (is (= ["Hello @mira"] (texts host mira project)))))
           (testing "someone called Var still gets their assistant"
             (let [var (c/add-person! host admin "Var")]
               (is (some #(= "@var" (:handle %)) (:agents (workspace host var (c/home host var)))))))))))))

(deftest work-ends-with-the-right-to-start-it
  (c/with-company
    (fn [{:keys [admin open]}]
      (open
       (fn [host]
         (let [sam (c/add-person! host admin "Sam") kim (c/add-person! host admin "Kim")]
           (doseq [[how change!] {"suspending" (fn [_] (do! host admin :set-status {:person sam :status "suspended"}))
                                  "handing over" #(do! host sam :transfer {:room % :person kim})}
                   :let [project (c/room! host sam how) agent (add-agent! host sam project "mira")
                         state (:state ((:lookup host) project))
                         started (promise) resume (promise)]]
             (testing how
               (with-redefs [turn/perform! (fn [_ _ stop?]
                                             (deliver started stop?)
                                             (deref resume 30000 nil)
                                             {:status :completed :answer "Too late"})]
                 (do! host sam :add-member {:room project :person kim})
                 (let [run (ask! host sam project agent) stop? (deref started 30000 (atom nil))]
                   (is (false? @stop?))
                   (do! host kim :post {:room project :text "Unrelated"})
                   (is (false? @stop?))
                   (change! project)
                   (is (true? @stop?))
                   (deliver resume true)
                   (finish! host project)
                   (is (not (get-in @state [:turns run :published?])))
                   (is (= ["Unrelated"] (texts host kim project))))))
             (when (= how "suspending") (do! host admin :set-status {:person sam :status "active"})))))))))

(deftest agents-stay-with-the-room
  (c/with-company
    (fn [{:keys [admin open]}]
      (open
       (fn [host]
         (let [sam (c/add-person! host admin "Sam") kim (c/add-person! host admin "Kim")
               project (c/room! host sam "Launch") agent (add-agent! host sam project "mira")
               note #(get-in (do! host kim :create-memory {:title %}) [:receipt :id])
               [notes plans] (map note ["Notes" "Plans"])
               link #(merge {:destination project :memory %1 :mode "attach"} %2)
               names #(set (map :title (:memories (c/entry host kim project))))]
           (do! host sam :add-member {:room project :person kim})
           (doseq [m [notes plans]] (do! host kim :link-memory (link m {:permission "propose"})))
           (ask! host sam project agent)
           (finish! host project)
           (testing "someone can always take back what they lent"
             (is (= :busy (refused host kim :link-memory (link notes {:permission "write"}))))
             (do! host kim :link-memory (link notes {:permission "read"}))
             (do! host kim :link-memory (link plans {:mode "detach"}))
             (is (= #{"Launch" "Notes"} (names)))
             (is (= #{notes (:memory (c/native host sam project))}
                    (set (map :id (:memories (ops/invoke! host sam :agent-memories {:room project :agent agent})))))))
           (testing "the agent still works in the workspace it has"
             (let [run (ask! host sam project agent)]
               (finish! host project)
               (is (= :completed (get-in @(:state ((:lookup host) project)) [:turns run :status])))))
           (testing "the next owner takes over the agents"
             (do! host sam :transfer {:room project :person kim})
             (do! host sam :remove-member {:room project :person sam})
             (is (= 2 (count (:memories (ops/invoke! host kim :agent-memories {:room project :agent agent})))))
             (let [run (ask! host kim project agent)]
               (finish! host project)
               (is (= :completed (get-in @(:state ((:lookup host) project)) [:turns run :status]))))
             (let [{:keys [position workspaces]} (:models (workspace host kim project))]
               (do! host kim :refresh-workspace {:room project :agent agent :basis position :workspace (workspaces agent)}))
             (do! host kim :link-memory (link plans {:permission "write"})))))))))

(deftest a-long-history-has-pages
  (c/with-company
    (fn [{:keys [admin open]}]
      (open
       (fn [host]
         (let [wiki (c/native host admin (c/home host admin))
               page #(ops/invoke! host admin :file-history (merge wiki %))]
           (dotimes [n 60]
             (do! host admin :save-file (assoc wiki :path "Plan.md" :text (str "Draft " n)
                                               :basis (:revision (ops/invoke! host admin :files wiki)))))
           (let [revisions (loop [args {} seen []]
                             (let [{:keys [history next error]} (page args) seen (into seen (map :revision) history)]
                               (is (nil? error))
                               (if (and next (< (count seen) 1000)) (recur {:page next} seen) seen)))]
             (is (<= 60 (count revisions)))
             (is (apply distinct? revisions)))))))))

(deftest running-out-of-money
  (c/with-company
    (fn [{:keys [admin open]}]
      (open
       (fn [host]
         (let [sam (c/add-person! host admin "Sam") kim (c/add-person! host admin "Kim")
               room (c/room! host sam "Acquisition")
               _ (do! host sam :add-member {:room room :person kim})
               agent (c/id)
               _ (do! host sam :add-agent {:command agent :room room :basis 0 :name "Mira" :handle "mira" :persona "researcher" :policy "manual"})
               ask {:room room :agent agent :route "rehearsal" :text "Compare two cohorts"}
               money #(get-in (ops/invoke! host % :rooms {}) [:settings :personal :credit])
               allow! #(do! host admin :set-allowance {:person sam :microdollars %})]
           (allow! 0)
           (testing "agents stop, everything else goes on"
             (is (= :no-credit (refused host sam :ask-model ask)))
             (do! host sam :post {:room room :text "We carry on by hand"})
             (is (= ["We carry on by hand"] (texts host kim room))))
           (testing "nobody helps themselves"
             (is (= :denied (refused host sam :set-allowance {:person sam :microdollars 1000000})))
             (is (= :denied (refused host sam :change-credit {:microdollars 1000000}))))
           (testing "with a new allowance they start again, at the owner's cost"
             (allow! 1000000)
             (is (= :denied (refused host kim :ask-model ask)))
             (do! host sam :ask-model ask)
             (finish! host room)
             (is (= [1000000 0] ((juxt :available :held) (money sam)))))
           (testing "the bill says how much, not where"
             (credit/hold! (:organization host) {:id (parse-uuid agent) :person (parse-uuid sam) :room (parse-uuid room) :most 250000})
             (credit/settle! (:organization host) (parse-uuid agent) 250000)
             (is (= [{:room room :title "Acquisition" :spent 250000}] (:rooms (money sam))))
             (let [{:keys [people credit]} (get-in (ops/invoke! host admin :rooms {}) [:settings :organization])]
               (is (= {:allowance 1000000 :used 250000 :own-limit? true} (:credit (some #(when (= sam (:id %)) %) people))))
               (is (not (re-find (re-pattern room) (pr-str people credit)))))
             (is (nil? (get-in (ops/invoke! host kim :rooms {}) [:settings :organization]))))))))))

(deftest new-rooms-start-with-the-default-model
  (c/with-company {:models ["claude-code-sonnet" "claude-code-haiku"]}
    (fn [{:keys [admin organization open]}]
      (let [route #(get-in (ops/invoke! %1 %2 :workspace {:room %3}) [:models :route])
            shown #(get-in (ops/invoke! %1 %2 :rooms {}) [:settings :room-model])
            default! #(do! %1 admin :set-default-model {:route %2})
            rooms (atom {})]
        (open
         (fn [host]
           (let [before (c/room! host admin "Before") sam (c/add-person! host admin "Sam")]
             (is (nil? (shown host sam)))
             (is (= :denied (refused host sam :set-default-model {:route "rehearsal"})))
             (is (= :invalid (refused host admin :set-default-model {:route "gpt-unknown"})))
             (default! host "rehearsal")
             (is (= "rehearsal" (shown host sam)) "people see it before they create a room")
             (testing "everyone sees what the default costs, admins what each model does"
               (let [listed #(set (keys (get-in (ops/invoke! host % :rooms {}) [:settings :catalog])))]
                 (default! host "claude-code-haiku")
                 (is (= [#{"claude-code-haiku"} #{"claude-code-sonnet" "claude-code-haiku"}] [(listed sam) (listed admin)]))
                 (default! host "rehearsal")
                 (is (= #{} (listed sam)))))
             (let [room (c/room! host sam "Orders") quiet (c/room! host sam "Quiet")
                   kim (c/add-person! host admin "Kim")]
               (is (= ["rehearsal" "rehearsal"] [(route host sam room) (route host kim (c/home host kim))]))
               (testing "rooms that exist keep their own"
                 (is (= [nil nil] [(route host admin before) (route host sam (c/home host sam))])))
               (testing "the assistant of a new person answers"
                 (let [desk (c/home host kim)
                       agent (first (filter #(= "@var" (:handle %)) (:agents (ops/invoke! host kim :workspace {:room desk}))))]
                   (is (= "rehearsal" (:route agent)))))
               (do! host sam :set-room-model {:room quiet :basis (get-in (ops/invoke! host sam :workspace {:room quiet}) [:models :version]) :route "off"})
               (reset! rooms {:sam sam :room room :quiet quiet :before before})))))
        (open
         (fn [host]
           (let [{:keys [sam room quiet before]} @rooms]
             (testing "a restart changes nobody's choice"
               (is (= ["rehearsal" nil nil] [(route host sam room) (route host sam quiet) (route host admin before)])))
             (default! host "off")
             (is (nil? (shown host sam)))
             (is (nil? (route host sam (c/room! host sam "Later"))))
             (testing "a default no longer offered leaves the room without a model"
               (d/transact organization [{:simmis.organization/key :self :simmis.organization/room-model "gone"}])
               (is (nil? (route host sam (c/room! host sam "Still opens"))))))))))))

(deftest opening-a-room-keeps-nobody-waiting
  (c/with-company
    (fn [{:keys [admin open]}]
      (open
       (fn [host]
         (let [entered (promise) resume (promise) command (c/id)
               slow (update host :open! (fn [open!] (fn [room] (deliver entered true) (deref resume 30000 nil) (open! room))))
               create #(ops/invoke! % admin :create-room {:command command :title "Launch"})
               reply (future (create slow))]
           (is (deref entered 30000 false))
           (is (= 1 (count (deref (future (c/directory host admin)) 10000 nil))) "not listed before it is open")
           (deliver resume true)
           (is (= command (get-in @reply [:receipt :id])))
           (is (= @reply (create host)))
           (is (= 2 (count (c/directory host admin))))))))))
