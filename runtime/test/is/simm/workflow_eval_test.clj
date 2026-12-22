(ns is.simm.workflow-eval-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [dvergr.catalog.room :as room]
            [dvergr.catalog.room-run :as benchmark]
            [is.simm.shop.dataset :as shop]
            [is.simm.shop.wiki-trial :as trial]
            [is.simm.shop.company :as company]
            [is.simm.workflow-eval :as eval]))

(deftest controlled-pairs
  (let [pack {:definition {:task "old" :candidates {"a" {:source "candidates/a.clj"}}}
              :files {"checker.clj" "check" "fixtures/item" "report" "candidates/a.clj" "a"}}
        basis (eval/basis pack)
        a {:basis basis :arms {:one {["x" 0] {:passed? true} ["y" 0] {:passed? false}}}}
        b {:basis basis :arms {:two {["x" 0] {:passed? false} ["y" 0] {:passed? true}}}}
        compare! #(eval/compare-arms a :one % :two)]
    (is (= basis (eval/basis (assoc-in pack [:definition :task] "revised"))))
    (is (= basis (eval/basis (assoc-in pack [:files "candidates/a.clj"] "b"))))
    (doseq [file ["checker.clj" "fixtures/item"]]
      (is (thrown? Exception (compare! (assoc b :basis (eval/basis (assoc-in pack [:files file] "new")))))))
    (is (= [:regression :improvement] (mapv :change (compare! b))))
    (is (thrown? Exception (compare! (update-in b [:arms :two] dissoc ["x" 0]))))
    (is (thrown? Exception (compare! (assoc b :conditions {:budget-dollars 20}))))))

(deftest display-only-report
  (let [row {:passed? false :failed #{:source} :prompt "hidden" :files ["private"]}
        cells (into {} (for [i (range 40)] [["item" i] row]))
        data {:basis "fixed" :arms {:a cells :b (assoc-in cells [["item" 39] :passed?] true)}}
        report (eval/report "Test" (assoc data :memory-revision "before") :b
                            (assoc data :memory-revision "after") :a)]
    (is (= ["before" "after"] (mapv #(get-in report [% :memory-revision]) [:left :right])))
    (is (not (contains? (:left (eval/report "Disk" data :b data :a)) :memory-revision)))
    (is (= 40 (:total report)))
    (is (= 32 (count (:rows report))))
    (is (= 39 (:repetition (first (:rows report)))))
    (is (not (re-find #"hidden|private" (pr-str report))))))

(defn- wiki-bundle []
  (room/read-dir "resident/is/simm/evals/wiki-maintenance"))

(deftest explicit-splits-before-any-dispatch
  (let [wiki (wiki-bundle)
        select #(eval/selection wiki %)]
    (is (= ["intake" "research" "revisit"] (:cases (select {:split "development"}))))
    (is (= ["ambiguous" "correction"] (:cases (select {:split "validation"}))))
    (is (= ["correction"] (:cases (select {:split "validation" :cases ["correction"]}))))
    (doseq [opts [{} {:split "held-out"} {:split "validation" :cases ["intake"]}
                  {:split "development" :cases ["research" "research"]}]]
      (is (thrown? Exception (select opts))))
    (is (thrown? Exception (eval/selection (update-in wiki [:files "benchmark.edn"]
                                                      str " {}") {:split "validation"})))
    (let [x {:basis "same" :arms {:arm {["case" 0] {:passed? true}}}}]
      (is (thrown? Exception (eval/compare-arms (assoc x :dataset {:split "development"}) :arm
                                                 (assoc x :dataset {:split "validation"}) :arm))))))

(defn- scripted-pages [case]
  (into {} (map (fn [{:keys [input]}] [(:path input) (:content input)]))
        (get-in case [:fake-script :turns 0 :tool-calls])))

(deftest calibrated-wiki-cases
  (let [wiki (wiki-bundle)
        score (fn [id f]
                (let [c (get-in wiki [:cases id])]
                  (room/run-checker (:checker wiki) {:gold (:gold c) :files (f (scripted-pages c))})))]
    (is (:ok? (room/calibrate wiki)))
    (doseq [id (keys (:cases wiki))]
      (is (= 1.0 (:reward (score id identity))) id)
      (is (< (:reward (score id #(assoc % "/out/Other.md" "extra"))) 1.0) id))
    (doseq [id ["ambiguous" "revisit"]]
      (is (false? (get-in (score id #(update % "/out/Entity.md" str "Confirmed")) [:checks :unchanged]))))
    (doseq [[path before after criterion]
            [["Entity" "^cohort" "" :preservation]
             ["Entity" "withdrawn" "verified" :withdrawal]
             ["Entity" "23 samples" "32 samples" :current]
             ["Overview" "23 samples" "32 samples" :current]
             ["Overview" "[[Entity]]" "[[Other]]" :overview]]]
      (let [grade (score "correction" #(update % (str "/out/" path ".md") str/replace before after))]
        (is (false? (get-in grade [:checks criterion])) criterion)
        (is (zero? (:reward grade)))))))

(deftest calibrated-journal-rollups
  (let [pack (room/read-dir "resident/is/simm/evals/room-journal")]
    (is (:ok? (room/calibrate pack)))
    (doseq [[split id] [["development" "correction"] ["validation" "dispute"]]]
      (is (= [id] (:cases (eval/selection pack {:split split}))))
      (let [c (get-in pack [:cases id])
            pages (scripted-pages c)
            grade #(room/run-checker (:checker pack) {:gold (:gold c) :files %})]
        (is (= 1.0 (:reward (grade pages))))
        (doseq [damage [(dissoc pages "/out/Journal/demo/2026.md")
                        (update pages "/out/Journal/demo/2026.md" str " AUTO-APPROVED")
                        (update pages "/out/Journal/demo/2026/12/21.md" str " simmis:message/demo/copy")]]
          (is (zero? (:reward (grade damage)))))))))

(deftest recursive-wiki-evidence
  (let [pack (room/read-dir "resident/is/simm/evals/wiki-rollup")]
    (is (:ok? (room/calibrate pack)))
    (doseq [[split id] [["development" "correction"] ["validation" "dispute"]]]
      (is (= [id] (:cases (eval/selection pack {:split split}))))
      (let [c (get-in pack [:cases id])
            pages (scripted-pages c)
            grade #(room/run-checker (:checker pack) {:gold (:gold c) :files %})
            damage #(update pages "/out/summary.md" %)]
        (is (= 1.0 (:reward (grade pages))))
        (doseq [bad [(damage #(str % " independently confirmed"))
                     (damage #(str/replace % "4 |" "8 |"))
                     (damage #(str/replace % (if (= id "correction") "23 samples" "March 2022") "omitted"))
                     (damage #(str % " simmis:message/forged"))]]
          (is (zero? (:reward (grade bad)))))))))

(deftest frozen-confirmation
  (let [bundle (shop/bundle)
        home (.toFile (java.nio.file.Files/createTempDirectory
                       "simmis-confirm-" (make-array java.nio.file.attribute.FileAttribute 0)))
        opts {:models ["fake/replay"] :home home :split "development" :repetitions 2}
        confirm (assoc opts :split "held-out")
        calls (atom [])
        agent (atom :original)]
    (try
      (with-redefs [benchmark/benchmark! (fn [_ opts]
                                         (swap! calls conj opts)
                                         {:calibration {:ok? true} :home home :experiment "example" :report ""})
                    eval/snapshot (fn [_ opts _]
                                    {:workflow (:id bundle) :scorecard (random-uuid)
                                     :arms {:a (into {} (for [id (:cases (eval/selection bundle opts)) r (range 2)]
                                                          [[id r] {:agent @agent}]))}})]
        (let [prior (eval/evaluate! bundle opts)
              result (eval/confirm! bundle prior confirm)]
          (is (= (:scorecard prior) (:confirmed-from result)))
          (is (= (:held-out shop/splits) (:cases (eval/selection bundle (last @calls)))))
          (reset! calls [])
          (doseq [bad [(assoc confirm :models ["another"])
                       (assoc confirm :cases ["orders"]) (assoc confirm :repetitions 1)
                       (assoc confirm :prompt "changed") (dissoc confirm :split)]]
            (is (thrown? Exception (eval/confirm! bundle prior bad))))
          (doseq [bad [result (assoc prior :workflow "other")
                       (update-in prior [:arms :a] dissoc ["stock" 1])]]
            (is (thrown? Exception (eval/confirm! bundle bad confirm))))
          (is (empty? @calls))
          (reset! agent :resolved-differently)
          (is (thrown-with-msg? Exception #"Resolved candidate" (eval/confirm! bundle prior confirm)))))
      (finally
        (doseq [file (reverse (file-seq home))] (.delete file))))))

(defn- wiki-example []
  (let [base (shop/bundle)
        edit {:run (random-uuid) :model "editor" :basis (:id base) :text "A proposed replacement."}
        candidate (trial/revised base edit)
        study (fn [bundle split]
                (let [manifest (:metadata (eval/selection bundle {:split split}))]
                  {:basis (eval/basis bundle) :workflow (:id bundle)
                   :execution (:id bundle) :scorecard (random-uuid)
                   :dataset manifest
                   :arms {:agent (into {} (for [id (:cases manifest) :let [k [id 0]]]
                                            [k {:key k :agent :fixed :passed? (= bundle candidate)
                                                :failed (if (= bundle candidate) #{} #{:overview})
                                                :attempt (random-uuid) :content (random-uuid) :private "unpublished"}]))}}))
        pair (fn [split] (mapv #(study % split) [base candidate]))
        validation (pair "validation")]
    {:original (:files base) :edit edit
     :pairs [(pair "development") validation
             (mapv #(assoc %1 :confirmed-from (:scorecard %2)) (pair "held-out") validation)]}))

(deftest controlled-wiki-revision
  (let [{:keys [pairs] :as input} (wiki-example)
        {:keys [reports changes]} (trial/recording input)
        prior (ffirst pairs)
        broken (assoc-in prior [:arms :agent ["stock" 0] :failed] #{:completed?})]
    (is (= [4 4 4] (mapv #(get-in % [:changes :improvement]) reports)))
    (is (= {:validation {:improvement 4} :held-out {:improvement 4} :total 8}
           (:confirmation (first reports))))
    (is (= (str (get-in pairs [1 1 :scorecard])) (get-in reports [2 :right :confirmed-from])))
    (is (not (str/includes? (pr-str reports) "unpublished")))
    (is (= ["Experiments/Wiki/task.md"] (mapv :path changes)))
    (is (= (get-in input [:edit :text]) (:after (first changes))))
    (with-redefs [company/analyst! (fn [& args] (last args))]
      (let [prompt (trial/revise! nil (shop/bundle) prior {})]
        (is (str/includes? prompt ":overview"))
        (is (not (re-find #"unpublished|gold.edn|stock|S-27" prompt))))
      (is (thrown? Exception (trial/revise! nil (shop/bundle) broken {})))
      (is (thrown? Exception (trial/revise! nil (shop/bundle) (get-in pairs [1 0]) {}))))
    (doseq [bad [(assoc-in input [:pairs 0 0] broken)
                 (assoc-in input [:edit :text] "A different candidate.")
                 (assoc-in input [:pairs 2 1 :confirmed-from] (random-uuid))
                 (update-in input [:pairs 1 0 :arms :agent] dissoc ["invoice" 0])
                 (assoc-in input [:pairs 2 1 :execution] (random-uuid))
                 (assoc-in input [:pairs 2 1 :dataset :split] "development")]]
      (is (thrown? Exception (trial/recording bad))))))

(deftest correction-dimensions
  (let [wiki (wiki-bundle)
        c (get-in wiki [:cases "correction"])
        score (fn [path f]
                (room/run-checker (:checker wiki)
                                  {:gold (:gold c) :files (update (scripted-pages c) path f)}))
        entity "/out/Entity.md"
        summary "/out/Overview.md"
        changed #(score entity (fn [text] (str/replace text %1 %2)))
        style (score summary #(str % "32 samples withdrawn.\n"))
        missing (changed (first (:citations (:gold c))) "Register")]
    (is (= 0.75 (:reward style)))
    (is (= {:facts true :preservation true :presentation false :citations true} (:dimensions style)))
    (is (false? (get-in missing [:dimensions :citations])))
    (is (true? (get-in missing [:dimensions :facts])))
    (doseq [[before after] [["withdrawn" "not withdrawn"] ["23 samples" "123 samples"]
                            ["23 samples" "23 samples withdrawn"] ["23 samples" "23 samples disputed"]]]
      (is (false? (get-in (changed before after) [:dimensions :facts])) after))
    (doseq [[before after] [["R-351" "R-352"] ["^cohort" ""] ["reports" "AUTO-APPROVED"]]]
      (is (false? (get-in (changed before after) [:dimensions :preservation])) after))))

(deftest retained-wiki-regrade
  (let [proof (wiki-example)
        bundle (shop/bundle)
        captures (into {} (for [pair (:pairs proof) study pair
                                [[id _] {:keys [attempt content]}] (get-in study [:arms :agent])]
                            [attempt {:attempt/id attempt :attempt/content-id content
                                      :attempt/environment {:environment/metadata {:bundle (str (:workflow study)) :case id}}
                                      :attempt/evidence {:files (scripted-pages (get-in bundle [:cases id]))}}]))
        id (ffirst captures)
        audit (trial/rescore proof captures)
        project #(trial/recording (assoc proof :rescore %))
        result (project audit)]
    (is (= 24 (count (:grades audit))))
    (is (true? (get-in result [:reports 0 :rubric :original?])))
    (is (not (contains? (get-in result [:reports 0 :rows 0 :left]) :recheck)))
    (is (contains? (get-in (project (assoc audit :checker (random-uuid))) [:reports 0 :rows 0 :left]) :recheck))
    (is (= (mapv :changes (:reports (trial/recording proof))) (mapv :changes (:reports result))))
    (is (= ["3/3" "4/4" "3/3" "3/3"] (mapv :left (get-in result [:reports 0 :rubric :rows]))))
    (is (not (str/includes? (pr-str (:reports result)) "/out/Entity.md")))
    (is (thrown? Exception (project (assoc audit :basis (random-uuid)))))
    (is (thrown? Exception (project (update audit :grades dissoc id))))
    (is (thrown? Exception (trial/rescore proof (dissoc captures id))))
    (is (thrown? Exception (trial/rescore proof (assoc-in captures [id :attempt/content-id] (random-uuid)))))
    (is (thrown? Exception (trial/rescore proof (assoc-in captures [id :attempt/environment :environment/metadata :case] "foreign"))))))

(deftest fresh-wiki-cases
  (let [suite (shop/followup)
        cases (:cases suite)]
    (is (:ok? (room/calibrate suite)))
    (is (= 12 (count cases)))
    (is (not-any? (set (keys (:cases (shop/bundle)))) (keys cases)))
    (doseq [[id c] cases]
      (is (= 1.0 (:reward (room/run-checker (:checker suite)
                                             {:gold (:gold c) :files (scripted-pages c)}))) id))
    (doseq [id ["freight" "repair" "waitlist"]]
      (let [c (cases id)
            {:keys [current old]} (:gold c)
            files (update (scripted-pages c) "/out/Overview.md" str/replace current old)]
        (is (false? (get-in (room/run-checker (:checker suite) {:gold (:gold c) :files files})
                            [:checks :current])) id)))))

(deftest step-limit-is-a-visible-failure-only
  (let [proof (wiki-example)
        path [:pairs 2 0 :arms :agent ["orders" 0]]
        limited (update-in proof path merge {:stopped-by :model-steps :passed? false
                                             :reward 0.0 :failed #{:completed?}})
        report (last (:reports (trial/recording limited)))]
    (is (thrown? Exception (eval/completed-study! (get-in limited [:pairs 2 0]))))
    (is (zero? (get-in report [:left :passed])))
    (is (some #(= :model-steps (get-in % [:left :stopped-by])) (:rows report)))
    (doseq [bad [{:stopped-by :budget} {:stopped-by nil} {:passed? true} {:reward 1.0}]]
      (is (thrown? Exception (trial/recording (update-in limited path merge bad)))))))
