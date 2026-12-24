(ns is.simm.desktop.archive-test
  "Proposals from before they were branches."
  (:require [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [hasch.core :as hasch]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.operations :as ops]
            [is.simm.rooms.journal :as journal]))

(defn- old
  "One as the journal kept it."
  [author conn notes & [more]]
  (merge {:id (c/id) :author author :access {:id c/memory :rights #{:read :propose}} :notes notes
          :cut {:basis (files/head conn) :run (c/id) :digest (hasch/uuid notes)
                :changes (into {} (map (fn [{:keys [path before]}] [path (if before :edit :add)])) notes)}}
         more))

(defn- keep! [host {:keys [id author] :as submission}]
  (journal/record! host #'ops/fold {:op :propose-file :actor author :command id :submission submission}))

(defn- reject!
  "What the Memory kept of a rejection."
  [conn actor {:keys [id cut]}]
  (d/transact conn [{:file-save/id (parse-uuid id) :file-save/actor actor :file-save/digest (hasch/uuid [actor :rejected id cut])
                     :file-save/adoption (pr-str {:decision :rejected :cut cut})}]))

(deftest old-proposals-become-branches
  (c/with-rooms {:owner-name "Ada"}
    (fn [{:keys [owner open]}]
      (let [saved (atom nil)
            read-all (fn [host] (into {} (map (juxt :id #(c/proposal host owner (:id %)))) (c/proposals host owner)))
            stable (fn [found] (update-vals found #(dissoc % :main)))]
        (open
         (fn [host]
           (let [conn ((:file-conn host) c/memory)
                 save! #(files/save! conn owner {:command (c/id) :basis (files/head conn) :path "Plan.md" :text %})
                 _ (save! "# Plan\n")
                 first-version (old owner conn [{:path "Plan.md" :before "# Plan\n" :after "# Plan\n\nOne\n"}
                                                {:path "Extra.md" :before nil :after "Extra\n"}])
                 second-version (old owner conn [{:path "Plan.md" :before "# Plan\n" :after "# Plan\n\nTwo\n"}]
                                     {:proposal (:id first-version) :previous (:id first-version)})
                 on-top (old owner conn [{:path "More.md" :before nil :after "More\n"}] {:parent-review (:id second-version)})
                 rejected (old owner conn [{:path "Bad.md" :before nil :after "Bad\n"}])]
             (run! #(keep! host %) [first-version second-version on-top rejected])
             (reject! conn owner rejected)
             (save! "# Plan\n\nMeanwhile\n")
             (reset! saved (mapv :id [first-version on-top rejected])))))
        (open
         (fn [host]
           (let [[a b c] @saved
                 found (read-all host)
                 text (fn [id path] (some #(when (= path (:path %)) (:after %)) (get-in found [id :changes])))]
             (is (= #{a b c} (set (keys found))))
             (is (= [2 :open "Edit Plan.md" "Ada" :conflict]
                    ((juxt :version :status :title :author-name (comp :state :merge)) (found a))))
             (is (= "# Plan\n\nTwo\n" (text a "Plan.md")))
             (is (nil? (text a "Extra.md")) "the later version no longer had it")
             (is (= [a "More\n"] [(:parent (found b)) (text b "More.md")]))
             (is (= [:rejected "Ada" "Bad\n"] [(:status (found c)) (:decided-name (found c)) (text c "Bad.md")]))
             (is (= :decided (:error (c/decide! host owner (found c) "accepted"))))
             (is (= 1 (get-in (ops/invoke! host owner :read-proposal {:memory c/memory :proposal a :version 1})
                              [:proposal :shown :number])))
             (reset! saved (stable found)))))
        (testing "once"
          (open
           (fn [host]
             (is (= @saved (stable (read-all host))))
             (is (:receipt (c/decide! host owner (@saved (some (fn [[id p]] (when (= "Edit Plan.md" (:title p)) id)) @saved)) "rejected"))))))))))
