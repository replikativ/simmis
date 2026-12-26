(ns is.simm.desktop.actions-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.actions :as actions]
            [is.simm.desktop.arrange :as arrange]
            [is.simm.desktop.block-editor :as block]
            [is.simm.desktop.collections :as coll]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [geschichte.repo :as repo]
            [jsonista.core :as json])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time LocalDate ZoneOffset]))

(def ^:private schema "Schema/managed.edn")
(def ^:private today (LocalDate/now ZoneOffset/UTC))

(defn- example [name]
  (slurp (first (filter #(.exists (io/file %)) (map #(str % "examples/actions/" name) ["" "../"])))))

(defn- with-shed
  "A Memory with two tools, a member and the example actions."
  [f]
  (let [root (.toFile (Files/createTempDirectory "actions" (make-array FileAttribute 0)))]
    (try
      (files/with-store root c/memory
        (fn [conn]
          (let [command #(hash-map :command (str (random-uuid)) :memory c/memory :generation 1 :basis (files/head conn))
                write! #(coll/write! conn "ana" (merge (command) {:path schema} %))
                save! #(files/save! conn "ana" (merge (command) {:path %1 :text %2}))
                domain #(get-in (coll/browse conn (merge {:path schema} %)) [:document :domain])]
            (doseq [[property kind as-type more]
                    [["person" "type"] ["name" "text" "person"] ["member" "type" "person"] ["tool" "type"] ["price" "decimal" "tool"]
                     ["power-tool" "type" "tool"] ["tags" "text" "tool"] ["loan" "type"] ["tool" "ref" "loan" {:target "tool"}]
                     ["to" "ref" "loan" {:target "member"}] ["from" "date" "loan"] ["until" "date" "loan"] ["returned" "date" "loan"]]]
              (write! (merge {:op :extend-crm :property property :kind kind} (when as-type {:as-type as-type}) more)))
            (let [ids (into {} (map (juxt :key :id)) (:fields (domain {})))
                  page! (fn [path roles values]
                          (save! path "Kept in the shed.\n")
                          (write! {:op :save-entity :path path :text (json/write-value-as-string {:roles roles :values (update-keys values ids)})})
                          (get-in (block/browse conn {:path path}) [:document :typed :record :id]))
                  drill (page! "Tools/Drill.md" ["power-tool"] {"tool/price" "4.50"})
                  ladder (page! "Tools/Ladder.md" ["tool"] {})
                  ana (page! "People/Ana.md" ["member"] {"person/name" "Ana"})]
              (save! "Actions/lend.action.clj" (example "lend.action.clj"))
              (save! "Actions/return.action.clj" (example "return.action.clj"))
              (f {:conn conn :command command :save! save! :ids ids :drill drill :ladder ladder :ana ana
                  :run! (fn [action inputs & [more]]
                          (try (actions/run! conn "ana" (merge (command) {:op :run-action :action (str "Actions/" action ".action.clj")
                                                                          :text (json/write-value-as-string inputs) :today (str today)} more))
                               (catch clojure.lang.ExceptionInfo e (or (:problem (ex-data e)) (:reason (ex-data e)) (throw e)))))
                  :rows #(mapv (fn [row] (update-vals (update-keys (:cells row) (into {} (map (fn [[k id]] [id k])) ids))
                                                      (partial mapv (fn [v] (or (:title v) v)))))
                               (get-in (domain {:as-type %}) [:table :rows]))})))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f))))))

(deftest lending-a-tool
  (with-shed
    (fn [{:keys [conn command drill ladder ana run! rows]}]
      (let [until (.plusDays today 5) late (str (.minusDays today 3))
            lend #(merge {:tool drill :to ana :until (str until)} %)
            offer (fn [path] (get-in (actions/offer conn (block/browse conn {:path path})) [:document :actions]))]
        (testing "where it is offered"
          (is (= [["Lend a tool" "Lend"] ["Take a tool back" "Take back"]] (mapv (juxt :title :button) (offer "Tools/Drill.md"))))
          (is (nil? (offer "People/Ana.md")))
          (let [[tool to until] (:inputs (first (offer "Tools/Drill.md")))]
            (is (= [drill [{:id drill :title "Drill"}]] ((juxt :value :targets) tool)))
            (is (= [nil [{:id ana :title "Ana"}] true] ((juxt :value :targets :required) to)))
            (is (= ["date" "Until"] ((juxt :kind :label) until)))))
        (testing "what the rules or the types refuse changes nothing"
          (let [head (files/head conn)]
            (is (= "It is not on loan." (run! "return" {:tool drill})))
            (is (= "The return date has passed." (run! "lend" (lend {:until late}))))
            (is (= "Until is missing." (run! "lend" (lend {:until ""}))))
            (is (= "Until is not a valid date." (run! "lend" (lend {:until "tomorrow"}))))
            (is (= "To is not a page of the type member." (run! "lend" (lend {:to ladder}))))
            (is (= :invalid (run! "lend" (lend {:price "3"}))))
            (is (= :invalid (run! "lend" (lend {}) {:today "2020-01-01"})))
            (is (= :missing (run! "borrow" {})))
            (is (= :invalid (run! "lend" {} {:action "Tools/Drill.md"})))
            (is (= head (files/head conn)))))
        (testing "done, once, and in the history"
          (let [cmd (command) done (run! "lend" (lend {}) cmd)
                day (.format until (java.time.format.DateTimeFormatter/ofPattern (if (= (.getYear until) (.getYear today)) "d MMMM" "d MMMM yyyy") java.util.Locale/ENGLISH))
                loan {"loan/tool" ["Drill"] "loan/to" ["Ana"] "loan/from" [(str today)] "loan/until" [(str until)] "loan/returned" []}]
            (is (= (str "Lent Drill to Ana until " day) (:said done)))
            (is (= [loan] (rows "loan")))
            (is (= done (run! "lend" (lend {}) cmd)) "asked twice")
            (is (= :conflict (run! "lend" (lend {:tool ladder}) cmd)))
            (is (= "It is already on loan." (run! "lend" (lend {}))))
            (let [message (:geschichte.commit/message (repo/commit-by-id conn (parse-uuid (get-in done [:receipt :revision]))))]
              (is (str/starts-with? message (str (:said done) "\n\nAction: Actions/lend.action.clj\nInputs: {:to #uuid"))))
            (is (= "Took Drill back" (:said (run! "return" {:tool drill}))))
            (is (= [(assoc loan "loan/returned" [(str today)])] (rows "loan")))
            (testing "undo takes back the last step, and never what came after it"
              (let [undo #(try (:receipt (arrange/write! conn "ana" (merge (command) {:op :arrange-files :kind "undo" :revision %})))
                               (catch clojure.lang.ExceptionInfo e (:reason (ex-data e))))
                    returned (files/head conn)]
                (is (= :changed-since (undo (get-in done [:receipt :revision]))))
                (is (map? (undo returned)))
                (is (= [loan] (rows "loan")))
                (let [other (run! "lend" (lend {:tool ladder}))]
                  (is (= 2 (count (rows "loan"))))
                  (is (map? (undo (get-in other [:receipt :revision]))))
                  (is (= [loan] (rows "loan"))))))))))))

