(ns is.simm.desktop.view-tools-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.tools :as tools]
            [is.simm.desktop.view-tools :as view-tools]
            [muschel.fs.virtual :as virtual]))

(def guide (:content ((:execute view-tools/tool) {} {})))
(def example (second (re-find #"(?s)```clojure\n(.*?)```" guide)))
(def world "(ns w) (defn init [_] {:n 0 :by 1}) (defn step [s in _] (reduce (fn [s {:keys [value]}] (assoc s :by value)) (update s :n + (:by s)) in)) (defn view [{:keys [n by]}] {:n n :by by :metrics {\"So far\" n}})")

(defn- attempt! [files input]
  (view-tools/register!)
  (let [ctx {:filesystem (virtual/make (update-keys files #(str "/memories/m/" %))) :cwd "/memories/m" :actor :ada
             :tools (tools/normalize-tools #{view-tools/tool-key})}
        {:keys [type content error]} (tools/execute "simmis_view" input ctx)]
    (if (= :success type) (edn/read-string {:default (fn [_ v] v)} content) error)))
(defn- view [code & {:as input}] (attempt! {"a.view.clj" code} (merge {"path" "a.view.clj"} input)))

(deftest the-example-of-the-guide-works
  (let [files {"Sales/pipeline.view.clj" example "Sales/Offers/Boat.md" "---\ntitle: Boat\nstate: Open\nvalue: 900\n---\n\nBlue" "Sales/Offers/Sold.md" "---\ntitle: Sold\nstate: Won\nvalue: 5\n---\n"}
        {:keys [shows problems sources failure]} (attempt! files {"path" "Sales/pipeline.view.clj"})]
    (is (nil? failure)) (is (nil? problems))
    (is (= {"Offers" "2 notes"} sources))
    (is (= [1 900] (map :value (get-in shows [1 1 :items]))))
    (testing "and answers a person"
      (let [{:keys [shows actions]} (attempt! files {"path" "Sales/pipeline.view.clj" "actions" "[{\"enter\": \"Title\", \"value\": \"Ship\"}, {\"enter\": \"Value\", \"value\": 100}, {\"click\": \"Save offer\"}]"})]
        (is (= '{:op app/save! :source "offers" :record {:title "Ship" :value 100 :state "Open"}} (-> actions last :asked-for first)))
        (is (= [2 1000] (map :value (get-in shows [1 1 :items]))) "as if it had been saved"))
      (is (re-find #"disabled" (get-in (attempt! files {"path" "Sales/pipeline.view.clj" "actions" "[{\"click\": \"Save offer\"}]"}) [:failure :message])))
      (is (re-find #"There are: Save offer" (get-in (attempt! files {"path" "Sales/pipeline.view.clj" "actions" "[{\"click\": \"Send\"}]"}) [:failure :message]))))))

(deftest a-view-steers-a-world
  (let [files {"W/n.world.clj" world "W/n.view.clj" "(ns v) (def sources {:w \"n.world.clj\"}) (defn view [{:keys [w past]}] (ui/column (ui/stepper {:label \"By\" :value (:by w 0) :on-change #(app/send! {:value %})}) (ui/chart {:title \"n\" :x (map :second past) :series [{:label \"n\" :values (map #(get-in % [:metrics \"So far\"]) past)}]}) (ui/note (str (:n w)))))"}
        shown #(attempt! files (merge {"path" "W/n.view.clj" "seconds" 10} %))]
    (is (= '[ui/note "100"] (last (:shows (shown {})))))
    (is (= '[ui/note "456"] (last (:shows (shown {"actions" "[{\"enter\": \"By\", \"value\": 5}]"})))) "one second and a tick with 1, then with 5")
    (is (= "There is no file W/m.world.clj" (-> (attempt! {"W/a.view.clj" "(def sources {:w \"m.world.clj\"}) (defn view [_] (ui/note \"a\"))"} {"path" "W/a.view.clj"}) :actions first :failure)))))

(deftest it-says-what-is-wrong
  (is (re-find #"foo.*line 2" (get-in (view "(ns a)\n(defn view [_] (foo))") [:failure :message])))
  (is (= "showing the view before its data has arrived" (get-in (view "(defn view [{:keys [w]}] (el/p (+ 1 w)))") [:failure :while])))
  (is (re-find #"longer than" (get-in (view "(defn view [_] (loop [] (recur)))") [:failure :message])))
  (is (re-find #"not.*allowed|resolve" (get-in (view "(defn view [_] (slurp \"/etc/passwd\"))") [:failure :message])))
  (is (= ["The view shows nothing."] (:problems (view "(defn view [_])"))))
  (let [found (str/join "\n" (:problems (view "(defn view [_] (ui/column (ui/card {:titel \"x\"}) (el/p {:style \"color:red\"} \"x\") (ui/choice {:label \"C\" :value \"c\" :options [\"a\"]}) (ui/chart {:title \"T\" :x [1] :series [{:label \"s\" :values [1 2]}]})))")))]
    (doseq [part ["ui/card does not know :titel" "p does not know :style" "\"C\" has no :on-change" "none of its options" "2 values for 1"]] (is (str/includes? found part) part)))
  (is (= ["save! names \"b\", which is no folder in sources"]
         (-> (view "(defn view [_] (ui/button {:on-click (fn [_] (app/save! :b {}))} \"Go\"))" "actions" "[{\"click\": \"Go\"}]") :actions first :problems)))
  (is (re-find #"no file" (attempt! {} {"path" "a.view.clj"})))
  (is (re-find #"must end" (attempt! {} {"path" "a.md"})))
  (is (re-find #"actions must be" (view "(defn view [_] \"a\")" "actions" "[1]")))
  (is (string? (attempt! {} {"path" "/../../etc/x.view.clj"}))))
