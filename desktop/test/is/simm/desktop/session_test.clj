(ns is.simm.desktop.session-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.layout :as layout]
            [is.simm.desktop.session :as session]))

(deftest draft-lifetime-follows-the-pane
  (let [pane (layout/pane :memory "studio")
        copy (assoc pane 2 1)
        cmd {:op :propose :command "first" :text "same"}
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
    (is (= (:enquiries state) (:enquiries (step state [:exchange pane copy]))))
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
    (is (= {:op :recover :room "team" :command "same"} (session/interrupted cmd)))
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
    (is (= [:intake] (layout/showing (layout/reconcile l []))))))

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

(deftest matching-text-in-a-new-draft-survives-old-ack
  (let [pane (layout/pane :memory "studio")
        cmd {:op :propose :text "same" :command "old"}
        q {:origin pane :waiting cmd :submitted-draft 1
           :drafts {pane {:text "same" :draft-id 2}}}]
    (is (= (:drafts q) (:drafts (session/finish-command q cmd {} false))))))

(deftest autosave-never-replays-a-pending-command
  (let [p (layout/pane :memory "team")
        editor {:draft {:path "p.md" :id 1 :text "B" :saved "A" :basis "v1" :auto? true}}
        q {:directory [{:id "team" :memories [{:native? true :id "team" :generation 1}]}]
           :actions ["simmis_save-file"] :editors {p editor}
           :browsers {(layout/route p) {:request {:room "team" :memory "team" :generation 1}
                                        :data {:head "v1" :document {:path "p.md"}}}}}
        save #(session/autosave-command {:enquiries % :layout (layout/step (layout/initial) [:open p])
                                         :status :online} p 1 "B")
        cmd (save q)
        pending (assoc q :waiting cmd :origin p :submitted-editor editor)
        edited (assoc-in pending [:editors p :draft :text] "A")
        result (session/finish-command edited cmd {:receipt {:revision "v2"}} false)]
    (is (= :save-file (:op cmd)))
    (is (true? (:inline (save (assoc-in q [:editors p :draft :region] {:start 0 :end 1})))))
    (is (nil? (save (assoc q :waiting {:op :post}))))
    (is (nil? (save (assoc-in q [:editors p :draft :id] 2))))
    (is (= ["A" "B" "v2"] ((juxt :text :saved :basis) (get-in result [:editors p :draft]))))))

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

(deftest block-selection-does-not-replace-the-page-or-reuse-another-form
  (let [pane (layout/attachment "owned" {:id "m" :generation 1})
        base {:path "note.md" :memory "m" :generation 1}
        state {:status :online :layout (layout/step (layout/initial) [:open pane])
               :enquiries {:editors {pane {:path "note.md" :block {:id "second"}}}
                           :browsers {(layout/route pane)
                                      {:request (assoc base :block-id "first")
                                       :data {:document {:text "same page"} :block-model {:record {:id "first"}}}}}}}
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
    (doseq [text ["@var summarize the meeting" "@VAR, hello" "/ask @var hi" "@var a\nb"]]
      (is (= agent (pick text))))
    (doseq [text ["hey" "ask @var" "@var " "@var hi @mira" "@var @mira hi" "@various hey" "@guide hi"]]
      (is (nil? (pick text))))
    (is (nil? (session/direct-assistant workspace {:text "@var hi"} "thread")))
    (is (nil? (session/direct-assistant workspace {:text "@var hi" :route "rehearsal"} nil)))
    (doseq [change [{:active false} {:policy "manual"} {:policy "mention"}]]
      (is (nil? (session/direct-assistant {:agents [(merge agent change)]} {:text "@var hi"} nil))))))

(deftest interrupted-adoption-checks-publication-not-just-execution
  (let [command {:op :adopt-draft :room "studio" :command "note"}
        check {:op :execution :room "studio" :command "note" :adoption true}]
    (is (= check (session/interrupted command)))
    (is (= check (session/interrupted check)))
    (is (= (dissoc check :adoption)
           (session/interrupted (assoc command :op :repl :draft true :text "private"))))))
