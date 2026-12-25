(ns is.simm.desktop.search-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.search :as search]))

(deftest authorized-sources-and-coverage
  (let [m {:id "notes" :title "Notebook" :generation 3}
        roster {:directory [{:id "team" :title "Team" :memories [m]}
                            {:id "studio" :title "Studio" :run-history? true
                             :memories [(assoc m :native? true)]}]}
        reads (atom [])
        find! #(search/page roster {:query %}
                 (fn [id messages? runs? _ _] (swap! reads conj [id messages? runs?]) {})
                 (fn [scope terms] (swap! reads conj [(:room scope) terms]) {:unavailable? true}))]
    (is (:unavailable? (first (:groups (find! "type:file note")))))
    (is (= [["studio" ["note"]]] @reads))
    (reset! reads [])
    (find! "in:team type:file note")
    (is (= [["team" ["note"]]] @reads))
    (reset! reads [])
    (find! "from:@mira")
    (is (= [["team" true nil] ["studio" true true]] @reads))
    (is (thrown? clojure.lang.ExceptionInfo (find! "type:file from:mira")))
    (is (thrown? clojure.lang.ExceptionInfo (find! "type:unknown words")))
    (is (thrown? clojure.lang.ExceptionInfo (find! "in:studio")))))

(deftest pagination
  (let [roster {:directory (mapv #(hash-map :id (str %) :title "Team") (range 9))}
        page #(search/page roster {:query "type:room team" :offset %} nil nil)]
    (is (= 8 (:next (page 0))))
    (is (= ["8"] (mapv :id (:groups (page 8)))))
    (is (nil? (:next (page 8))))))

(deftest proposals-in-their-rooms
  (let [row {:id "p" :memory "notes" :room "team" :title "Fix the invoice" :agent "mira" :author-name "Ada" :paths ["Invoice.md"]}
        roster {:directory [{:id "team" :title "Team"} {:id "studio" :title "Studio"}]
                :proposals [row (assoc row :id "q" :room "elsewhere") (dissoc row :room)]}
        find! (fn [query] (mapv (comp (partial mapv :id) :proposals)
                                (:groups (search/page roster {:query query} (constantly {}) nil))))]
    (doseq [query ["invoice" "fix type:proposal" "mira" "ada" "from:mira" "type:proposal from:@ada"]]
      (is (= [["p"] []] (find! query)) query))
    (is (= [[] []] (find! "from:someone")))
    (is (= [[] []] (find! "contract")))))
