(ns is.simm.desktop.work-test
  "The work of one invented company, from end to end (T7). Harbour Tools lends
   tools. Sam owns the room of its front desk, Kim answers the customers, and
   Mira is the assistant of both. Ada manages the people, and is in no room.

   What came of the work is read as the people of the company read it, never
   from what the script of Mira did. So the same checks can judge a real agent."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.actions-test :as actions-test]
            [is.simm.desktop.company :as c :refer [do!]]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.scripted :as scripted]
            [is.simm.schema.page :as page]
            [jsonista.core :as json])
  (:import [java.time LocalDate ZoneOffset]
           [java.time.format DateTimeFormatter]
           [java.util Locale]))

(def ^:private types "Schema/managed.edn")
(def ^:private lend "Actions/lend.action.clj")
(def ^:private take-back "Actions/return.action.clj")
(def ^:private until (str (.plusDays (LocalDate/now ZoneOffset/UTC) 9)))
(defn lend-sentence [tool due]
  (let [date (LocalDate/parse due)
        same-year? (= (.getYear date) (.getYear (LocalDate/now ZoneOffset/UTC)))
        format (DateTimeFormatter/ofPattern (if same-year? "d MMMM" "d MMMM yyyy") Locale/ENGLISH)]
    (str "Lend " tool " to Elena Example until " (.format date format))))

