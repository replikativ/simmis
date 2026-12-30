(ns is.simm.desktop.save-test
  "Hold a real save between preparation and publication. No timing assumptions
   about which thread will reach the store first."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.search-index :as search]))

(defn- during-save [save! meanwhile!]
  (let [original files/plan-text prepared (promise) resume (promise)]
    (with-redefs [files/plan-text (fn [& args]
                                    (let [result (apply original args)]
                                      (when-not (realized? prepared)
                                        (deliver prepared true)
                                        (assert (deref resume 30000 false)))
                                      result))]
      (let [job (future (save!))]
        (try
          (assert (deref prepared 15000 false) "Save did not prepare")
          (let [other (future (meanwhile!))]
            (is (not= ::blocked (deref other 10000 ::blocked)) "Must finish before the save is released")
            (deliver resume true)
            [@job @other])
          (finally (deliver resume true) @job))))))

(deftest publishing-a-save
  (c/with-rooms {:rooms [c/room c/other-room]}
    (fn [{:keys [owner open]}]
      (let [path {:room c/room :memory c/memory :generation 1}
            first-edit (assoc path :command (c/id) :basis "empty" :path "Notes.md" :text "pearwood")
            receipt (atom nil)]
        (open
         (fn [host]
           (let [invoke (partial ops/invoke! host owner)
                 save! (partial invoke :save-file)
                 live ((:file-conn host) c/memory)
                 found #(mapv :path (:files (search/find-files @live ["pearwood"])))
                 before (d/commit-id @live)]
             (testing "capacity and an interrupted publication"
               (let [pool (java.util.concurrent.Semaphore. 1)
                     submit #(ops/invoke! (assoc host :uploads pool) owner :save-file first-edit)]
                 (is (= {:error :busy} (ops/with-file-slot {:uploads pool} submit)))
                 (with-redefs [files/plan-text
                               (fn [& _] (throw (ex-info "Fail before staging" {:reason :unavailable})))]
                   (is (= :unavailable (:error (submit)))))
                 (is (= 1 (.availablePermits pool)))
                 (is (= before (d/commit-id @live)))
                 (is (not (files/receipt live owner (:command first-edit))))))
             (testing "chat in another room and readers of this Memory keep going"
               (let [[result] (during-save
                                #(save! first-edit)
                                (fn []
                                  (is (:receipt (invoke :post {:room c/other-room :command (c/id) :text "Hello"})))
                                  (is (:chat (invoke :workspace {:room c/other-room})))
                                  (is (= before (d/commit-id @live)))
                                  (is (= "empty" (:revision (invoke :files path))))
                                  (is (not (files/receipt live owner (:command first-edit))))
                                  (is (empty? (found)))))]
                 (is (:receipt result))
                 (reset! receipt result)
                 (is (= ["Notes.md"] (found)))
                 (is (= (files/head live) (get-in result [:receipt :revision])))))
             (testing "a competing publication wins once, even if two requests share an id"
               (let [edit (assoc first-edit :command (c/id) :text "second" :basis (files/head live))
                     [a b] (during-save #(save! edit) #(save! edit))]
                 (is (:receipt b))
                 (is (= a b))
                 (is (= :conflict (:error (save! (assoc edit :text "different")))))
                 (is (= :conflict (:error (save! (assoc edit :inline true)))))
                 (is (= (files/head live) (get-in b [:receipt :revision])))))
             (testing "the same Memory can change through another path"
               (let [edit (assoc first-edit :command (c/id) :basis (files/head live))
                     other (-> edit (dissoc :room) (assoc :command (c/id) :text "winner"))
                     [a b] (during-save #(save! edit) #(save! other))]
                 (is (:receipt b))
                 (is (= :stale (:error a)))
                 (is (not (files/receipt live owner (:command edit))))
                 (is (= "winner" (files/source live "Notes.md" (files/head live))))))
             (testing "another receipt advances Datahike even when the file revision stays put"
               (let [head (files/head live)
                     edit (assoc first-edit :command (c/id) :basis head)
                     same (assoc edit :command (c/id) :text "winner")
                     [a b] (during-save #(save! edit) #(save! same))]
                 (is (= head (get-in b [:receipt :revision])))
                 (is (= :stale (:error a)))
                 (is (files/receipt live owner (:command same)))
                 (is (not (files/receipt live owner (:command edit))))))
             (testing "hiding a folder cannot record an unpublished name"
               (let [seed (assoc first-edit :text "folder only" :path "Folder/Seed.md" :basis (files/head live) :command (c/id))
                     _ (is (:receipt (save! seed)))
                     edit (assoc seed :basis (files/head live) :command (c/id) :path "Folder/Pending.md")
                     [result hide] (during-save #(save! edit)
                                                #(invoke :arrange-files (assoc path :command (c/id) :basis (:basis edit)
                                                                               :kind "hide" :files [{:path "Folder"}])))]
                 (is (:receipt hide))
                 (is (= :stale (:error result)))
                 (is (= ["Folder/Seed.md"] (mapv :path (hidden/listing live))))))
             (testing "a later publication cannot change the result for an earlier time"
               (let [edit (assoc first-edit :basis (files/head live) :command (c/id) :path "Later.md")
                     [result at] (during-save #(save! edit)
                                               (fn []
                                                 (let [t (System/currentTimeMillis)]
                                                   (Thread/sleep 2)
                                                   t)))]
                 (is (:receipt result))
                 (is (= (:basis edit) (:revision (files/publication live {:as-of at}))))))
             (testing "a replaced attachment does not revive the waiting save"
               (let [attach {:destination c/other-room :memory c/memory :permission "write" :mode "attach"}
                     _ (c/do! host owner :link-memory attach)
                     generation (some #(when (= c/memory (:id %)) (:generation %))
                                      (:memories (c/entry host owner c/other-room)))
                     edit (assoc first-edit :command (c/id) :basis (files/head live) :room c/other-room :generation generation)
                     [result] (during-save #(save! edit) #(c/do! host owner :link-memory attach))]
                 (is (= :stale (:error result)))
                 (is (= (:basis edit) (files/head live)))
                 (is (not (files/receipt live owner (:command edit)))))))))
        (open (fn [host]
                (is (= @receipt (ops/invoke! host owner :save-file first-edit)))
                (is (= "winner" (get-in (ops/invoke! host owner :files (assoc path :path "Notes.md")) [:document :text])))))))))
