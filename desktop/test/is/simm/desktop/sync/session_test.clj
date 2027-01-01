(ns is.simm.desktop.sync.session-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.sync.session :as session]))

(deftest a-selected-block-is-the-same-one-after-saving
  (let [section {:from 10 :to 20 :kind :List :groups ["a" "b"] :items [{:from 10 :to 14 :id "i"} {:from 15 :to 20}]}
        saved [{:from 0 :to 5 :groups []} (assoc section :from 30 :to 40 :items [{:from 30 :to 34 :id "i"} {:from 35 :to 40}])]
        chosen (assoc section :id "b" :basis "old" :destination "Other.md")
        follow #(session/follow-block % "new" saved)]
    (is (= {:from 30 :to 40 :id "b" :basis "new" :destination "Other.md"}
           (select-keys (follow chosen) [:from :to :id :basis :destination])))
    (is (= 30 (:item (follow (assoc chosen :item 10)))))
    (testing "a place without an identity has to be selected again"
      (doseq [block [(dissoc chosen :id) (assoc chosen :item 15) (assoc chosen :id "gone")]]
        (is (= block (follow block)))))
    (is (= chosen (session/follow-block chosen "old" saved)))
    (is (= chosen (session/follow-block chosen nil nil)))))

(deftest draft-lifetime-follows-the-pane
  (let [pane (layout/pane :memory "studio")
        copy (assoc pane 2 1)
        cmd {:op :post :command "first" :text "same"}
        draft {:text "same" :basis 7}
        state {:layout (reduce layout/step (layout/initial)
                               [[:open pane] [:duplicate pane] [:pin pane]])
               :enquiries {:drafts {pane draft copy {:text "other"} :parent "campaign"}
                           :waiting cmd :origin pane}}
        step #(session/change-layout %1 layout/step %2)
        closed (-> state (step [:pin pane]) (step [:close pane]))
        reopened (-> closed (step [:open pane]) (assoc-in [:enquiries :drafts pane] draft))
        ack #(session/finish-command (:enquiries %) cmd {} false)]
    (is (= state (step state [:close pane])))
    (is (= (:enquiries state) (:enquiries (step state [:move pane {:column 1}]))))
    (is (= {copy {:text "other"} :parent "campaign"} (:drafts (ack state))))
    (is (= "newer" (get-in (ack (assoc-in state [:enquiries :drafts pane :text] "newer"))
                             [:drafts pane :text])))
    (let [later (assoc (:enquiries reopened) :waiting (assoc cmd :command "second") :origin pane)]
      (is (= later (session/finish-command later cmd {} false))))
    (is (= cmd (get-in closed [:enquiries :waiting])))
    (is (= draft (get-in (ack reopened) [:drafts pane])))
    (let [withdrawn (session/change-layout state layout/reconcile [{:id "team"}])]
      (is (= {:parent "campaign"} (get-in withdrawn [:enquiries :drafts])))
      (is (nil? (get-in withdrawn [:enquiries :origin]))))))

(deftest visible-render-inputs-are-owned-by-pane
  (let [pane (layout/pane :memory "studio")
        layout (reduce layout/step (layout/initial) [[:open pane] [:duplicate pane]])
        s {:status :online :layout layout :enquiries {:loaded {"studio" {:page "Original"}}}}
        before (session/render-items nil s)
        after (session/render-items before (assoc-in s [:enquiries :drafts pane] {:text "Edited"}))]
    (is (not (identical? (first before) (first after))))
    (is (identical? (second before) (second after)))
    (is (identical? (last before) (last after)))
    (is (nil? (session/render-items after {})))
    (is (= 1 (count (session/render-items after (update s :layout layout/step [:join])))))))

(deftest drafts-and-reads-stay-with-their-origin
  (let [room (layout/pane :room "studio")
        copy (assoc room 2 1)
        cmd {:command "same" :text "OK" :reply "first" :op :post}
        later {:text "OK" :reply "second"}
        state {:layout (reduce layout/step (layout/initial) [[:open room] [:duplicate room]])
               :enquiries {:windows {room {:thread "first"}} :waiting cmd :origin room :drafts {room later}}}]
    (is (= later (get-in (session/finish-command (:enquiries state) cmd {} false) [:drafts room])))
    (is (= {(layout/route room) {:room "studio" :thread "first"}} (:windows (session/interests state))))
    (is (nil? (get-in (session/change-layout state layout/step [:close room]) [:enquiries :windows room])))
    (is (not= (layout/route room) (layout/route copy)))
    (is (= {:op :recover :command "same"} (session/interrupted cmd)))
    (is (= {:op :recover :command "same"} (session/interrupted {:op :create-room :command "same" :title "A"})))
    (is (= {:op :receipt :command "same"} (session/interrupted {:op :add-member :command "same" :room "team" :person "p"})))
    (is (= {:op :receipt :room "team" :command "same"} (session/interrupted {:op :set-call-default :command "same" :room "team"})))
    (is (= {:op :file-receipt :memory "m" :generation 2 :command "same"}
           (session/interrupted (assoc cmd :op :save-file :memory "m" :generation 2))))))

(deftest stale-file-response-is-never-editable
  (let [memory {:id "m" :generation 1}
        pane (layout/attachment "owned" memory)
        state {:status :online :layout (layout/step (layout/initial) [:open pane])
               :enquiries {:owned [memory] :browsers {(layout/route pane)
                                                      {:request {:memory "m" :generation 1 :path "Old.md"}
                                                       :data {:document {:text "old"}}}}}}
        displayed #(get-in (session/render-items nil %) [0 :data :files :document :text])]
    (is (nil? (displayed state)))
    (is (= "old" (displayed (assoc-in state [:enquiries :editors pane] {:path "Old.md"}))))
    (is (nil? (displayed (assoc-in state [:enquiries :editors pane] {:path "Old.md" :revision "elsewhere"}))))))

(deftest addressed-tabs-own-their-drafts-and-subscriptions
  (let [root (str (random-uuid))
        room (layout/pane :room "studio")
        thread (layout/address room {:thread root})
        doc (layout/address [:memory "owned" 0 "book" 1] {:path "a/b!c & d.md" :revision root})
        l (reduce layout/step (layout/initial) [[:open room] [:visit thread] [:alongside doc]])
        both (layout/step l [:visit thread])
        cmd {:op :post :text "hello" :reply root}
        q {:origin thread :waiting cmd :drafts {thread {:text "hello"} room {:text "hello"}}}]
    (doseq [k [thread doc]]
      (is (= k (layout/focused (layout/from-url (layout/initial) (layout/route k))))))
    (is (= [thread (assoc thread 2 1)] (layout/showing both)))
    (is (= both (layout/step both [:visit thread])))
    (is (= root (session/reply-to thread {})))
    (is (= "nested" (session/reply-to thread {:reply "nested"})))
    (is (= {room {:text "hello"}} (:drafts (session/finish-command q cmd {} false))))
    (is (= root (get-in (session/interests {:layout l :enquiries q}) [:windows (layout/route thread) :thread])))
    (is (= "a/b!c & d.md" (get-in (session/interests {:layout l :enquiries q}) [:browsers (layout/route doc) :path])))
    (is (= [:inbox] (layout/showing (layout/reconcile l []))))))

(deftest rail-scopes-search-and-expansion-to-authorized-paths
  (let [pane [:memory "owned" 0 "book" 2]
        q {:names {pane "Book"}}
        tree {:open? true :expanded #{"Clients"}}
        requests #(vals (session/rail-requests (session/change-tree q pane %)))]
    (is (= #{"/" "Clients"} (set (map :folder (requests tree)))))
    (is (= [{:memory "book" :generation 2 :search "Alice"}]
           (requests (assoc tree :search "Alice"))))
    (is (empty? (requests (assoc tree :open? false))))
    (is (empty? (session/rail-requests (assoc q :trees {pane tree} :names {}))))))

(deftest save-clears-only-submitted-draft
  (let [origin (layout/pane :memory "team")
        cmd {:op :save-file :path "New.md" :text "one"}
        apply-reply #(session/finish-command {:origin origin :waiting cmd :editors {origin {:draft {:text %}}}}
                                             cmd {} false)]
    (is (empty? (:editors (apply-reply "one"))))
    (is (= "two" (get-in (apply-reply "two") [:editors origin :draft :text])))))

(deftest adding-a-property-keeps-the-type-open
  (let [pane (layout/pane :memory "team")
        editor {:as-type "agreement" :addition "date"}
        after #(get-in (session/finish-command {:origin pane :waiting % :submitted-editor editor :editors {pane editor}}
                                               % {:receipt {:revision "r2"}} false)
                       [:editors pane])]
    (is (= editor (after {:op :extend-crm :kind "date"})))
    (let [form {:entity {:basis "r1" :roles ["tool"]}}
          type! #(get-in (session/finish-command {:origin pane :waiting % :submitted-editor form :editors {pane form}}
                                                 % {:receipt {:revision "r2"}} false) [:editors pane :entity])]
      (is (= {:basis "r2" :roles ["tool"]} (type! {:op :extend-crm :kind "type" :basis "r1"})))
      (is (= (:entity form) (type! {:op :extend-crm :kind "type" :basis "r0"}))))
    (is (nil? (after {:op :save-collection})))))

(deftest matching-text-in-a-new-draft-survives-old-ack
  (let [pane (layout/pane :memory "studio")
        cmd {:op :post :text "same" :command "old"}
        q {:origin pane :waiting cmd :submitted-draft 1
           :drafts {pane {:text "same" :draft-id 2}}}]
    (is (= (:drafts q) (:drafts (session/finish-command q cmd {} false))))))

(deftest typing-during-a-save-stays-unsaved
  (let [p (layout/pane :memory "team")
        cmd {:op :save-file :text "B" :command "one"}
        editor {:draft {:path "p.md" :id 1 :text "B" :saved "A" :basis "v1"}}
        q {:editors {p (assoc-in editor [:draft :text] "C")} :waiting cmd :origin p :submitted-editor editor}
        draft (get-in (session/finish-command q cmd {:receipt {:revision "v2"}} false) [:editors p :draft])]
    (is (= ["C" "B" "v2"] ((juxt :text :saved :basis) draft)))
    (is (session/changed? draft))))

(deftest closing-a-tab-knows-about-unsaved-text
  (let [unsaved? #(session/unsaved? {:editors {:pane %}} :pane)]
    (is (not (unsaved? nil)))
    (is (not (unsaved? {:draft {:text "a" :saved "a"}})))
    (is (unsaved? {:draft {:text "b" :saved "a"}}))
    (is (unsaved? {:draft {:text "" :new? true}}))
    (is (unsaved? {:entity {:values {}}}))))

(deftest a-note-is-edited-where-it-is-read
  (let [open (fn [draft text revision] (session/note-draft {:draft draft} (when text {:text text}) revision))
        inline {:id 1 :path "a.md" :text "1" :saved "1" :basis "r1" :inline? true :region {:start 0 :end 1}}
        source (dissoc inline :inline? :region)
        typed (assoc inline :text "2")
        saved (assoc typed :saved "2" :basis "r2" :was "1")]
    (is (nil? (open nil "1" "r1")))
    (testing "without changes it follows the note"
      (is (= "r9" (:basis (open inline "1" "r9"))))
      (is (nil? (open inline "3" "r9")))
      (is (= ["3" "3" "r9"] ((juxt :text :saved :basis) (open source "3" "r9"))))
      (is (not= (:id source) (:id (open source "3" "r9")))))
    (testing "changed text stays"
      (is (= (assoc typed :basis "r9") (open typed "1" "r9")))
      (is (= typed (open typed "3" "r9")))
      (is (session/moved? typed {:text "3"}))
      (is (not (session/moved? typed {:text "1"})))
      (is (= typed (open typed nil nil))))
    (testing "a block can only be selected on a page caught up with its save"
      (is (session/block-selection-ready? (open nil "1" "r1") "r1"))
      (is (not (session/block-selection-ready? (open saved "1" "r1") "r1")) "receipt first")
      (is (not (session/block-selection-ready? (open typed "2" "r2") "r2")) "page first")
      (is (session/block-selection-ready? (open saved "2" "r2") "r2"))
      (is (session/block-selection-ready? (open saved "2" "r3") "r3") "another file changed"))
    (testing "saving keeps the paragraph open"
      (is (= saved (open saved "1" "r1")))
      (is (= saved (open saved "2" "r2")))
      (is (not (session/moved? (assoc saved :text "4") {:text "1"})) "the reply may arrive before the note"))
    (is (nil? (open (assoc source :preview {:text "1"}) "1" "r1")))))

(deftest transcript-and-citations-match-the-request
  (let [room (layout/pane :room "studio")
        key (layout/route room)
        picker {:memory "notes" :generation 3 :folder "/"}
        state {:status :online :layout (layout/step (layout/initial) [:open room])
               :enquiries {:directory [{:id "studio" :memories [{:id "notes" :generation 3}]}]
                           :windows {room {:limit 100}}
                           :pages {key {:request {:room "studio" :limit 100} :data {:chat ["correct"]}}}
                           :editors {room {:picker picker}}
                           :browsers {key {:request (assoc picker :room "studio") :data {:revision "pinned"}}}}}
        data #(get-in (session/render-items nil %) [0 :data])]
    (is (= ["correct"] (:chat (:workspace (data state)))))
    (is (nil? (:workspace (data (assoc-in state [:enquiries :windows room :limit] 150)))))
    (is (= "pinned" (:revision (:files (data state)))))
    (is (nil? (:files (data (assoc-in state [:enquiries :directory 0 :memories 0 :generation] 4)))))
    (is (empty? (:browsers (session/interests (assoc-in state [:enquiries :directory] [])))))))

(deftest choosing-types-keeps-the-page
  (let [pane (layout/attachment "owned" {:id "m" :generation 1})
        base {:path "note.md" :memory "m" :generation 1}
        state {:status :online :layout (layout/step (layout/initial) [:open pane])
               :enquiries {:editors {pane {:path "note.md" :entity {:roles ["person"]}}}
                           :browsers {(layout/route pane)
                                      {:request base :data {:document {:text "same page"}}}}}}
        files #(get-in (session/render-items nil %) [0 :data :files])]
    (is (= {:document {:text "same page"} :refreshing? true} (files state)))
    (is (nil? (files (assoc-in state [:enquiries :editors pane :path] "other.md"))))
    (is (nil? (files (assoc-in state [:enquiries :editors pane :revision] "older"))))
    (is (= {:op :file-receipt :memory "m" :generation 1 :command "cmd"}
           (session/interrupted (assoc base :op :edit-block :command "cmd" :text "private"))))))

(deftest direct-assistant-is-explicit
  (let [agent {:active true :handle "@var" :policy "contextual"}
        workspace {:agents [agent]}
        pick #(session/direct-assistant workspace {:text %} nil)]
    (doseq [text ["@var summarize the meeting" "@VAR, hello" "/ask @var hi" "@var a\nb" "ask @var"
                  "hey @var, what is the weather?" "Is that right, @Var?" "@var hi (@var)"]]
      (is (= agent (pick text))))
    (doseq [text ["hey" "@var " "@var," "hey @var and @mira" "mail me@var please" "/help @var" "@var hi @mira" "@var @mira hi" "@various hey" "@guide hi"]]
      (is (nil? (pick text))))
    (let [shared (assoc workspace :members [{:handle "@sam" :active true}])
          ask #(session/direct-assistant shared {:text %} nil)]
      (is (= agent (ask "/ask @var Find 45 minutes with @sam next week")))
      (doseq [text ["@var find time with @sam" "/ask @sam ask @var" "/ask @var and @unknown"
                    "/ask @var @sam" "/ask @var and @sam and @mira"]]
        (is (nil? (ask text)))))
    (is (nil? (session/direct-assistant workspace {:text "@var hi"} "thread")))
    (is (nil? (session/direct-assistant workspace {:text "@var hi" :route "rehearsal"} nil)))
    (doseq [change [{:active false} {:policy "manual"} {:policy "mention"}]]
      (is (nil? (session/direct-assistant {:agents [(merge agent change)]} {:text "@var hi"} nil))))))

(deftest a-question-nobody-can-answer-says-why
  (let [agent {:active true :handle "@var" :policy "contextual"}
        ask {:id "q" :text "@var hello"}
        view (fn [agent chat & [runs]]
               (session/unanswered {:agents [agent] :chat chat :models {:routes ["rehearsal"] :runs runs}}))]
    (is (= {:id "q" :handle "@var" :reason :no-model} (view agent [ask {:id "later" :text "thanks"}])))
    (is (= "again" (:id (view agent [ask (assoc ask :id "again")]))) "only the newest question")
    (is (= :off (:reason (view (assoc agent :override "off") [ask]))))
    (is (= :unavailable (:reason (view (assoc agent :route "gone") [ask]))))
    (is (nil? (view (assoc agent :route "rehearsal") [ask])))
    (is (nil? (view agent [ask] [{:trigger "q"}])) "it was dispatched before the model went away")
    (is (nil? (view agent [ask {:id "a" :text "Hi" :reply "q" :assignment "var"}])) "somebody replied")
    (is (nil? (view agent [{:id "x" :text "hello all"}])))
    (is (nil? (view agent [])))
    (is (nil? (view agent [(assoc ask :assignment "bot")])) "agents do not wait for an answer")
    (is (nil? (session/unanswered {:agents [agent] :chat [ask]})) "a room without agents' models")))

(deftest the-owner-sees-who-could-not-ask
  (let [agent {:id "a" :active true :handle "@var" :policy "contextual" :ask "owner"}
        ask {:id "q" :author "Kim" :text "@var hello"}
        view (fn [chat & [change elsewhere]]
               (session/refused (merge {:agents [agent] :chat chat :manage-agents? true :models {:routes ["rehearsal"]}} change) elsewhere))]
    (is (= {:id "q" :author "Kim" :agent agent} (view [ask {:id "later" :text "thanks"}])))
    (is (= "again" (:id (view [ask (assoc ask :id "again")]))) "only the newest question")
    (is (nil? (view [ask] {:manage-agents? false})) "nobody else is told")
    (is (nil? (view [ask] {:agents [(assoc agent :ask "room")]})))
    (is (nil? (view [ask] {:models {:runs [{:trigger "q"}]}})))
    (is (nil? (view [(assoc ask :model-run {:run "old"})])) "it was answered, before the last Runs that are listed")
    (is (= "q" (:id (view [(assoc ask :reply "root")] {:thread "root"}))) "in a thread too")
    (testing "a group knows an assistant by its name"
      (let [named (assoc ask :text "Var, can you help @Kim?")]
        (is (nil? (view [named])))
        (is (= agent (:agent (view [named] {} {"q" "a"}))))
        (is (nil? (view [named] {:agents [(assoc agent :ask "room")]} {"q" "a"})))))
    (is (nil? (view [(assoc ask :text "Who knows?")] {:agents [(assoc agent :answers "decides")]})) "it was asked of nobody")
    (doseq [change [{:own-post? true} {:may {:edit true}} {:assignment "bot"} {:deleted true} {:reply "x"}]]
      (is (nil? (view [(merge ask change)]))))))

(deftest personal-routing-requires-one-contextual-assistant
  (let [agent {:handle "@var" :active true :policy "contextual"}
        pick (fn [agents draft]
               (session/direct-assistant {:agents agents :models {:personal? true}} draft nil))]
    (is (= agent (pick [agent] {:text "Are you there?"})))
    (is (nil? (pick [agent (assoc agent :handle "@mira")] {:text "Hello"})))
    (doseq [draft [{:text "/help"} {:text "Hi @someone"} {:text "See this" :citation "ref"}]]
      (is (nil? (pick [agent] draft))))))

(deftest a-thread-asks-as-its-room-does
  (let [mine {:models {:personal? true}} shared {:models {}} open {:id "p" :status :open}]
    (is (session/asks-in-thread? mine "And Toronto?" nil))
    (is (not (session/asks-in-thread? shared "And Toronto?" nil)) "people talk to each other there")
    (is (not (session/asks-in-thread? mine "Looks good" open)) "a comment is no request for a new version")
    (doseq [workspace [mine shared] proposal [nil open]]
      (is (session/asks-in-thread? workspace " /ask @var shorter" proposal)))))

(deftest an-answer-below-its-question-needs-no-reply-count
  (let [question {:id "q" :discussion {:replies 1}}
        answer {:id "a" :reply "q" :model-run {:run "r"}}]
    (is (session/only-answered? [question answer] question))
    (is (not (session/only-answered? [question (assoc answer :discussion-only? true)] question)))
    (is (not (session/only-answered? [question (dissoc answer :model-run)] question)) "a person replied")
    (is (not (session/only-answered? [question] question)) "the answer is on another page")
    (is (not (session/only-answered? [question answer] (assoc-in question [:discussion :replies] 2))))))

(deftest who-is-offered-to-add-an-assistant
  (let [room {:manage-agents? true :models {} :agents [{:handle "@guide" :active true :policy "addressed"}]}
        with #(update room :agents conj (merge {:handle "@var" :active true :policy "contextual"} %))]
    (is (session/lacks-assistant? room))
    (is (session/lacks-assistant? (with {:active false})))
    (is (not (session/lacks-assistant? (with {}))))
    (is (not (session/lacks-assistant? (assoc room :manage-agents? false))) "the owner decides, and pays")
    (is (not (session/lacks-assistant? (dissoc room :models))) "nothing could answer")))

(deftest an-interrupted-command-is-looked-up-and-not-repeated
  (let [sent {:room "studio" :command "1" :memory "team" :generation 2 :text "private"}
        ask #(session/interrupted (assoc sent :op %))]
    (is (= {:op :execution :room "studio" :command "1"} (ask :repl) (ask :evaluate)))
    (is (= {:op :file-receipt :room "studio" :command "1" :memory "team" :generation 2}
           (ask :save-file) (ask :run-action) (ask :post-entry)))
    (is (= {:op :recover :room "studio" :command "1"} (ask :post)))
    (is (= {:op :receipt :command "1"} (ask :transfer)))
    (is (= {:op :receipt :room "studio" :command "1"} (ask :ask-model)))
    (is (= [nil nil] (map ask [:decide-proposal :save-draft])) "the next look at the proposal shows what became of it")
    (doseq [op [:repl :save-file :post :transfer :ask-model] :let [lookup (ask op)]]
      (is (= lookup (session/interrupted lookup)) (name op)))))

(deftest an-open-proposal-is-read-again-when-its-row-changes
  (let [[memory id other] (repeatedly #(str (random-uuid)))
        pane (layout/proposal-tab memory id)
        row {:id id :memory memory :status :open :tip "a" :room "studio" :thread "t"}
        state {:status :online :layout (layout/step (layout/initial) [:open pane])
               :enquiries {:proposals [row {:id other :memory memory :status :rejected :room "studio" :thread "t"}]}}
        request #(get (session/proposal-requests %) pane)
        data #(:data (first (session/render-items nil %)))
        opened (assoc-in state [:enquiries :opened pane] {:request (request state) :data {:proposal row} :files {"A.md" :loading}})
        pushed (assoc-in opened [:enquiries :proposals 0 :tip] "b")]
    (is (= {:memory memory :proposal id :row row} (request state)))
    (is (nil? (request (assoc state :status :offline))))
    (is (nil? (request (assoc state :layout (layout/initial)))))
    (is (nil? (:proposal (data state))))
    (is (= {:proposal row} (:proposal (data opened))))
    (is (= {"A.md" :loading} (:files (data opened))))
    (is (not= (request opened) (request pushed)))
    (is (= {:proposal row} (:proposal (data pushed))) "the last one stays while the new one loads")
    (is (nil? (:proposal (data (assoc-in opened [:enquiries :editors pane :version] 1)))))
    (is (empty? (get-in (session/change-layout opened layout/step [:close pane]) [:enquiries :opened])))
    (is (= row (session/thread-proposal (:enquiries state) "studio" "t")))
    (is (nil? (session/thread-proposal (:enquiries state) "team" "t")))
    (is (nil? (session/thread-proposal (:enquiries state) "studio" nil)))
    (is (= [] (session/awaiting [row])))
    (is (= 1 (count (session/awaiting [(assoc row :decide? true)]))))
    (is (nil? (session/interrupted {:op :decide-proposal :memory memory :proposal id :command "c"})))))

(deftest messages-to-nobody-need-an-unambiguous-opt-in
  (let [agent (fn [answers & [more]] (merge {:active true :policy "contextual" :answers answers :handle "@mira"} more))
        route (fn [agents text & [workspace]]
                (session/direct-assistant (merge {:agents agents :manage-agents? true} workspace) {:text text} nil))
        aside #(assoc % :unaddressed? true)
        questions (agent "questions") decides (agent "decides")]
    (is (= (aside questions) (route [questions] "Any evidence?")))
    (is (nil? (route [questions] "FYI")))
    (is (= [(aside decides) (aside decides)] (map #(route [decides] %) ["Any evidence?" "FYI"])))
    (is (= decides (route [decides] "@mira any evidence?")) "a mention is a request")
    (doseq [a [(agent nil) (agent "mentions")]]
      (is (nil? (route [a] "Any evidence?"))))
    (is (nil? (route [decides] "What about @bob?")))
    (is (nil? (route [questions (agent "questions" {:handle "@bob"})] "Who knows?")))
    (is (= (aside decides) (route [questions decides] "FYI")) "the other one only takes questions")
    (testing "other people reach only an agent that the owner opened to them"
      (is (nil? (route [decides] "FYI" {:manage-agents? false})))
      (let [open (agent "decides" {:ask "room"})]
        (is (= (aside open) (route [open] "FYI" {:manage-agents? false})))))
    (testing "an agent that decides for itself owes no answer"
      (let [silent (fn [a] (session/unanswered {:agents [a] :manage-agents? true :models {:routes []} :chat [{:id "q" :text "Who knows?"}]}))]
        (is (= "q" (:id (silent questions))))
        (is (nil? (silent decides)))))))

(deftest shared-access-changes-retain-only-continuously-private-drafts
  (let [personal {:id "mine" :personal? true :memories [{:id "private" :generation 1}]}
        mine (layout/pane :room "mine")
        shared (layout/pane :room "team")
        q {:directory [personal {:id "team"}] :drafts {mine "mine" shared "shared" :parent "old"}
           :editors {shared {:draft "withdrawn"}}}]
    (is (= {:drafts {mine "mine"} :editors {}} (session/private-drafts q [personal])))
    (is (nil? (session/private-drafts q [(assoc-in personal [:memories 0 :generation] 2)])))
    (is (nil? (session/private-drafts q [])))))

(deftest settings-only-use-their-own-projection
  (let [directory [{:id "studio" :memories [{:id "studio" :native? true :generation 1}]}]
        state {:status :online
               :enquiries {:directory directory :loaded {"studio" {:chat ["room"]}}
                           :settings {:personal {:id "me" :name "Actor"} :people [{:id "peer"}]
                                      :organization {:people [{:id "peer" :email "peer@example.invalid"}]}
                                      :system {:template {:commit "pin"}}}}}
        open #(assoc state :layout (layout/step (layout/initial) [:open %]))
        data #(-> (session/render-items [] (open %)) first :data)
        memory (layout/settings-tab (layout/pane :memory "studio"))]
    (is (= {(layout/route memory) {:room "studio" :memory "studio" :generation 1 :git? true}}
           (:browsers (session/interests (open memory)))))
    (let [request (get-in (session/interests (open memory)) [:browsers (layout/route memory)])
          result {:request (assoc request :path "First.md") :data {:git {:status :review :detail {:path "First.md"}}}}
          page (-> (open memory)
                   (assoc-in [:enquiries :editors memory :git-path] "Second.md")
                   (assoc-in [:enquiries :browsers (layout/route memory)] result))
          projected #(-> (session/render-items [] %) first :data :git)]
      (is (= {:status :review :loading? true} (projected page)))
      (is (nil? (projected (assoc-in page [:enquiries :browsers (layout/route memory) :request :generation] 2))))
      (is (nil? (session/interrupted {:op :git-sync :mode "apply" :review "old" :command "old"}))))
    (is (= directory (:directory (data memory))))
    (is (not-any? (data memory) [:workspace :files :people :system]))
    (is (not-any? (data :settings) [:directory :system :people]))
    (is (= "Actor" (get-in (data :settings) [:personal :name])))
    (is (= [{:id "peer" :email "peer@example.invalid"}] (:people (data :organization))))
    (is (= [{:id "peer"}] (:people (data (layout/settings-tab (layout/pane :room "studio"))))))
    (is (nil? (:system (data :organization))))
    (is (nil? (:people (data :system))))))

(deftest history-is-visible-and-path-scoped
  (let [desk {:id "team" :memories [{:id "notes" :generation 3}]}
        state {:layout (layout/step (layout/initial) [:open :history])
               :enquiries {:directory [desk]}}
        request #(get (session/interests %) :activity)
        select #(assoc-in state [:enquiries :editors :history] %)]
    (is (= {:op :calendar-overview :rooms ["team"]} (request state)))
    (is (= {:op :calendar :room "team"} (request (select {:room "team"}))))
    (is (= {:op :calendar-overview :rooms []} (request (select {:rooms ["revoked"]}))))
    (is (nil? (request (assoc state :layout (layout/initial)))))
    (is (nil? (request (select {:source :runs}))))
    (is (nil? (request (select {:source :messages :room "revoked"}))))
    (is (nil? (request (select {:source :revisions :memory ["notes" 2]}))))
    (is (= {:op :file-history :room "team" :memory "notes" :generation 3}
           (request (select {:source :revisions :memory ["notes" 3]}))))))

(deftest revision-pages-cannot-override-the-selected-mount
  (let [q {:directory [{:id "team" :memories [{:id "a" :generation 2}]}]
           :editors {:history {:source :revisions :memory ["a" 2]
                               :cursor {:page "position" :memory "b" :generation 4}}}}]
    (is (= {:op :file-history :room "team" :memory "a" :generation 2 :page "position"}
           (:request (session/history-scope q))))
    (is (nil? (:request (session/history-scope (assoc-in q [:directory 0 :memories 0 :generation] 3)))))))

(deftest timeline-selection-is-local-and-mount-scoped
  (let [q {:directory [{:id "studio" :memories [{:id "notes" :native? true :generation 4}]}]}
        select #(assoc-in q [:editors :history] {:source :timeline :memory ["notes" %] :point "past"})
        request {:op :file-history :room "studio" :memory "notes" :generation 4}]
    (is (= (assoc request :op :calendar)
           (:request (session/history-scope (assoc-in q [:editors :history :room] "studio")))))
    (is (= request (:request (session/history-scope (select 4)))))
    (is (= "past" (:point (session/history-scope (select 4)))))
    (is (nil? (:request (session/history-scope (select 3)))))))

(deftest one-pinned-record-preview-per-room-pane
  (let [pane (layout/pane :room "studio")
        k (layout/route pane)
        request {:memory "notes" :generation 3 :compact true :path "Entities/contact.md" :revision "old"}
        state {:status :online :layout (layout/step (layout/initial) [:open pane])
               :enquiries {:directory [{:id "studio" :memories [{:id "notes" :generation 3}]}]
                           :editors {pane {:record-preview (assoc request :message "first")}}
                           :browsers {k {:request (assoc request :room "studio") :data {:revision "old"}}}}}
        data #(get-in (session/render-items nil %) [0 :data :files])]
    (is (= (assoc request :room "studio") (get-in (session/interests state) [:browsers k])))
    (is (= "old" (:revision (data state))))
    (is (nil? (data (assoc-in state [:enquiries :editors pane :record-preview :revision] "other"))))
    (is (nil? (data (assoc-in state [:enquiries :directory 0 :memories 0 :generation] 4))))
    (is (empty? (:browsers (session/interests (assoc-in state [:enquiries :directory] [])))))))

(deftest typing-is-local-to-the-visible-composer
  (let [room (layout/pane :room "studio")
        other (layout/pane :room "team")
        l (reduce layout/step (layout/initial) [[:open room] [:duplicate room]])
        [left right] (layout/showing l)
        state {:status :online :layout l
               :enquiries {:drafts {other {:text "hidden"} right {:text "sibling"}}}}
        edited (assoc-in state [:enquiries :drafts left] {:text "Hello"})
        items (session/render-items nil state)]
    (is (session/typing? state edited))
    (let [slots (session/composer-slots [nil nil nil] edited)]
      (is (= [left right nil] slots))
      (is (= slots (session/composer-slots slots (update edited :layout layout/step [:swap]))))
      (is (= [nil right nil] (session/composer-slots slots (update edited :layout layout/step [:close left]))))
      (is (= [nil nil nil] (session/composer-slots slots (assoc edited :status :offline)))))
    (is (every? true? (map identical? items (session/render-items items edited))))
    (is (= (session/interests state) (session/interests edited)))
    (doseq [changed [(assoc edited :status :offline)
                     (assoc-in edited [:enquiries :waiting] {:op :post})
                     (assoc-in edited [:enquiries :directory] [])
                     (assoc-in edited [:enquiries :drafts :parent] 1)
                     (assoc-in edited [:enquiries :drafts other] {:text "different"})
                     (assoc-in edited [:enquiries :drafts (layout/pane :memory "team")] {:text "Note"})]]
      (is (not (session/typing? state changed))))))

(deftest attention-follows-the-current-owner-view
  (let [summary (fn [mirrors]
                  (let [state {:layout (layout/initial) :status :online
                               :enquiries {:settings {:personal {:file-mirrors mirrors}}}}]
                    (get-in (session/render-items [] state) [0 :data :attention])))
        conflict {:sync-counts {:conflict 3} :label "private name" :address "owner@example.invalid"}]
    (is (nil? (summary [])))
    (is (nil? (summary [{:schedule {:failures 1}}])))
    (is (= {:target :settings :section :mirror-status
            :label "Check sync" :description "One private mirror needs attention."}
           (summary [conflict])))
    (is (= "Check sync · 2" (:label (summary [conflict {:schedule {:failures 2}}]))))
    (doseq [counts [:unavailable {:awaiting-upload 2} {:unverified 1}]]
      (is (= "Check sync" (:label (summary [{:sync-counts counts}])))))))

(deftest sidebar-only-observes-navigation-and-authorized-listings
  (let [pane [:memory "owned" 0 "book" 2]
        rail (session/rail-key pane "/")
        state {:status :online :actor "Reviewer"
               :enquiries {:names {pane "Book"} :trees {pane {:open? true}}
                           :browsers {rail {:data :listing} "document" {:data :body}}}}
        item (session/render-sidebar nil state)
        project #(session/render-sidebar item %)]
    (is (= {rail {:data :listing}} (get-in item [:enquiries :browsers])))
    (is (identical? item (project (assoc-in state [:enquiries :editors pane :draft :text] "typing"))))
    (is (identical? item (project (assoc-in state [:enquiries :browsers "document"] :new))))
    (is (not (identical? item (project (assoc-in state [:enquiries :browsers rail] :new)))))
    (is (not (identical? item (project (assoc state :filter "Book")))))
    (is (empty? (get-in (project (assoc-in state [:enquiries :names] {})) [:enquiries :browsers])))
    (is (nil? (project (assoc state :status :offline))))))

(deftest accounting-interests-require-a-current-book
  (let [directory [{:id "studio" :memories [{:id "company" :generation 2 :book "Business" :permission "read"}]}
                   {:id "team" :memories [{:id "company" :generation 3 :book "Business" :permission "write"}
                                          {:id "notes" :generation 1 :permission "write" :manage? true}]}]
        session {:directory directory :owned [{:id "own" :generation 1 :manage? true}]
                 :editors {:accounting {:memory "company" :view "ledger" :account "Assets:Bank" :unknown true}}}
        scope #(-> % session/book-scope :request)]
    (is (= {:room "team" :memory "company" :generation 3 :view "ledger" :account "Assets:Bank"} (scope session))
        "by the path that allows most")
    (is (= ["notes" "own"] (map :id (:without (session/book-scope session)))))
    (is (= {:memory "own" :generation 1 :view "statements"}
           (scope {:owned [{:id "own" :generation 1 :book "Mine"}]})))
    (is (nil? (scope (update session :directory (partial mapv #(update % :memories (partial mapv (fn [m] (dissoc m :book)))))))))
    (is (nil? (scope (assoc-in session [:editors :accounting :memory] "notes"))))
    (is (nil? (:accounting (session/interests {:layout (layout/initial) :enquiries session}))))
    (is (= (scope session) (:accounting (session/interests {:layout (layout/step (layout/initial) [:open :accounting])
                                                           :enquiries session}))))
    (is (= {:op :file-receipt :command "id" :memory "company" :generation 3}
           (session/interrupted {:op :post-entry :command "id" :memory "company" :generation 3 :note "Private"})))))

(deftest browsing-months-does-not-refresh-reports
  (let [q {:directory [{:id "team" :memories [{:id "company" :generation 1 :book "Book"}]}]}
        browsing (assoc-in q [:editors :accounting :picker] {:label "From" :month "2026-02"})]
    (is (= (:request (session/book-scope q)) (:request (session/book-scope browsing))))
    (is (= (:request (session/history-scope q))
           (:request (session/history-scope (assoc-in q [:editors :history :picker] {:month "2026-02"})))))))


(deftest uploading-from-chat-keeps-the-message-draft
  (let [pane (layout/pane :room "studio")
        cmd {:op :save-file :command "id" :room "studio" :memory "studio"
             :generation 2 :path "Plan.txt" :base64 "QQ==" :create-only true}
        picker {:picker {:memory "studio" :generation 2 :folder "/"}}
        q {:origin pane :waiting cmd :submitted-editor picker :editors {pane picker}
           :drafts {pane {:text "Discuss this"}}}
        finish #(session/finish-command q cmd % false)]
    (is (= {:op :file-receipt :command "id" :room "studio" :memory "studio" :generation 2}
           (session/interrupted cmd)))
    (is (= (:drafts q) (:drafts (finish {:receipt {:revision "saved"}}))))
    (is (nil? (get-in (finish {:receipt {:revision "saved"}}) [:editors pane])))
    (is (= picker (get-in (finish {:error :conflict}) [:editors pane])))
    (is (= :file-exists (:issue (finish {:error :conflict}))))))

(deftest a-moved-block-closes-beside-an-open-note
  (let [pane [:file "Method.md"]
        cmd {:op :edit-block :kind "move"}
        editor {:block {:id "b"} :draft {:id "n" :text "Note" :saved "Note"}}
        finish (fn [submitted now]
                 (get-in (session/finish-command {:origin pane :waiting cmd :submitted-editor submitted :editors {pane now}}
                                                 cmd {:receipt {:revision "r2"}} false)
                         [:editors pane]))
        typed (assoc-in editor [:draft :text] "Note, longer")]
    (is (nil? (finish editor editor)))
    (is (nil? (finish (dissoc editor :draft) (dissoc editor :draft))))
    (is (= typed (finish editor typed)) "text typed meanwhile stays")
    (is (= typed (finish typed typed)))))

(deftest offered-commands-follow-the-room
  (let [q {:actions ["simmis_post"] :manage-actions ["simmis_save-file" "simmis_set-agent"]
           :directory [{:id "mine" :manage-room? true}
                       {:id "theirs" :memories [{:id "shared" :generation 1 :permission "write"}
                                                {:id "read" :generation 1 :permission "read"}]}]}
        offered #(set (session/actions q %))]
    (is (= #{"simmis_post" "simmis_save-file" "simmis_set-agent"} (offered (layout/pane :room "mine"))))
    (is (= #{"simmis_post"} (offered (layout/pane :room "theirs"))))
    (is (= #{"simmis_post"} (offered [:memory "theirs" 0 "read" 1])))
    (is (= #{"simmis_post"} (offered :inbox)))
    (is (= #{"simmis_post" "simmis_save-file"} (offered [:memory "theirs" 0 "shared" 1])))))

(deftest the-sidebar-knows-what-a-new-room-starts-with
  (let [state {:status :online :enquiries {:directory [] :settings {:room-model "some-model"}}}]
    (is (= "some-model" (get-in (session/render-sidebar nil state) [:enquiries :room-model])))))

(deftest a-source-file-is-always-open-for-editing
  (let [open (fn [draft text revision]
               (session/code-draft {:path "a.clj" :draft draft} (when text {:text text}) revision))
        fresh (open nil "1" "r1")
        typed (assoc fresh :text "2")
        saved (assoc typed :saved "2" :basis "r2" :was "1")]
    (is (= ["1" "1" "r1" true] ((juxt :text :saved :basis :code?) fresh)))
    (is (not (session/changed? fresh)))
    (testing "an untouched file follows the Memory, in a new editor when the text differs"
      (is (= [(:id fresh) "r9"] ((juxt :id :basis) (open fresh "1" "r9"))))
      (is (= "3" (:text (open fresh "3" "r9"))))
      (is (not= (:id fresh) (:id (open fresh "3" "r9")))))
    (testing "changed text stays, and other files changing in the Memory do not matter"
      (is (= (assoc typed :basis "r9") (open typed "1" "r9")))
      (is (= typed (open typed "3" "r9")) "somebody changed this file"))
    (testing "saving keeps the editor, also before the new revision arrives"
      (is (= saved (open saved "1" "r1")))
      (is (= saved (open saved "2" "r2")))
      (is (= saved (open saved nil nil)))
      (is (= "3" (:text (open saved "3" "r3")))))
    (is (not= (:id fresh) (:id (session/code-draft {:path "a.clj" :discarded 1} {:text "1"} "r1")))
        "discarding resets the editor")))

(deftest pages-in-a-draft-read-and-write-in-it
  (let [id (str (random-uuid))
        notes [:memory "studio" 0 "notes" 2]
        mounts (fn [permission] [{:id "studio" :memories [{:id "notes" :generation 2 :permission permission}]}])
        q {:directory (mounts "write") :proposals [{:id id :memory "notes" :status :draft}]
           :actions ["simmis_run-action" "simmis_save-draft" "simmis_evaluate"]
           :manage-actions ["simmis_save-file" "simmis_arrange-files" "simmis_save-collection" "simmis_edit-git"]}
        only-propose (assoc q :directory (mounts "propose"))
        in-draft (layout/address notes {:path "A.md" :proposal id})
        named {:memory "notes" :generation 2 :room "studio"}]
    (is (= named (session/file-request (:directory q) notes)))
    (is (= (assoc named :proposal id) (session/file-request (:directory q) in-draft)))
    (is (= (assoc named :proposal "new") (session/file-request (:directory only-propose) notes))
        "whoever can only propose changes begins a draft")
    (is (= [false true true] [(session/drafting? q notes) (session/drafting? q in-draft) (session/drafting? only-propose notes)]))
    (testing "files can be changed as long as the draft can"
      (is (session/writable? q in-draft))
      (is (session/writable? only-propose notes))
      (is (session/writable? (assoc-in q [:proposals 0 :status] :open) in-draft))
      (is (not (session/writable? (assoc-in q [:proposals 0 :status] :accepted) in-draft)))
      (is (not (session/writable? (assoc q :proposals []) in-draft)))
      (is (not (session/writable? (assoc q :directory (mounts "read")) in-draft))))
    (testing "only changes of files are offered"
      (is (= #{"simmis_save-draft" "simmis_save-file" "simmis_arrange-files" "simmis_save-collection"} (set (session/actions q in-draft))
             (set (session/actions only-propose notes))))
      (is (= #{"simmis_save-draft"} (set (session/actions (assoc q :proposals []) in-draft)))))
    (testing "a save that began another draft leads to the page there"
      (let [other (str (random-uuid))
            saved {:revision "r" :proposal other}]
        (is (= (layout/address notes {:path "A.md" :proposal other})
               (session/drafted in-draft {:op :save-file :path "A.md"} saved)
               (session/drafted (layout/address notes {:path "A.md"}) {:op :save-draft :path "A.md"} saved)))
        (is (= (layout/address notes {:path "B.md" :proposal other}) (session/drafted notes {:op :save-file :path "B.md"} saved)))
        (is (= (layout/address notes {:proposal other}) (session/drafted notes {:op :arrange-files :kind "move"} saved)))
        (is (nil? (session/drafted in-draft {:op :save-file :path "A.md"} {:revision "r" :proposal id})))
        (is (nil? (session/drafted notes {:op :save-file :path "A.md"} {:revision "r"})))
        (is (nil? (session/drafted (layout/pane :room "studio") {:op :save-file :path "A.md"} saved)))))
    (testing "an action is taken back in the draft"
      (is (= {:label "Lent Drill in the draft"
              :command (assoc named :op :arrange-files :kind "undo" :revision "r" :basis "r" :proposal id)}
             (let [cmd (assoc named :op :run-action :command "1" :proposal id)]
               (:undo (session/finish-command {:waiting cmd} cmd {:receipt {:revision "r" :proposal id} :said "Lent Drill"} false))))))
    (testing "the last change of files is taken back in the draft"
      (let [undo #(get-in (session/finish-command {:waiting %} % {:receipt {:revision "r" :proposal id}} false) [:undo])
            cmd (assoc named :op :arrange-files :command "1" :proposal id :files [{:path "A.md" :destination "B.md"}])]
        (is (= (assoc named :op :arrange-files :kind "undo" :revision "r" :basis "r" :proposal id)
               (:command (undo (assoc cmd :kind "move")))))
        (is (= "Moved A.md to B.md in the draft" (:label (undo (assoc cmd :kind "move")))))
        (is (nil? (undo (assoc (dissoc cmd :files) :kind "keep"))))))))

(deftest saving-in-a-draft-keeps-what-was-typed-since
  (let [pane (layout/pane :room "studio")
        cmd {:op :save-draft :command "save"}
        submitted {:draft {:text "new" :saved "old"}}
        q {:editors {pane submitted} :waiting cmd :origin pane :submitted-editor submitted}
        saved {:receipt {:memory "m" :proposal "d" :title "Hours" :version 1}}
        after #(get-in (session/finish-command %1 cmd %2 false) [:editors pane])]
    (is (nil? (after q saved)))
    (is (= "more" (get-in (after (assoc-in q [:editors pane :draft :text] "more") saved) [:draft :text])))
    (is (= submitted (after q {:error :conflict})))
    (is (= :drafted (:issue (session/finish-command q cmd {:error :conflict} false))))))

(deftest a-draft-waits-for-nobody
  (let [draft {:id "d" :status :draft :decide? true :room "studio" :thread "t"}]
    (is (= [] (session/awaiting [draft])))
    (is (= draft (session/thread-proposal {:proposals [(assoc draft :id "old" :status :discarded) draft]} "studio" "t")))
    (is (= [true true false false] (map #(session/pending? {:status %}) [:draft :open :discarded :accepted])))))

(deftest proposals-that-can-be-checked
  (let [checkable? #(session/checkable? {:status %1 :changes (map (partial hash-map :path) %2)})]
    (is (checkable? :open ["Plan.md" "src/shop.cljc"]))
    (is (not (checkable? :open ["Plan.md" "shop.clj.txt" "shop.py"])))
    (is (not (checkable? :accepted ["src/shop.clj"])))
    (is (not (checkable? :open [])))))

(deftest helper-progress-is-distinct-from-tool-steps
  (let [tree {:children [{:status :completed :children [{:status :failed}]}
                         {:status :running} {:status :waiting}]}]
    (is (nil? (session/helper-summary nil)))
    (is (nil? (session/helper-summary {:children []})))
    (is (= "1 helper · 1 failed" (session/helper-summary {:children [{:status :failed}]})))
    (is (= "4 helpers · 1 failed · 1 waiting · 1 working · 1 finished" (session/helper-summary tree)))
    (is (= "Partial · 4 helpers · 1 failed · 1 waiting · 1 working · 1 finished"
           (session/helper-summary (assoc tree :limited? true))))))

(deftest steer-only-the-assignment-in-this-thread
  (let [r {:run "r" :mine? true :status :running :trigger "m" :agent "a"}
        target (fn [thread edit draft to]
                 (session/thread-steering {:thread thread :models {:runs [(merge r edit)]}} draft to))]
    (is (= r (target "m" {} {} nil)))
    (is (= "r" (:run (target "root" {:request-thread "root"} {} {:id "a"}))))
    (is (nil? (target "other" {} {} nil)))
    (is (nil? (target "m" {:request-thread "root"} {} nil)))
    (is (nil? (target "m" {:mine? false} {} nil)))
    (is (nil? (target "m" {:status :stopping} {} nil)))
    (is (nil? (target "m" {:context {:workflow {:path "Plan.clj"}}} {} nil)))
    (is (nil? (target "m" {} {:reply "friend"} nil)))
    (is (nil? (target "m" {} {} {:id "b"})))))

(deftest mail-is-only-requested-while-visible-and-connected
  (let [a {:id "one" :generation 1 :private? true :capabilities [:conversations]}
        b (assoc a :id "two")
        tab (layout/attachment "owned" a)
        other (layout/attachment "owned" b)
        state {:layout (reduce layout/step (layout/initial) [[:open tab] [:alongside other]])
               :status :online
               :enquiries {:owned [a b] :names {tab "Personal" other "Work"}
                           :editors {tab {:query "hello" :thread "pair" :revision "file"}}
                           :trees {tab {:open? true}}}}
        request {:conversations? true :memory "one" :generation 1 :query "hello" :thread "pair" :revision "file"}
        route (layout/route tab)
        state (assoc-in state [:enquiries :browsers route] {:request request :data {:rows ["private"]}})
        interests (session/interests state)
        rail (session/render-sidebar nil state)
        result #(-> (session/render-items [] %) first :data :result)]
    (is (not-any? #{:mail} (get-in rail [:enquiries :perspectives])))
    (is (empty? (get-in rail [:enquiries :browsers])))
    (is (empty? (:rail interests)))
    (is (empty? (:documents interests)))
    (is (empty? (:without (session/book-scope (:enquiries state)))))
    (is (= {route request (layout/route other) {:conversations? true :memory "two" :generation 1}}
           (:browsers interests)))
    (is (= {:rows ["private"]} (result state)))
    (let [choice {:room "sales" :message "a"}
          reviewing (-> state
                        (assoc-in [:enquiries :directory] [{:id "sales" :title "Sales" :manage-room? true :members [1]}
                                                           {:id "other" :title "Other" :manage-room? false}
                                                           {:id "private" :manage-room? true :personal? true}])
                        (assoc-in [:enquiries :editors tab :preview] choice))]
      (is (= (assoc request :preview choice) (get-in (session/interests reviewing) [:browsers route])))
      (is (= [{:id "sales" :title "Sales"}] (-> (session/render-items [] reviewing) first :data :destinations)))
      (is (nil? (result reviewing))))
    (is (nil? (result (assoc-in state [:enquiries :editors tab :query] "new"))))
    (is (empty? (:browsers (session/interests (assoc state :layout (layout/initial))))))
    (let [next-state (session/change-layout state layout/reconcile [] [(assoc a :generation 2) b] {})]
      (is (not-any? #{tab} (layout/tabs (:layout next-state))))
      (is (some #{other} (layout/tabs (:layout next-state))))
      (is (nil? (get-in next-state [:enquiries :editors tab]))))
    (doseq [resource [{:settings true} {:path "mail.md"}]]
      (let [file-tab (layout/address tab resource)
            attempt (layout/step (layout/initial) [:open file-tab])]
        (is (not-any? #{file-tab} (layout/tabs (layout/reconcile attempt [] [a]))))))))

(deftest a-score-names-the-draft-that-was-checked
  (is (nil? (session/measurement-summary nil)))
  (let [result {:phase :mismatch :output {:version 3} :score {:passed 1} :cases 2}]
    (is (= "Draft v3 · 1 of 2 matched" (session/measurement-summary result)))
    (is (= "Draft v3 · draft changed, score discarded"
           (session/measurement-summary (assoc result :phase :stale))))))

(deftest room-mail-is-transient-and-bound-to-the-visible-window
  (let [room (layout/pane :room "sales")
        key (layout/route room)
        window {:conversations true :selection {:memory "approved" :generation 3}}
        request (assoc window :room "sales")
        mail {:messages [{:text "Approved text"}]}
        state {:status :online :layout (layout/step (layout/initial) [:open room])
               :enquiries {:directory [{:id "sales"}] :windows {room window}
                           :pages {key {:request request :data {:conversations []}}}
                           :room-mail {key mail}}}
        visible #(get-in (session/render-items nil %) [0 :data :room-mail])]
    (is (= request (get-in (session/interests state) [:windows key])))
    (is (= mail (visible state)))
    (is (not (str/includes? (pr-str (session/interests state)) "Approved text")))
    (is (nil? (visible (assoc-in state [:enquiries :pages key :request :room] "other"))))
    (is (nil? (visible (assoc-in state [:enquiries :windows room :selection :generation] 4))))
    (is (nil? (visible (session/forget-sources state))))
    (is (nil? (visible (-> state (session/change-window room {}) (session/change-window room window)))))
    (is (not (str/includes?
              (pr-str (session/change-layout state layout/step [:open (layout/pane :room "other")]))
              "Approved text")))))

(deftest external-group-stays-with-the-open-room
  (let [room (layout/pane :room "founders")
        group {:room "founders" :messages [{:text "Group text"}]}
        state {:status :online :layout (layout/step (layout/initial) [:open room])
               :enquiries {:directory [{:id "founders"}] :external {"founders" group}}}
        visible #(get-in (session/render-items nil %) [0 :data :external])]
    (is (= group (visible state)))
    (is (nil? (get-in (session/change-layout state layout/step [:open (layout/settings-tab room)])
                      [:enquiries :external])))
    (let [other (layout/pane :room "other")
          slack {:room "other" :messages [{:text "Channel text"}]}
          both (-> state
                   (session/change-layout layout/step [:alongside other])
                   (update-in [:enquiries :directory] conj {:id "other"})
                   (assoc-in [:enquiries :external "other"] slack))]
      (let [state (-> both
                      (assoc-in [:enquiries :external "founders" :managed?] true)
                      (assoc-in [:enquiries :external "other" :managed?] true)
                      (assoc-in [:enquiries :editors room :source-history] {:page 3})
                      (assoc-in [:enquiries :editors other :source-history] {:query "meeting"}))]
        (is (= {"founders" {:page 3} "other" {:query "meeting"}} (:conversations (session/interests state)))))
      (is (= #{group slack} (set (keep #(get-in % [:data :external]) (session/render-items nil both)))))
      (is (= {"founders" group}
             (get-in (session/change-layout both layout/step [:close other]) [:enquiries :external]))))
    (is (nil? (visible (assoc-in state [:enquiries :external "founders" :room] "other"))))
    (is (not (str/includes? (pr-str (session/interests state)) "Group text")))
    (is (nil? (visible (session/forget-sources state))))
    (is (nil? (get-in (session/change-layout state layout/step [:open (layout/pane :room "other")])
                      [:enquiries :external])))))

(deftest simulation-progress-and-checks-have-distinct-outcomes
  (let [summary #(session/measurement-summary (merge {:output {:version 2} :cases 3
                                                     :batch {:repetitions 4}} %))]
    (is (= "Draft v2 · 2 of 4 seeds checked" (summary {:phase :sampling :job {:done 2}})))
    (is (= "Draft v2 · draft or experiment changed, score discarded" (summary {:phase :stale})))
    (is (= "Draft v2 · replay mismatch, no score" (summary {:phase :batch-stopped :job {:mismatch {}}})))
    (is (= "Draft v2 · 4 seeds replayed · 2 of 3 matched"
           (summary {:phase :mismatch :score {:passed 2} :job {:repeatable? true :done 4}})))))

(deftest a-workflow-can-launch-only-from-its-reviewed-file
  (let [p {:manage-agents? true :status :draft :tip "v1" :shown {:oid "v1"} :room "r" :id "d"}
        workflow {:path "Team.clj" :source-id "bytes" :output "Result.txt" :timeout-ms 5000}
        request {:workflow workflow :room "r" :review "d" :max-microdollars 10000 :text "Work"}
        preview {:command "once" :request request
                 :reply {:context {:workflow workflow :digest "pin" :review-basis {:tip "v1" :status :draft}}}}
        launch #(session/workflow-command % "Team.clj" "bytes" preview)
        cmd (launch p)
        state {:editors {:file {:program preview}} :origin :file :waiting cmd}]
    (is (= (assoc request :op :ask-model :context-digest "pin" :command "once") cmd))
    (is (nil? (session/workflow-command p "Other.clj" "bytes" preview)))
    (is (nil? (session/workflow-command p "Team.clj" "changed" preview)))
    (is (nil? (session/workflow-command p "Team.clj" "bytes"
                                        (assoc-in preview [:request :workflow :batch] {:seed 2}))))
    (doseq [edit [{:manage-agents? false} {:id "other"} {:room "other"} {:status :open}
                  {:tip "v2"} {:shown {:oid "old"}}]]
      (is (nil? (launch (merge p edit)))))
    (is (= {:run "run"} (get-in (session/finish-command state cmd {:receipt {:run "run"}} false)
                                 [:editors :file :program])))
    (is (= preview (get-in (session/finish-command state cmd {:error :unavailable} true)
                           [:editors :file :program])))))

(deftest resync-forgets-only-the-external-part-of-a-timeline
  (let [local {:enquiries {:activity {:data {:journal ["local"]}}}}
        shown (assoc-in local [:enquiries :activity :data :schedule] {:events [{:title "Planning"}]})]
    (is (= local (session/forget-sources shown)))
    (is (= local (session/forget-sources local)))))

(deftest private-file-previews-leave-with-settings
  (is (= 300000 (session/mirror-timeout-ms {:page "folder"})))
  (is (= 60000 (session/mirror-timeout-ms {:head "revision" :text "confidential"})))
  (let [state {:enquiries {:mirror-reply {:view-id :current :files []}}}
        filtered (session/filter-mirror state :current "confidential")]
    (is (= "confidential" (get-in filtered [:enquiries :mirror-reply :query])))
    (is (= filtered (session/filter-mirror filtered :previous "stale")))
    (is (= filtered (session/expire-mirror filtered :mirror-reply :previous)))
    (is (= {:enquiries {}} (session/expire-mirror filtered :mirror-reply :current)))
    (is (= {:enquiries {}} (session/forget-sources filtered))))
  (doseq [reply [{:pending true} {:page "folder"} {:text "confidential"}]]
    (let [shown {:layout (layout/step (layout/initial) [:open :settings])
                 :enquiries {:mirror-reply reply}}
          step #(session/change-layout %1 layout/step %2)
          again #(get-in (step % [:open :settings]) [:enquiries :mirror-reply])]
      (is (= reply (again shown)))
      (is (nil? (again (session/forget-sources shown))))
      (is (nil? (again (step shown [:open :feed]))))
      (is (nil? (again (step shown [:close :settings])))))))

(deftest shared-file-previews-leave-with-the-room
  (let [settings (layout/settings-tab (layout/pane :room "sales"))
        other (layout/settings-tab (layout/pane :room "legal"))
        preview {:room "sales" :shared-view "id" :text "private"}
        shown {:layout (layout/step (layout/initial) [:open settings])
               :enquiries {:room-mirror-reply preview}}
        after #(get-in (session/change-layout %1 layout/step [:open %2]) [:enquiries :room-mirror-reply])]
    (is (= preview (after shown settings)))
    (is (nil? (after shown other)))
    (is (nil? (after shown :settings)))
    (is (nil? (after (session/forget-sources shown) settings)))))

(deftest calendar-copy-replies-follow-other-tabs
  (let [old {:outcome :rejected :address "old@example.invalid" :guests 4}]
    (doseq [outcome [:created :unknown :locked]]
      (let [current {:outcome outcome :address "new@example.invalid" :guests 1}]
        (is (= current (session/calendar-copy-status current {:outcome :rejected})))
        (is (= current (session/calendar-copy-status current {:error :denied})))
        (is (= {:outcome outcome} (session/calendar-copy-status old {:outcome outcome})))))
    (is (= {:pending true} (session/calendar-copy-status old {:pending true})))
    (is (= old (session/calendar-copy-status old nil)))))
