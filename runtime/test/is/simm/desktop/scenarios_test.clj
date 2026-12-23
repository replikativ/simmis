(ns is.simm.desktop.scenarios-test
  "What people do with an instance, from its first admin on."
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.company :as c :refer [do! refused]]
            [is.simm.desktop.contract :as contract]
            [is.simm.desktop.mcp :as mcp]
            [is.simm.desktop.instance :as instance]
            [is.simm.desktop.operations :as ops]))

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
                                                   (= type "string") "x" (= type "integer") (or minimum 0) :else true))]]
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
