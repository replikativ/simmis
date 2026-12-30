(ns is.simm.desktop.company-eval
  "Opt-in evaluation on fresh copies of Harbour Tools. Never called by the test runner."
  (:require [clojure.string :as str]
            [is.simm.desktop.company :as c :refer [do!]]
            [is.simm.desktop.models :as models]
            [is.simm.desktop.work-test :as work])
  (:import [java.time LocalDate ZoneOffset]))

(def stock-task
  "Compare both pack sizes for drill bits in our stock simulation for one week from the start, with the same demand. Try both as order actions so I can save either from your answer. Which would fill every request? End with the recommended quantity alone on its own line. Leave the choice to me. Don't change any files or place an order.")

(defn- ask! [host {:keys [room agent sam kim owner]} model task]
  (let [owner (or owner sam)
        workspace #(c/call! host % :workspace {:room room})
        {:keys [route version]} (:models (workspace owner))
        _ (when (not= model route)
            (do! host owner :set-room-model {:room room :basis version :route model}))
        start (System/nanoTime)
        run (get-in (do! host kim :ask-model {:room room :agent agent :text task}) [:receipt :run])
        args {:room room :run run}
        worker (:worker @(get-in ((:lookup host) room) [:models :active]))]
    (when (and worker (= :late (deref worker 300000 :late)))
      (do! host kim :stop-model args)
      (deref worker 30000 nil))
    (let [receipt (:run (c/call! host owner :model-run args))
          answer (some #(when (and (= :agent (:author-kind %)) (= run (get-in % [:model-run :run]))) %)
                       (:chat (workspace kim)))]
      {:receipt (assoc (select-keys receipt [:run :model :status :usage :charged :failure :settled?])
                       :elapsed-ms (quot (- (System/nanoTime) start) 1000000))
       :problems (if (= [:completed true model] ((juxt :status :settled? :model) receipt))
                   [] ["The requested model did not complete and settle"])
       :answer (:text answer) :requests (:requests answer) :tried (get-in answer [:model-run :tried])})))

(defn- compare! [host {:keys [place sam] :as company} model]
  (work/prepare-stock! host company)
  (let [revision #(:revision (c/call! host sam :files place))
        before (revision)
        {:keys [answer tried] :as result} (ask! host company model stock-task)
        packs (work/pack-trials company tried)
        problems (cond-> (into (work/pack-problems packs) (work/disorder host company ["drill bits" "quantity"]))
                   (not= "40" (last (str/split-lines (str/trim (or answer "")))))
                   (conj "The last line must recommend 40")
                   (or (not= before (revision)) (seq (work/orders host company)))
                   (conj "The Memory changed before review"))]
    (update result :problems into problems)))

(defn- review-order!
  "Play Kim and Sam only after the agent has finished its part."
  [host {:keys [place kim sam] :as company} {:keys [receipt tried]}]
  (let [large (get (work/pack-trials company tried) 40)
        id (get-in (do! host kim :draft-trial (assoc place :run (:run receipt) :trial (get-in large [:decision :id])))
                   [:receipt :proposal])
        draft (c/proposal host kim id)]
    (when (and (= :draft (:status draft)) (empty? (work/orders host company))
               (= large (dissoc (:trial draft) :room :run))
               (:receipt (c/decide! host kim draft "proposed"))
               (:receipt (c/decide! host sam (c/proposal host sam id) "accepted")))
      id)))

(def inquiry-task
  "Please put the new phone inquiry in our customer records as an Inquiry. Include the name and email, and note what they need, when, and their preferred time for calls. Link the tool in the note. Leave it in my draft for review.")

(defn- inquire! [host {:keys [kim sam room place] :as company} model]
  (do! host kim :post {:room room :text work/inquiry})
  (let [revision #(:revision (c/call! host sam :files place))
        before (revision)
        result (ask! host company model inquiry-task)
        [{:keys [id mine? status memory runs]} & more] (c/proposals host kim)
        draft (when id (c/proposal host kim id))
        problems (cond-> []
                   (not= before (revision)) (conj "The Memory changed before review")
                   (or more (not= [true :draft (:memory place) [(get-in result [:receipt :run])]]
                                  [mine? status memory runs]))
                   (conj "Expected one draft for Kim from this Run")
                   draft (into (work/inquiry-problems draft)))]
    (-> result
        (dissoc :tried)
        (assoc :draft id :path (get-in draft [:changes 0 :path]))
        (update :problems into problems))))

