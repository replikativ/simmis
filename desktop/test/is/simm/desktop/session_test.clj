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
