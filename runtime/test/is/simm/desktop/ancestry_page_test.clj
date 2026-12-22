(ns is.simm.desktop.ancestry-page-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [datahike.api :as d]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.ledger :as ledger]
            [is.simm.desktop.operations :as ops]))

(defn- publish-graph! [conn n]
  ;; The merge reaches commit 10 directly and through a >100 commit arm.
  (let [ids (vec (repeatedly n random-uuid))
        ref (repo/current-ref conn)]
    (d/transact conn
      (conj (mapv (fn [i]
                    (cond-> {:db/id (- -1 i) :geschichte.commit/id (ids i)
                             :geschichte.commit/message (str "Commit " i)
                             :geschichte.commit/time (java.util.Date.)}
                      (pos? i) (assoc :geschichte.commit/parents
                                      (cond-> [(- i)] (= i (dec n)) (conj -11)))))
                  (range n))
            {:geschichte.ref/name ref :geschichte.ref/target (- n)}))
    (mapv str ids)))

(deftest independent-history-windows
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "ancestry" (make-array java.nio.file.attribute.FileAttribute 0)))
        owner (str (random-uuid)) peer (str (random-uuid))]
    (try
      (ledger/with-studio dir
        (fn [room]
          (ops/with-workspace room nil owner {owner "Owner" peer "Reader"} nil (constantly nil)
            (fn [desk]
              (files/with-store dir "team"
                (fn [conn]
                  (let [ids (publish-graph! conn 252)
                        expected (mapv (comp str :geschichte.commit/id) (repo/log conn {:limit 300}))
                        host (assoc desk :studio desk :file-conn (constantly conn))
                        args {:room "team" :memory "team" :generation 1}
                        fetch #(ops/invoke! host owner :file-history (cond-> args % (assoc :page %)))
                        reviews (vec (repeatedly 205 #(str (random-uuid))))
                        denied (atom #{})]
                    (swap! (:state host) assoc-in [:memory-reviews "team"] reviews)
                    (with-redefs [ops/review-summary (fn [_ _ _ _ id] (when-not (@denied id) {:review id}))]
                      (let [a (fetch nil) page (:older-commits a)]
                        (is (string? page) (pr-str (keys a)))
                        (is (= (select-keys a [:page :older-commits]) (select-keys (fetch nil) [:page :older-commits])))
                        (is (= :stale (:error (ops/invoke! host peer :file-history (assoc args :page page)))))
                        (is (= :stale (:error (fetch (str (random-uuid))))))
                        (is (= :stale (:error (ops/invoke! host owner :file-history (assoc args :page page :generation 9)))))
                        (let [tip (random-uuid)]
                          (d/transact conn [{:db/id -1 :geschichte.commit/id tip :geschichte.commit/time (java.util.Date.)
                                             :geschichte.commit/parents [[:geschichte.commit/id (parse-uuid (peek ids))]]}
                                            {:geschichte.ref/name (repo/current-ref conn) :geschichte.ref/target -1}])
                          (let [b (fetch page) c (fetch (:older-commits b))
                                full (mapv :revision (mapcat :history [a b c]))]
                            (is (= [100 100 52] (mapv (comp count :history) [a b c])))
                            (is (= expected full))
                            (is (= (set ids) (set full)))
                            (is (nil? (:older-commits c)))
                            (is (= (peek ids) (:revision b) (:revision c)))
                            (is (= (str tip) (:latest b) (:revision (fetch nil))))
                            (is (= (:history a) (:history (fetch (:page a)))))
                            (is (= (:forks a) (:forks b)))))
                        (swap! denied conj (reviews 101))
                        (let [b (fetch (:older-proposals a)) c (fetch (:older-proposals b))]
                          (is (= (:history a) (:history b) (:history c)))
                          (is (= (remove @denied reviews) (map :review (mapcat :forks [a b c]))))
                          (is (nil? (:older-proposals c))))
                        (reset! (:history-pages host) [])
                        (is (= :stale (:error (fetch page)))))))))))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file true))))))

(deftest indexed-changes-match-logical-trees
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "changes" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (files/with-store dir "team"
        (fn [conn]
          (let [write! #(repo/write! conn %1 (.getBytes ^String %2 "UTF-8"))
                save! #(do (repo/stage-all! conn) (repo/commit! conn {:message "save"}) (files/head conn))]
            (doseq [path ["Same.md" "Revert.md" "Remove.md" "Change.md"]] (write! path "Original"))
            (let [base (save!)]
              (write! "Revert.md" "Draft")
              (save!)
              (write! "Revert.md" "Original")
              (repo/remove! conn "Remove.md")
              (write! "Add.md" "Added")
              (write! "Change.md" "Modified")
              (let [tip (save!)
                    expected (mapv :path (repo/changes conn (parse-uuid base) (parse-uuid tip)))]
                (is (= ["Add.md" "Change.md" "Remove.md"] expected))
                (write! "Uncommitted.md" "ignored")
                (repo/stage-all! conn)
                (with-redefs [repo/tree-at (fn [& _] (throw (AssertionError. "full tree")))]
                  (is (= expected (files/changed-paths conn base conn tip)))
                  (is (= [] (files/changed-paths conn tip conn tip)))))))))
      (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file true))))))
