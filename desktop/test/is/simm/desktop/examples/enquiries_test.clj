(ns is.simm.desktop.examples.enquiries-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.examples.enquiries :as q]))

(def row {:case "A" :revision "r1" :fields {:name "Alex"} :status :review})
(def original (q/project {} {:position 1 :cases [row]}))
(def updated {:position 2 :cases [(assoc row :revision "r2" :fields {:name "Morgan"})]})

(deftest revisions-never-move-backwards
  (let [newer (q/project original updated)]
    (is (= newer (q/project newer {:position 1 :cases [row]})))
    (is (= {:name "Morgan"} (:draft newer)))
    (is (= "r2" (:revision (q/command newer :approved (q/basis newer) "c"))))))

(deftest a-draft-does-not-silently-rebase
  (let [draft (assoc-in original [:draft :name] "Casey")
        conflict (q/project draft updated)]
    (is (q/stale? conflict))
    (is (= "Casey" (get-in conflict [:draft :name])))
    (is (nil? (q/command conflict :assess (q/basis conflict) "c")))
    (is (nil? (q/command conflict :approved (q/basis conflict) "d")))
    (is (not (q/stale? (q/edit conflict (q/selected conflict)))))))

(deftest lost-acknowledgement-reuses-the-whole-command
  (doseq [[state action] [[original :approved] [(assoc-in original [:draft :name] "Casey") :assess]]]
    (let [sent (q/command state action (q/basis state) "admission")
          started (assoc state :pending sent :sending? true)
          uncertain (q/complete started sent {:error :unavailable})
          advanced (q/project uncertain updated)]
      (is (some? sent))
      (is (= uncertain (q/complete uncertain {:op :other} updated)))
      (is (= sent (q/command advanced :retry (q/basis advanced) "another-id")))
      (is (nil? (q/command advanced :assess (q/basis advanced) "another-id")))
      (is (nil? (:pending (q/complete advanced sent updated))))
      (is (= "Morgan" (get-in (q/complete advanced sent updated) [:draft :name]))))))

(deftest a-new-enquiry-survives-a-background-update
  (let [draft (assoc (q/edit original nil) :draft {:name "New"})
        fresh (q/project draft updated)]
    (is (= {:op :assess :fields {:name "New"} :event "e"} (q/command fresh :assess (q/basis fresh) "e")))
    (is (nil? (q/selected fresh)))))

(deftest a-rendered-decision-cannot-approve-a-later-revision
  (let [newer (q/project original updated)]
    (is (nil? (q/command newer :approved (q/basis original) "click")))
    (is (nil? (q/command newer :rejected (q/basis original) "click")))))

(deftest recovery-shows-the-interrupted-command-target
  (let [cmd (q/command original :approved (q/basis original) "cmd")
        restored (q/project {:pending cmd} {:position 3 :cases [(assoc row :case "B") row]})]
    (is (= "A" (:case (q/selected restored))))
    (is (= cmd (q/command restored :retry nil "irrelevant")))))

(deftest incremental-rows-move-to-the-front-without-dropping-untouched-cases
  (let [other (assoc row :case "B")
        state (q/project {} {:position 3 :cases [other row]})
        next (q/project state (assoc updated :after 3 :position 4))]
    (is (= ["A" "B"] (mapv :case (:cases next))))
    (is (= other (q/selected next)))
    (is (= next (q/project next {:position 3 :after 1 :cases [row]})))
    (is (= next (q/project next {:position 6 :after 5 :cases [row]})))))

(deftest a-late-acknowledgement-cannot-reopen-a-stopped-service
  (let [pending (assoc row :status :pending)
        state (q/project {} {:position 2 :cases [pending]})
        paused (q/project state {:position 2 :cases [(assoc pending :paused? true)]})]
    (is (:paused? (q/selected (q/project paused {:position 2 :cases [pending]}))))))

(deftest uncertain-new-enquiry-can-be-corrected-after-definitive-refusal
  (let [cmd {:op :assess :event "new" :fields {:name "New"}}
        restored (q/project {:pending cmd} {:position 0 :cases []})
        refused (q/complete restored cmd {:error :invalid})
        corrected (assoc-in refused [:draft :name] "Corrected")]
    (is (= cmd (q/command restored :retry nil "unused")))
    (is (= {:op :assess :event "next" :fields {:name "Corrected"}}
           (q/command corrected :assess (q/basis corrected) "next")))))

(deftest overlapping-command-and-observation-converge
  (let [b (assoc row :case "B")
        c (assoc row :case "C")
        state (q/project {} {:position 4 :cases [b row c]})
        result (q/project state {:after 3 :position 5 :cases [row b]})]
    (is (= [row b c] (:cases result)))
    (is (= b (q/selected result)))
    (is (q/gap? state {:after 5 :position 6}))))