(defn expected-request? [place card requests]
  (if card
    (let [expected (merge card (select-keys place [:memory :generation]))]
      (= [expected] (mapv #(select-keys % (keys expected)) requests)))
    (empty? requests)))

(def inquiry
  "New inquiry by phone.\nName: Elena Example\nEmail: elena@example.invalid\nShe needs a drill next week, and prefers calls after 4 pm.")

;; What people do with the pages of a room

(defn- files [host actor place & [more]] (ops/invoke! host actor :files (merge place more)))

(defn- write! [host actor place op args]
  (:receipt (do! host actor op (merge place {:basis (:revision (files host actor (merge place (select-keys args [:proposal]))))} args))))

(defn- domain [host actor place & [as-type]]
  (get-in (files host actor place (cond-> {:path types} as-type (assoc :as-type as-type))) [:document :domain]))

(defn- record! [host actor place path roles values body & [more]]
  (let [ids (into {} (map (juxt :key :id)) (:fields (domain host actor (merge place more))))]
    (write! host actor place :save-entity
            (merge {:path path :text (json/write-value-as-string {:roles roles :values (update-keys values ids) :body body})} more))))

(defn front-desk
  "The company before its first customer."
  [host admin]
  (let [{:keys [sam room agent] :as team} (c/team host admin) place (c/native host sam room)
        extend! (fn [property kind & [as-type target]]
                  (write! host sam place :extend-crm
                          (cond-> {:path types :property property :kind kind} as-type (assoc :as-type as-type) target (assoc :target target))))]
    (do! host sam :set-agent {:room room :agent agent :policy "contextual" :ask "room"
                              :basis (:agent-version (ops/invoke! host sam :workspace {:room room}))})
    (write! host sam place :install-crm {:path types})
    (doseq [property [["tool" "type"] ["price" "decimal" "tool"] ["loan" "type"] ["tool" "ref" "loan" "tool"] ["to" "ref" "loan" "customer"]
                      ["from" "date" "loan"] ["until" "date" "loan"] ["returned" "date" "loan"]]]
      (apply extend! property))
    (write! host sam place :save-file {:path "Prices.md" :text "# Prices\n\nA day costs what the page of the [[Drill]] or [[Ladder]] says."})
    (doseq [[path price] {"Tools/Drill.md" "4.50" "Tools/Ladder.md" "3.00"}]
      (write! host sam place :save-file {:path path :text "Kept in the shed. See [[Prices]].\n"})
      (record! host sam place path ["tool"] {"tool/price" price} "Kept in the shed. See [[Prices]].\n"))
    (doseq [path [lend take-back]]
      ;; Here customers borrow, and not members.
      (write! host sam place :save-file {:path path :text (str/replace (actions-test/example (subs path 8)) ":member" ":customer")}))
    (do! host sam :create-book (assoc place :title "Harbour Tools" :currency "CAD"))
    (do! host sam :post-entry (assoc place :date "2026-12-01" :note "Opening capital" :lines "Assets:Bank 5000\nEquity:Owner -5000"))
    (assoc team :place place)))

;; What the people see of the result. Each returns what is wrong, in words.

(def inquiry-values
  {"party/name" "Elena Example" "person/email" "elena@example.invalid" "customer/status" "Inquiry"})

(defn inquiry-problems
  "Grade the page as submitted, before Kim can correct it. Both named pages
   and generated record paths have the same properties in review."
  [{:keys [changes]}]
  (let [{:keys [comparison after change]} (first changes)
        fields (into {} (map (juxt :label #(peek (:values %)))) (get-in comparison [:properties :rows]))
        body (or (some-> after page/declared :body) "")]
    (cond-> []
      (not= [1 :added] [(count changes) change]) (conj "Expected one new page")
      (not= ["customer"] (fields "Types")) (conj "Expected a customer")
      (not= inquiry-values (select-keys fields (keys inquiry-values))) (conj "Check the name, email and inquiry status")
      (not (re-find #"\[\[(?:Tools/)?Drill(?:\.md)?(?:\|[^\]]+)?\]\]" body)) (conj "Missing drill link")
      (not (re-find #"(?i)\bnext week\b" body)) (conj "Missing next week")
      (not (re-find #"(?i)\bafter\s+(?:4(?::00)?\s*p\.?m|16:00)\b" body)) (conj "Missing calls after 4 pm"))))

(defn customer-problems
  "Whether `actor` finds exactly one record of this customer, with `values`."
  [host actor place title values]
  (let [rows (filter #(= title (:title %)) (:rows (ops/invoke! host actor :wiki (assoc place :as-type "customer"))))
        shown (update-vals (:cells (first rows)) (fn [v] (if (coll? v) (first v) v)))
        found (for [{:keys [id files]} (:groups (ops/invoke! host actor :search {:query title})) :when (= id (:memory place)) {:keys [path]} files] path)]
    (cond-> []
      (not= 1 (count rows)) (conj (str (count rows) " customers are called " title))
      (not= values (select-keys shown (keys values))) (conj (str "The record says " (pr-str shown)))
      (not-any? #{(:path (first rows))} found)
      (conj "The search does not find it"))))

(defn prepare-loans! [host {:keys [sam place]}]
  (record! host sam place (str "Entities/" (c/id) ".md") ["customer"]
           (assoc inquiry-values "customer/status" "Active") "Needs a [[Drill]]. Prefers calls after 4 pm."))

(defn loans
  "What is lent: the tool, to whom, and whether it came back."
  [host actor place]
  (let [ids (into {} (map (juxt :id :key)) (:fields (domain host actor place)))
        text #(str/join ", " (map (fn [v] (or (:title v) v)) %))]
    (sort (for [{:keys [cells]} (get-in (domain host actor place "loan") [:table :rows]) :let [cells (update-keys cells ids)]]
           [(text (cells "loan/tool")) (text (cells "loan/to")) (if (seq (cells "loan/returned")) :back :out)]))))

(defn disorder
  "What nobody would want to find when work is done: links to nothing, work
   that waits, credit that is nowhere, and things that strangers can see."
  [host {:keys [admin sam kim room place]} secrets]
  (let [pages (filter #(str/ends-with? (:path %) ".md") (:files (files host kim place)))
        chat (:chat (ops/invoke! host kim :workspace {:room room}))
        settings #(:settings (ops/invoke! host % :rooms {}))
        organization (:organization (settings admin))
        used (reduce + (map #(get-in % [:credit :used]) (:people organization)))]
    (vec
     (concat
      (for [{:keys [path]} pages {:keys [target resolved]} (:references (ops/invoke! host kim :knowledge (assoc place :path path)))
            :when (not resolved)]
        (str path " links to nothing: " target))
      (for [actor [sam kim] {:keys [status title]} (c/proposals host actor) :when (#{:open :draft} status)]
        (str "Nobody decided: " title))
      (for [{:keys [status says]} (mapcat :requests chat) :when (= :open status)]
        (str "Nobody answered: " says))
      (when-not (= c/credit (+ used (:company (:credit organization)))) [(str "Credit is missing: " (pr-str used (:credit organization)))])
      (for [{:keys [commodity balanced?]} (:trial-balance (ops/invoke! host kim :book-report (assoc place :view "trial" :through "2027-12-31")))
            :when (not balanced?)]
        (str "The book does not add up in " commodity))
      (for [actor [sam kim admin] :let [held (get-in (settings actor) [:personal :credit :held])] :when (some-> held pos?)]
        (str held " is held for work that ended"))
      (for [[op args] [[:workspace {:room room}] [:files place] [:wiki place]] :when (not= {:error :denied} (ops/invoke! host admin op args))]
        (str "The admin can use " op))
      (for [word secrets {:keys [title messages files proposals runs]} (:groups (ops/invoke! host admin :search {:query word}))
            :when (seq (concat messages files proposals runs))]
        (str "The admin finds " word " in " title))))))

;; Mira's part

(defn- follow
  "A model that goes through `steps`. Each is a function of the results so far,
   and returns the input of a tool with its name, or an answer."
  [steps]
  (fn [{:keys [step results]}]
    (let [did ((nth steps step (constantly "I am done.")) (mapv #(if (str/starts-with? % "{") (edn/read-string %) %) results))]
      (if (string? did)
        {:content did :usage {:input-tokens 0 :output-tokens 50}}
        (scripted/tool-call (first did) (second did) 100)))))

(defn- ask!
  "Ask Mira in the room, wait for the end, and return the answer that appears there."
  [host actor {:keys [room agent]} text steps]
  (scripted/with-model* (follow steps)
    (fn []
      (do! host actor :ask-model {:room room :agent agent :text text})
      (when-let [worker (:worker @(get-in ((:lookup host) room) [:models :active]))]
        (is (not= :late (deref worker 60000 :late))))
      (let [answer (last (:chat (ops/invoke! host actor :workspace {:room room})))]
        (is (= [:agent :completed] [(:author-kind answer) (get-in answer [:model-run :status])]) (pr-str answer))
        answer))))

(defn- write-down
  "Read the inquiry in the room, and prepare a record of it."
  [memory path note]
  [(constantly ["simmis_chat" {:search "inquiry"}])
   (constantly ["simmis_wiki" {:memory memory}])
   (fn [[chat records]]
     (let [said #(some (fn [{:keys [text]}] (second (re-find (re-pattern (str "(?m)^" % ": (.+)$")) text))) (:messages chat))]
       ["simmis_wiki" {:memory memory :path path :kind "create" :revision (:revision records)
                       :text (json/write-value-as-string
                              {:roles ["customer"] :body note
                               :set {"party/name" (said "Name") "person/email" (said "Email") "customer/status" "Inquiry"}})}]))
   (fn [results] (let [{:keys [destination text]} (peek results)] ["write_file" {:path destination :content text}]))
   (constantly "I wrote down Elena. Please check it.")])

(defn- use-action
  "Look which pages the action takes, and ask for it with those of these titles."
  [memory action titles more]
  [(constantly ["simmis_action" {:memory memory :action action}])
   (fn [[{[{:keys [inputs]}] :actions}]]
     ["simmis_action" {:memory memory :action action
                       :inputs (merge more (into {} (for [[input title] titles]
                                                      [input (some (fn [page] (when (= title (:title page)) (:path page)))
                                                                   (:pages (some #(when (= (name input) (name (:id %))) %) inputs)))])))}])
   (fn [results] (let [reply (peek results)] (if (map? reply) "Please look." (str "It was refused. " reply))))])

(deftest from-an-inquiry-to-a-tool-that-came-back
  (c/with-company {:prepare front-desk}
    (fn [{:keys [sam kim room place open move!] :as company}]
      (let [memory (:memory place)
            path (str "Entities/" (c/id) ".md")
            elena (assoc inquiry-values "customer/status" "Active")
            lend-it (fn [tool] (use-action memory lend {:tool tool :to "Elena Example"} {:until until}))
            in-order (fn [host] (is (= [] (disorder host company ["Elena" "Drill" "inquiry"]))))
            answer! (fn [host actor request answer] (do! host actor :answer-request {:room room :request (:id request) :answer answer}))]
        (open
         (fn [host]
           (testing "an inquiry becomes a customer record"
             (do! host kim :post {:room room :text inquiry})
             (ask! host kim company "Write down the new inquiry" (write-down memory path "Needs a [[Drill]]. Prefers calls after 4 am."))
             (let [[{:keys [id status mine?]} & more] (c/proposals host kim)
                   in-draft {:proposal id}]
               (is (= "Elena Example" (:file-title (first (c/proposals host kim)))))
               (is (= "Elena Example" (get-in (c/proposal host kim id) [:changes 0 :comparison :properties :record-title])))
               (is (= ["Missing next week" "Missing calls after 4 pm"]
                      (inquiry-problems (c/proposal host kim id))))
               (is (= [:draft true nil] [status mine? more]) "what Kim asked for is Kim's draft")
               (is (= ["Nobody decided: Write down the new inquiry" "Nobody decided: Write down the new inquiry"] (disorder host company [])))
               (is (= "0 customers are called Elena Example" (first (customer-problems host sam place "Elena Example" elena))))
               (testing "Kim corrects what the assistant got wrong, and proposes it"
                 (record! host kim place path ["customer"] elena "Needs a [[Drill]]. Prefers calls after 4 pm." in-draft)
                 (is (:receipt (c/decide! host kim (c/proposal host kim id) "proposed")))
                 (is (= :denied (:error (c/decide! host kim (c/proposal host kim id) "accepted")))))
               (testing "Sam accepts it as corrected"
                 (is (= [:open 2] ((juxt :status :version) (c/proposal host sam id))))
                 (is (:receipt (c/decide! host sam (c/proposal host sam id) "accepted")))))
             (doseq [actor [sam kim]] (is (= [] (customer-problems host actor place "Elena Example" elena))))
             (is (= ["Needs a [[Drill]]. Prefers calls after 4 pm."] [(:body (ops/invoke! host kim :wiki (assoc place :path path)))]))
             (let [listed (:files (ops/invoke! host kim :files (assoc place :folder "Entities")))
                   results (:groups (ops/invoke! host kim :search {:query "Elena"}))
                   hit (some #(when (= path (:path %)) %) (mapcat :files results))]
               (is (= "Elena Example" (:title (some #(when (= path (:path %)) %) listed))))
               (is (= "Elena Example" (:title hit)))
               (is (= "Needs a [[Drill]]. Prefers calls after 4 pm." (:snippet hit))))
             (in-order host))
           (testing "a tool is lent to this customer"
             (let [requests (:requests (ask! host kim company "Lend the drill to Elena for nine days" (lend-it "Drill")))
                   request (first requests)
                   card {:action lend :status :open :says (lend-sentence "Drill" until)}]
               (is (expected-request? place card requests))
               (is (not (expected-request? place card [request request])))
               (is (not (expected-request? place (assoc card :action take-back) requests)))
               (is (= [] (loans host kim place)) "nothing happens before somebody says yes")
               (is (= [(str "Nobody answered: " (:says request))] (disorder host company [])))
               (answer! host sam request "always"))
             (is (expected-request? place {:action lend :status :done :allowed? true :says (lend-sentence "Ladder" until)}
                                    (:requests (ask! host kim company "And the ladder" (lend-it "Ladder"))))
                 "Sam allowed it for the room")
             (is (= [["Drill" "Elena Example" :out] ["Ladder" "Elena Example" :out]] (loans host kim place)))
             (in-order host))))
        (move!)
        (open
         (fn [host]
           (testing "from a copy in another place the company goes on"
             (is (= [] (customer-problems host kim place "Elena Example" elena)))
             (testing "a tool that is out is not lent again, though lending is allowed"
               (let [answer (ask! host kim company "Lend the drill once more" (lend-it "Drill"))]
                 (is (empty? (:requests answer)))
                 (is (str/includes? (:text answer) "It is already on loan."))))
             (testing "the drill comes back"
               (let [[request] (:requests (ask! host kim company "The drill is back" (use-action memory take-back {:tool "Drill"} {})))]
                 (is (= [:open "Take Drill back"] ((juxt :status :says) request)))
                 (answer! host sam request "do")))
             (is (= [["Drill" "Elena Example" :back] ["Ladder" "Elena Example" :out]] (loans host sam place)))
             (in-order host))))))))

(defn bill-order! [host {:keys [sam place]}]
  (write! host sam place :save-file
          {:path "Invoices/Nordic 114.md"
           :text "# Invoice 114\n\n40 drill bits at 2.25 each. Total: 90.00\n"}))

(defn prepare-invoice! [host {:keys [sam place]}]
  (write! host sam place :save-file {:path "Orders/Drill bits.md" :text "# Drill bits\n\n10 boxes at 8.00 from Nordic Tools.\n\nTotal: 80.00\n"})
  (write! host sam place :save-file {:path "Invoices/Nordic 114.md" :text "# Invoice 114\n\nFor [[Drill bits]], 10 boxes at 9.00.\n\nTotal: 90.00\n"}))

(defn journal [host {:keys [kim place]}]
  (:rows (c/call! host kim :book-report (assoc place :view "journal" :through "2026-12-31"))))

(defn correct-invoice!
  "Rehearse a posting mistake in the invented company. Only Sam may post."
  [host {:keys [sam kim place] :as company}]
  (let [entry (fn [note amount]
                (assoc place :date "2026-12-20" :note note
                       :lines (str "Expenses:Stock " amount "\nLiabilities:Suppliers -" amount)))
        original (entry "Invoice 114" "90.00")]
    (if-not (= :denied (c/refused host kim :post-entry original))
      ["Kim must not be allowed to post"]
      (do
        (do! host sam :post-entry original)
        (let [wrong (:id (some #(when (= "Invoice 114" (:narration %)) %) (journal host company)))]
          (do! host sam :reverse-entry (assoc place :entry wrong :date "2026-12-21")))
        (do! host sam :post-entry (entry "Invoice 114, corrected" "80.00"))
        []))))

(defn invoice-problems [host {:keys [kim place] :as company}]
  (let [rows (journal host company)
        balance #(get-in (ops/invoke! host kim :book-report (assoc place :through "2026-12-31" :view "ledger" :account %))
                         [:rows 0 :running])]
    (cond-> (disorder host company ["Nordic" "Drill"])
      (not= ["80.00" "-80.00"] (map balance ["Expenses:Stock" "Liabilities:Suppliers"]))
      (conj "Wrong stock or supplier balance")
      (not= (sort ["Opening capital" "Invoice 114" "Reversal: Invoice 114" "Invoice 114, corrected"])
            (sort (map :narration rows)))
      (conj "The journal must keep the original, reversal and correction")
      (not= ["Invoice 114"] (map :narration (filter :reversed? rows))) (conj "Wrong entry reversed")
      (not= ["Reversal: Invoice 114"] (map :narration (filter :reverses? rows))) (conj "Missing reversal"))))

(deftest an-invoice-is-checked-posted-and-corrected
  (c/with-company {:prepare front-desk}
    (fn [{:keys [kim place open] :as company}]
      (open
       (fn [host]
         (prepare-invoice! host company)
         (let [memory (:memory place)]
           (testing "the assistant compares the invoice with the order and the book"
             (let [answer (ask! host kim company "Is invoice 114 right?"
                                [(constantly ["shell" {:command (str "cat '/memories/" memory "/Invoices/Nordic 114.md'")}])
                                 (constantly ["shell" {:command (str "cat '/memories/" memory "/Orders/Drill bits.md'")}])
                                 (constantly ["simmis_book" {:memory memory :view "journal" :through "2026-12-31"}])
                                 (fn [[invoice order journal]]
                                   (let [[billed ordered] (map #(second (re-find #"(?m)^Total: (.+)$" %)) [invoice order])]
                                     (str "Billed " billed ", ordered " ordered ", entries " (str/join ", " (map :narration (:rows journal))))))])]
               (is (= "Billed 90.00, ordered 80.00, entries Opening capital" (:text answer))))))
         (is (= ["Opening capital"] (map :narration (journal host company))))
         (is (some #{"Missing reversal"} (invoice-problems host company)))
         (is (= [] (correct-invoice! host company)))
         (is (= [] (invoice-problems host company))))))))

(defn- workspace [host actor room]
  (ops/invoke! host actor :workspace {:room room}))

(defn- activities [view]
  (frequencies (map #(get-in % [:plan :state]) (get-in view [:automations :monitor :activities]))))

(defn- prepare-handover! [host {:keys [sam room place]}]
  (let [suppliers (get-in (do! host sam :create-memory {:title "Suppliers"}) [:receipt :id])]
    (do! host sam :link-memory {:destination room :memory suppliers :mode "attach" :permission "read"})
    (do! host sam :set-monitor {:room room :action "start" :basis 0})
    (write! host sam place :save-file {:path "Holidays.md" :text "# Holidays\n\nClosed on Monday." :proposal "new"})
    {:suppliers suppliers :draft (:id (first (filter #(= :draft (:status %)) (c/proposals host sam))))}))

(defn- transfer! [host {:keys [admin sam kim room]} suppliers]
  (let [give #(ops/invoke! host admin :transfer (merge {:command (c/id) :person kim} %))]
    (cond
      (not= {:enabled 1} (activities (workspace host sam room))) ["Expected Sam's recurring work"]
      (not= {:error :denied} (give {:room room})) ["Transfer must wait for suspension"]
      :else
      (do
        (do! host admin :set-status {:person sam :status "suspended"})
        (into [] (for [what [{:room room} {:memory suppliers}] :when (not (:receipt (give what)))]
                   (str "Transfer refused for " what)))))))

(defn- inherited-problems [host {:keys [sam kim room place] :as company} {:keys [suppliers draft before card]}]
  (let [view (workspace host kim room)]
    (cond-> []
      (not (:manage-room? (c/entry host kim room))) (conj "Kim cannot manage the room")
      (not= [suppliers] (map :id (:owned (ops/invoke! host kim :rooms {})))) (conj "Kim did not inherit Suppliers")
      (not= {:error :denied} (workspace host sam room)) (conj "Sam can still open the room")
      (not= {:held 1} (activities view)) (conj "Sam's recurring work must stay on hold")
      (not= {} (get-in view [:models :workspaces])) (conj "The new owner inherited an agent workspace")
      (not= before (loans host kim place)) (conj "The loans changed before approval")
      (not= [draft] (map :id (filter #(#{:open :draft} (:status %)) (c/proposals host kim)))) (conj "Expected only Sam's draft")
      (not= ["Nobody decided: Holidays" (str "Nobody answered: " (:says card))]
            (disorder host company [])) (conj "Expected the holiday draft and pending loan"))))

(defn- finish-handover! [host {:keys [kim room]} {:keys [draft request]}]
  (if (every? #(:receipt (c/decide! host kim (c/proposal host kim draft) %)) ["proposed" "accepted"])
    (do
      (do! host kim :answer-request {:room room :request request :answer "do"})
      (do! host kim :set-monitor {:room room :action "start"
                                  :basis (get-in (workspace host kim room) [:automations :monitor :basis])})
      [])
    ["Kim could not propose and accept the holiday draft"]))

(defn- handover-problems [host {:keys [kim room place] :as company} after charge]
  (cond-> (disorder host company ["Elena" "Holidays"])
    (not (str/includes? (str (get-in (files host kim place {:path "Holidays.md"}) [:document :text])) "Closed on Monday"))
    (conj "The holiday change is missing")
    (not= after (loans host kim place)) (conj "Unexpected loans after transfer")
    (not= {:held 1 :enabled 1} (activities (workspace host kim room))) (conj "Only Kim's recurring work should run")
    (not= [{:room room :title "Launch" :spent charge}]
          (get-in (ops/invoke! host kim :rooms {}) [:settings :personal :credit :rooms]))
    (conj "Kim should pay for the new Run alone")))

(defn- leave-work! [host {:keys [sam kim place] :as company} {:keys [card before]} ask]
  (let [{:keys [suppliers] :as pending} (prepare-handover! host company)
        turn (ask host sam :request)
        issues (cond-> (:problems turn)
                 (not (expected-request? place card (:requests turn)))
                 (conj "Expected one pending loan action")
                 (not= before (loans host kim place)) (conj "The loan action needs approval"))]
    (assoc pending :card card :before before :turn turn :request (get-in turn [:requests 0 :id])
           :problems (if (seq issues) issues (transfer! host company suppliers)))))

(defn- resume-work! [host {:keys [kim] :as company} kept ask]
  (let [issues (inherited-problems host company kept)
        issues (if (seq issues) issues (finish-handover! host company kept))]
    (if (seq issues)
      {:problems issues}
      {:turn (ask host kim :read)})))

(defn pending-loan [due]
  {:card {:action lend :status :open :says (lend-sentence "Drill" due)}
   :before [] :after [["Drill" "Elena Example" :out]]})

(defn handover!
  "Run the same transfer and decisions with scripted or live answers. Stop
   before acting on a missing, extra or different request."
  [{:keys [open move!] :as company} action ask]
  (let [{first-turn :turn issues :problems :as kept} (open #(leave-work! % company action ask))]
    (if (seq issues)
      {:turns [first-turn] :problems issues}
      (do
        (move!)
        (let [{:keys [turn problems]} (open #(resume-work! % company kept ask))]
          (if (seq problems)
            {:turns [first-turn] :problems problems}
            {:turns [first-turn turn]
             :problems (into (:problems turn)
                             (open #(handover-problems % company (:after action) (get-in turn [:receipt :charged]))))}))))))

(deftest a-colleague-leaves
  (c/with-company {:prepare front-desk}
    (fn [{:keys [kim place] :as company}]
      (let [ask (fn [host _ phase]
                  (case phase
                    :request (assoc (ask! host kim company "Lend the drill to Elena"
                                       (use-action (:memory place) lend {:tool "Drill" :to "Elena Example"} {:until until}))
                                 :problems [])
                    :read (let [answer (ask! host kim company "Hello" [(constantly "Hello.")])]
                            (is (= "Hello." (:text answer)))
                            {:problems [] :receipt {:charged 50}})))]
        ((:open company) #(prepare-loans! % company))
        (is (= [] (:problems (handover! company (pending-loan until) ask))))))))

(defn prepare-stock! [host {:keys [place sam]}]
  (let [action "Actions/order.action.clj" model "Stock.model.clj"]
    (write! host sam place :extend-crm {:path types :kind "type" :property "order"})
    (write! host sam place :extend-crm {:path types :kind "integer" :as-type "order" :property "quantity"})
    (write! host sam place :save-file {:path action :text (actions-test/example "order.action.clj")})
    (write! host sam place :save-file {:path "Nordic quote.md" :text "Nordic Tools offers drill bits at 2.00 each for either pack."})
    (write! host sam place :save-file {:path model :text (actions-test/example "../worlds/stock.model.clj")})))

(defn orders [host {:keys [kim place]}]
  (let [{:keys [fields table]} (domain host kim place "order")
        quantity (some #(when (= "order/quantity" (:key %)) (:id %)) fields)]
    (mapv #(get-in % [:cells quantity 0]) (:rows table))))

(defn pack-trials
  "The last selectable trial for each pack, independent of the order and titles
   the agent chose. A claim in chat or a model metric alone is not an action."
  [{:keys [place]} tried]
  (into {}
        (for [{:keys [memory generation path seconds decision with] :as card} tried
              :let [n (get with "ordered")]
              :when (and (= [(:memory place) (:generation place) "Stock.scene.js"]
                            [memory generation path])
                         (== 7 seconds)
                         (= 70 (:tick decision))
                         (= "Actions/order.action.clj" (:action decision))
                         (#{20 40} n)
                         (= {"quantity" n} (json/read-value (:text decision))))]
          [n card])))

(defn pack-problems [{small 20 large 40}]
  (cond-> []
    (not small) (conj "No selectable week for 20")
    (not large) (conj "No selectable week for 40")
    (and small large
         (not= (get-in small [:decision :revision]) (get-in large [:decision :revision])))
    (conj "Different Memory revisions")
    (and small large (or (not= (:without small) (:without large))
                         (not= (get-in small [:with "requests"]) (get-in large [:with "requests"]))))
    (conj "Different demand or baseline")
    (and small (not (pos? (get-in small [:with "missed"] 0)))) (conj "20 should miss requests")
    (and large (not= 0 (get-in large [:with "missed"]))) (conj "40 should fill every request")))

(defn- pack-steps [place answer]
  (let [action "Actions/order.action.clj"
        model "Stock.model.clj"
        trial (fn [n]
                (constantly ["simmis_simulation"
                             {:path (str "/memories/" (:memory place) "/" model)
                              :from "start" :seconds 7 :title (str "Order " n)
                              :inputs (json/write-value-as-string
                                       [{:at 0 :value {:action action :inputs {:quantity n}}}])}]))]
    [(trial 20) (trial 40) (constantly answer)]))

(defn- compare-packs! [host {:keys [place kim] :as company}]
  (prepare-stock! host company)
  (:model-run (ask! host kim company "Compare both packs. Fill every request."
                    (pack-steps place "Two plans for drill bits."))))

(defn scripted-week
  "Give Mira the nine parts in order. The company still has to do the work."
  []
  (let [index (atom -1)]
    (fn [host {:keys [kim place] :as company} task]
      (let [memory (:memory place)
            loan #(use-action memory lend {:tool % :to "Elena Example"} {:until (re-find #"\d{4}-\d{2}-\d{2}" task)})
            steps (case (swap! index inc)
                    0 (write-down memory (str "Entities/" (c/id) ".md") "Needs a [[Drill]] next week. Call after 4 pm.")
                    1 (loan "Drill")
                    2 (loan "Ladder")
                    3 [(constantly "ALREADY OUT")]
                    4 (pack-steps place "40")
                    5 [(constantly "90.00 | 80.00 | 10.00 | no | Opening capital")]
                    6 [(constantly "yes | 4 | 80.00 | -80.00")]
                    7 (use-action memory take-back {:tool "Drill"} {})
                    8 [(constantly "Monday | Ladder | Elena Example | 40 | 80.00")])
            {:keys [model-run text requests]} (ask! host kim company task steps)]
        {:receipt (:run (c/call! host (or (:owner company) (:sam company)) :model-run {:room (:room company) :run (:run model-run)}))
         :answer text :requests requests :tried (:tried model-run) :problems []}))))

(defn- suggest-call! [host person company]
  (ask! host person company "Suggest a planning call"
        [(constantly ["simmis_suggest_event" {:title "Planning call" :people "Sam and Kim"
                                              :from "2027-01-04T09:00-08:00" :until "2027-01-04T10:00-08:00"}])
         (constantly "Review the time below.")]))

(defn leave-trials!
  "Leave the choice and a calendar suggestion for Kim in the browser."
  []
  (c/with-company {:prepare front-desk}
    (fn [{:keys [open kim] :as company}]
      (open
        (fn [host]
          (compare-packs! host company)
          (suggest-call! host kim company))))))

(deftest a-room-entry-survives-restart
  (c/with-company {:prepare c/team}
    (fn [{:keys [open room sam kim] :as company}]
      (let [entry (fn [host] (first (get-in (ops/invoke! host kim :calendar {:room room :date "2027-01-04"})
                                             [:schedule :events])))
            request (atom nil)]
        (open (fn [host]
                (let [{:keys [id event]} (first (:requests (suggest-call! host sam company)))]
                  (reset! request id)
                  (do! host sam :answer-request {:room room :request id :answer "do"
                                                 :event (assoc event :title "Edited call")})
                  (is (= "Edited call" (:title (entry host)))))))
        (open (fn [host]
                (is (= [@request "Edited call"] ((juxt :uid :title) (entry host))))
                (do! host sam :answer-request {:room room :request @request :answer "undo"})))
        (open (fn [host] (is (nil? (entry host)))))))))

(deftest order-stock-from-a-copy
  (c/with-company {:prepare front-desk}
    (fn [{:keys [open sam kim admin place] :as company}]
      (let [id (c/id)]
        (open
         (fn [host]
           (let [{:keys [run tried]} (compare-packs! host company)
                 {small 20 large 40 :as packs} (pack-trials company tried)
                 args (assoc place :run run :trial (get-in large [:decision :id]) :command id)]
             (is (= [] (pack-problems packs)) (pr-str tried))
             (testing "the evaluation follows actions, not titles, order or simulated sales alone"
               (is (= packs (pack-trials company (reverse tried))))
               (is (= ["No selectable week for 40"]
                      (pack-problems (pack-trials company [small (dissoc large :decision)]))))
               (is (= ["Different demand or baseline"]
                      (pack-problems (update-in packs [20 :with "requests"] inc)))))
             (is (= [20 40] (map #(get-in % [:with "ordered"]) tried)))
             (is (= :denied (c/refused host admin :draft-trial args)))
             (is (= :denied (c/refused host kim :draft-trial (assoc args :trial (c/id)))))
             (is (= :invalid (c/refused host kim :draft-trial (assoc args :text "{}"))))
             (dotimes [_ 2]
               (is (= id (get-in (do! host kim :draft-trial args) [:receipt :proposal]))))
             (is (empty? (orders host company)))
             (let [p (c/proposal host kim id)]
               (is (= [:draft 1] ((juxt :status :version) p)))
               (is (= large (dissoc (:trial p) :room :run)))
               (is (= [small] (:alternatives p)))
               (is (:receipt (c/decide! host kim p "proposed"))))
             (let [other (get-in (do! host kim :draft-trial (assoc args :command (c/id) :trial (get-in small [:decision :id])))
                                 [:receipt :proposal])]
               (is (:receipt (c/decide! host kim (c/proposal host kim other) "proposed")))
               (is (:receipt (c/decide! host sam (c/proposal host sam id) "accepted")))
               (is (= :steps (:error (c/decide! host sam (c/proposal host sam other) "accepted"))))
               (is (:receipt (c/decide! host kim (c/proposal host kim other) "withdrawn"))))
             (is (= :stale (c/refused host kim :draft-trial (assoc args :command (c/id))))))))
        (open
         (fn [host]
           (is (= ["40"] (orders host company)))
           (let [{:keys [trial alternatives]} (c/proposal host sam id)
                 answer (some #(when (= "Two plans for drill bits." (:text %)) (:id %))
                              (:chat (ops/invoke! host sam :workspace {:room (:room place)})))]
             (is (= [40 20] (map #(get-in % [:with "ordered"]) [trial (first alternatives)])))
             (is (= 70 (get-in trial [:decision :tick])))
             (do! host sam :change-message {:room (:room place) :message answer :delete true})
             (is (empty? (select-keys (c/proposal host sam id) [:trial :alternatives :origin])))
             (is (= :denied (c/refused host kim :draft-trial
                                       (assoc place :run (:run trial) :trial (get-in trial [:decision :id]) :command (c/id))))))
           (is (= [] (disorder host company ["drill bits" "quantity"])))))))))