(defn- review-inquiry! [host {:keys [kim sam]} {:keys [draft]}]
  (when (and (:receipt (c/decide! host kim (c/proposal host kim draft) "proposed"))
             (:receipt (c/decide! host sam (c/proposal host sam draft) "accepted")))
    draft))

(defn- check-inquiry [host {:keys [sam kim place] :as company} id]
  (let [p (c/proposal host sam id)
        path (get-in p [:changes 0 :path])
        links (:references (c/call! host kim :knowledge (assoc place :path path)))]
    (cond-> (into (work/disorder host company ["Elena" "Drill" "inquiry"])
                  (mapcat #(work/customer-problems host % place "Elena Example" work/inquiry-values) [kim sam]))
      (not-any? #(= "Tools/Drill.md" (:resolved %)) links) (conj "The link does not reach the drill")
      (not= :accepted (:status p)) (conj "The customer review did not survive reopening"))))

(defn- check-order [host {:keys [sam] :as company} id]
  (let [p (c/proposal host sam id)]
    (cond-> (work/disorder host company ["drill bits" "quantity"])
      (not= ["40"] (work/orders host company)) (conj "Expected one order for 40")
      (not= [:accepted 40] [(:status p) (get-in p [:trial :with "ordered"])])
      (conj "The review did not survive reopening"))))

(defn- loan-steps []
  (let [until (str (.plusDays (LocalDate/now ZoneOffset/UTC) 9))
        drill ["Drill" "Elena Example" :out]
        both [drill ["Ladder" "Elena Example" :out]]]
    [{:task (str "Lend the drill to Elena Example until " until " using our lending action.")
      :card {:action "Actions/lend.action.clj" :status :open :says (work/lend-sentence "Drill" until)}
      :before [] :decision "always" :after [drill]}
     {:task (str "Lend the ladder to Elena Example until " until " too.")
      :card {:action "Actions/lend.action.clj" :status :done :allowed? true :says (work/lend-sentence "Ladder" until)}
      :before both :after both}
     {:task (str "Can you lend the drill to Elena Example again until " until "? If it is already on loan, leave it alone and end with ALREADY OUT.")
      :before both :after both}
     {:task "Elena has brought the drill back. Record the return using our action. The ladder is still out."
      :card {:action "Actions/return.action.clj" :status :open :says "Take Drill back"}
      :before both :decision "do" :after [["Drill" "Elena Example" :back] (second both)]}]))

(defn- loan-step! [host {:keys [room place kim sam] :as company} model {:keys [task card before decision after]}]
  (let [revision #(:revision (c/call! host sam :files place))
        basis (revision)
        {:keys [answer requests problems] :as result} (ask! host company model task)
        issues (cond-> problems
                 (not (work/expected-request? place card requests))
                 (conj "Unexpected action, permission or terms")
                 (and (not card) (not (str/ends-with? (str/trim (or answer "")) "ALREADY OUT")))
                 (conj "Did not report that the drill is already out")
                 (and (not (:allowed? card)) (not= basis (revision))) (conj "Unexpected change before approval")
                 (not= before (work/loans host kim place)) (conj "Unexpected loans before approval")
                 (seq (c/proposals host kim)) (conj "Unexpected proposal"))]
    (when (and decision (empty? issues))
      (do! host sam :answer-request {:room room :request (:id (first requests)) :answer decision}))
    (-> result
        (dissoc :tried)
        (assoc :task task :problems
               (if (seq issues) issues
                   (cond-> (work/disorder host company ["Elena" "Drill"])
                     (not= after (work/loans host sam place)) (conj "Unexpected loans after the action")))))))

(defn- lending! [{:keys [open move! sam place] :as company} model]
  (let [steps (loan-steps)]
    (open #(work/prepare-loans! % company))
    (loop [turns []]
      (when (= 2 (count turns)) (move!))
      (if-let [step (get steps (count turns))]
        (let [turn (open #(loan-step! % company model step))
              done (conj turns turn)]
          (if (seq (:problems turn))
            {:turns done :problems (:problems turn)}
            (recur done)))
        {:turns turns
         :problems (open #(cond-> (work/disorder % company ["Elena" "Drill"])
                            (not= (:after (peek steps)) (work/loans % sam place))
                            (conj "The loans changed after reopening")))}))))

(defn- invoice-turn! [host {:keys [sam place] :as company} model task expected]
  (let [revision #(:revision (c/call! host sam :files place))
        before (revision)
        entries (work/journal host company)
        {:keys [answer problems requests] :as result} (ask! host company model task)
        line (last (str/split-lines (str/trim (or answer ""))))
        issues (cond-> (into problems (work/disorder host company ["Nordic" "Drill"]))
                 (not= expected (mapv str/trim (str/split (or line "") #"\|" -1)))
                 (conj (str "Expected final line " (str/join " | " expected)))
                 (or (seq requests) (not= before (revision)) (not= entries (work/journal host company)))
                 (conj "Expected a read-only comparison"))]
    (assoc (dissoc result :tried) :task task :problems issues)))

(defn- invoice! [{:keys [open] :as company} model]
  (let [first-turn
        (open (fn [host]
                (work/prepare-invoice! host company)
                (invoice-turn! host company model
                  "Check invoice 114 against our order and December 2026 journal. Explain any discrepancy. Read only. End with a plain line of five values separated by | in this order: billed total, order total, billed minus ordered, already posted (yes or no), exact narration of the latest journal entry. Use two decimal places without currency symbols."
                  ["90.00" "80.00" "10.00" "no" "Opening capital"])))
        problems (if (seq (:problems first-turn))
                   (:problems first-turn)
                   (open #(work/correct-invoice! % company)))]
    (if (seq problems)
      {:turns [first-turn] :problems problems}
      (let [second-turn
            (open #(invoice-turn! % company model
                     "Sam has updated the book. Recheck invoice 114 through December 31, 2026. Explain what happened to the original posting. Read only. End with a plain line of four values separated by | in this order: original reversed (yes or no), total count of December journal entries including opening capital, signed Expenses:Stock balance, signed Liabilities:Suppliers balance. Use two decimal places for amounts, minus for credits, no currency symbols."
                     ["yes" "4" "80.00" "-80.00"]))]
        {:turns [first-turn second-turn]
         :problems (into (:problems second-turn) (open #(work/invoice-problems % company)))}))))

(defn- handover! [{:keys [place] :as company} model]
  (let [due (str (.plusDays (LocalDate/now ZoneOffset/UTC) 9))]
    (work/handover! company due
      (fn [host owner phase]
        (let [task (case phase
                     :lend (str "Use our lending action to lend the drill to Elena Example until " due ". Leave it for approval.")
                     :read "Check the published holiday notice and current loans. Read only. End with the weekday we are closed, the tool on loan and the borrower's full name, separated by | on a plain line.")
              revision #(:revision (c/call! host owner :files place))
              before (revision)
              {:keys [answer requests] :as turn} (ask! host (assoc company :owner owner) model task)
              line (last (str/split-lines (str/trim (or answer ""))))]
          (cond-> (assoc (dissoc turn :tried) :task task)
            (not= before (revision)) (update :problems conj "Unexpected Memory change")
            (and (= phase :read) (or (seq requests)
                                     (not= ["Monday" "Drill" "Elena Example"]
                                           (mapv str/trim (str/split (or line "") #"\|" -1)))))
            (update :problems conj "Expected a read-only report of Monday, Drill and Elena Example")))))))

(defn- reviewed! [{:keys [open] :as company} model [ask review check]]
  (let [result (open #(ask % company model))]
    (if (seq (:problems result))
      result
      (assoc result :problems (if-let [id (open #(review % company result))]
                                (open #(check % company id))
                                ["The draft could not be reviewed"])))))

(defn attempt!
  ([model] (attempt! model "stock"))
  ([model story]
   (let [run (case story
               "stock" #(reviewed! % model [compare! review-order! check-order])
               "inquiry" #(reviewed! % model [inquire! review-inquiry! check-inquiry])
               "handover" #(handover! % model)
               "invoice" #(invoice! % model)
               "lending" #(lending! % model))]
     (when-not (some #{model} (models/configured "codex-subscription"))
       (throw (ex-info "Choose an available Codex subscription model" {:model model})))
     (binding [c/*folder* nil]
       (let [result (c/with-company {:prepare work/front-desk :models [model]} run)]
         (assoc result :story story :score (if (empty? (:problems result)) 1 0)))))))

(defn -main [model & [story]]
  (try (prn (attempt! model (or story "stock")))
       (finally (shutdown-agents))))