(deftest rules-that-somebody-wrote
  (with-shed
    (fn [{:keys [conn command save! drill ana run! rows]}]
      (let [write! (fn [action & body]
                     (save! "Actions/try.action.clj" (str "(ns shed.try)\n(def action " (pr-str (merge {:title "Try" :on :tool :inputs [[:tool :tool]] :says "Try {tool}"} action))
                                                          ")\n" (str/join "\n" body))))
            attempt (fn [action & body] (apply write! action body) (run! "try" {:tool drill}))
            shown #(get-in (actions/offer conn (block/browse conn {:path "Actions/try.action.clj"})) [:document :action])
            changes #(str "(defn changes [{:keys [rows row today]} {:keys [tool]}] " % ")")]
        (testing "it reads and writes with the names of the schema"
          (is (= "Try Drill" (:said (attempt {} (changes "[[:set tool {:price (+ 1 (:price (row tool)))}]]")))))
          (is (= [["5.50"] []] (sort-by empty? (map #(% "tool/price") (rows "tool")))))
          (is (:said (attempt {} (changes "[[:set tool {:tool/price 3 :tags nil}]]"))))
          (is (:said (attempt {} (changes "(for [t (rows :tool)] [:set (:id t) {:tags (:title t)}])"))))
          (is (= #{["Drill"] ["Ladder"]} (set (map #(% "tool/tags") (rows "tool")))))
          (is (= {:title "Try" :on ["tool"] :inputs ["Tool"] :says "Try {tool}"} (shown))))
        (testing "an optional input and choices"
          (write! {:inputs [[:tool :tool] [:state ["Good" "Worn"]] [:note :text :optional]] :says "{state}, {note}"}
                  "(defn changes [_ {:keys [tool state note]}] [[:set tool {:tags (str state note)}]])")
          (is (= "Worn, —" (:said (run! "try" {:tool drill :state "Worn"}))))
          (is (= "State is not a valid choice." (run! "try" {:tool drill :state "Lost"}))))
        (testing "what goes wrong is told in words"
          (let [head (atom nil)]
            (doseq [[expected action & body]
                    [["There is no type or kind of value called boat." {:inputs [[:tool :boat]]} (changes "[]")]
                     ["There is no type called boat." {:on :boat} (changes "[]")]
                     ["An action needs a function called changes." {}]
                     ["There is nothing to change." {} (changes "[]")]
                     ["There is no property called :colour here." {} (changes "[[:set tool {:colour \"red\"}]]")]
                     ["The action gives tool/price a value it cannot have." {} (changes "[[:set tool {:price \"cheap\"}]]")]
                     ["The action changes a page that is not there." {} (changes "[[:set #uuid \"00000000-0000-4000-8000-000000000001\" {:price 1M}]]")]
                     ["A change is written as [:create type properties] or [:set page properties], not [:drop 1]" {} (changes "[[:drop 1]]")]
                     ["This action changes too much at once." {} (changes "(for [_ (range)] [:create :loan {}])")]
                     ["There is no type called :boat." {} (changes "(rows :boat)")]
                     ["The rules of this action take too long." {} (changes "(loop [] (recur))")]
                     ["The rules of this action take too long." {} "(def x ((fn f [] (f (lazy-seq [])))))"]
                     ["This kind of action, :later, cannot run yet." {:way :later} (changes "[]")]]]
              (is (str/starts-with? (str (apply attempt action body)) (if (str/includes? (str body) "fn f") "The rules of this action" expected)) (str body))
              (when-let [prior @head] (is (not= prior (files/head conn)) "only the file itself was saved"))
              (reset! head (files/head conn)))
            (doseq [text ["(def action" "42" "(System/exit 1)" "(slurp \"/etc/passwd\")" "(require '[clojure.java.io])" "(def action {:title \"x\"})"]]
              (save! "Actions/try.action.clj" text)
              (is (string? (:problem (shown))) text)
              (is (string? (run! "try" {:tool drill})) text))
            (is (= 2 (count (get-in (actions/offer conn (block/browse conn {:path "Tools/Drill.md"})) [:document :actions]))) "the others still work")))
        (testing "rules that changed since somebody read them do not run"
          (write! {} (changes "[[:set tool {:price 1M}]]"))
          (let [before (command)]
            (write! {} (changes "[[:set tool {:price 100M}]]"))
            (is (= :stale (run! "try" {:tool drill} before)))))
        (is (empty? (rows "loan")))
        (is (= "To is missing." (run! "lend" {:tool drill})))
        (is (:said (run! "lend" {:tool drill :to ana :until (str today)})))))))
