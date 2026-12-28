(ns is.simm.desktop.proposal-checks-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.desktop.proposal-checks :as checks]))

(defn- reader [files]
  (fn [path] (some-> ^String (files path) (.getBytes "UTF-8"))))

(defn- check [main merged]
  (some-> (checks/evaluate main merged nil) :results first))

(def suite
  {checks/settings "{:sci [price-test]}"
   "test/price_test.clj" "(ns price-test (:require [price] [clojure.test :refer [deftest is]]))
                         (deftest rounding (is (= 3 (price/round 2.6))))"})

(deftest settings-are-explicit
  (is (nil? (check (reader {}) #(throw (AssertionError. %)))))
  (doseq [settings ["garbage" "{}" "{:sci []}" "{:sci [x x]}" "{:sci [x]} {}"
                    "{:sci [../x]}" "{:sci [(println 1)]}" "{:sci [x] :extra true}"]]
    (is (= :invalid (:status (check (reader {checks/settings settings}) (reader {})))) settings)))

(deftest independent-suites
  (let [run #(check (reader suite) (reader {"src/price.clj" %}))]
    (is (= :passed (:status (run "(ns price) (defn round [x] (Math/round x))"))))
    (is (= :error (:status (run "(ns price)"))) "no stale Vars from the previous run")
    (is (= :error (:status (run "(ns price (:require [simmis.memory]))"))))
    (is (= :failed (:status (run "(ns price) (defn round [x] (int x))"))))
    (is (= :failed (:status (run "(ns price) (defn round [_] (throw (ex-info \"oops\" {})))"))))
    (testing "each required namespace must exercise at least one assertion"
      (is (= :failed (:status (check
                               (reader (assoc suite checks/settings "{:sci [price-test empty-test]}"
                                              "test/empty_test.clj" "(ns empty-test)"))
                               (reader {"src/price.clj" "(ns price) (defn round [_] 3)"}))))))))

(deftest a-caught-resource-error-cannot-pass
  (let [main (reader {checks/settings "{:sci [limit-test]}"
                      "test/limit_test.clj"
                      "(ns limit-test (:require [clojure.test :refer [deftest is]]))
                       (defn step [i] (inc i))
                       (deftest catches
                         (is (thrown? clojure.lang.ExceptionInfo (dotimes [i 20000] (step i)))))"})
        result (with-redefs-fn {#'checks/allocation-mib 1} #(check main (reader {})))]
    (is (= :error (:status result)))
    (is (re-find #"cumulative allocations" (:report result)))))

(deftest named-checks
  (let [version (fn [src] {:files {"x.clj" src} :read (constantly (.getBytes ^String src "UTF-8"))})
        views (delay [(version "(ns x)") (version "(ns x) (inc 1 2)")])
        run (fn [required attempts input]
              (checks/evaluate
               (reader {checks/settings
                        (pr-str {:checks {:lint {:runner :clj-kondo :required required}}
                                 :repair {:automatic true :max-attempts attempts}})})
               (reader {}) input))
        advisory (run false 1 views)
        required (run :errors 2 views)]
    (is (= :failed (get-in advisory [:results 0 :status])))
    (is (nil? (:failure advisory)))
    (is (= :failed (get-in required [:failure :status])))
    (is (= 2 (:attempts required)))
    (is (= :invalid (get-in (run :errors 3 views) [:failure :status])))
    (let [unavailable (run :errors 1 (delay (throw (ex-info "unreadable" {}))))]
      (is (= :error (get-in unavailable [:failure :status])))
      (is (nil? (:attempts unavailable))))))

(deftest resource-errors-take-priority
  (let [config "{:checks {:a {:runner :clj-kondo :required :errors}
                           :b {:runner :sci :required true :namespaces [price-test]}}
                 :repair {:automatic true :max-attempts 1}}"
        result (with-redefs-fn {#'checks/run-suite (fn [& _] {:status :timeout :report "Time limit"})
                                #'checks/static-result (fn [& _] {:status :failed})}
                 #(checks/evaluate (reader {checks/settings config}) (reader {}) nil))]
    (is (= :timeout (get-in result [:failure :status])))
    (is (nil? (:attempts result)))))

(deftest machine-policy
  (let [spec {:runner :machine :required true :command ["python" "-m" "unittest"]}
        view (delay [nil {:files {"src/value" 1} :read (reader {"src/value" "42"})}])
        evaluate (fn [spec checker]
                   (checks/evaluate (reader {checks/settings (pr-str {:checks {:unit spec}
                                                                      :repair {:automatic true :max-attempts 1}})})
                                    (reader {}) view checker))
        roots (atom [])
        machine (fn [exit]
                  {:programs #{"python"}
                   :once (fn [kit]
                           (is (= "python" kit))
                           (fn [{:keys [binds dir env timeout-ms err]} argv]
                             (let [[[root target]] binds]
                               (swap! roots conj root)
                               (is (= ["42" "/project" "/project"] [(slurp (str root "/src/value")) dir target]))
                               (is (= ["/usr/bin/python3" "-m" "unittest"] argv))
                               (is (= 30000 timeout-ms))
                               (is (nil? (get env "HTTPS_PROXY")))
                               (.write err (.getBytes ^String (apply str (repeat 5000 "x")) "UTF-8"))
                               exit)))})]
    (doseq [bad [(assoc spec :command ["sh" "-c" "false"]) (assoc spec :command "python")
                 (assoc spec :command []) (assoc spec :command ["node" nil])
                 (assoc spec :timeout-ms 0) (assoc spec :timeout-ms 60001)
                 (assoc spec :env {"PATH" "."}) (dissoc spec :required)]]
      (is (= :invalid (get-in (evaluate bad nil) [:failure :status]))))
    (is (= :unavailable (get-in (evaluate spec nil) [:failure :status])))
    (is (nil? (:failure (evaluate (assoc spec :required false) nil))))
    (is (= :pending (get-in (evaluate spec (assoc (machine 0) :preview? true)) [:results 0 :status])))
    (is (empty? @roots))
    (let [failed (evaluate spec (machine 3))]
      (is (= 1 (:attempts failed)))
      (is (= 4096 (count (get-in failed [:failure :report])))))
    (doseq [[exit status] [[0 :passed] [124 :timeout] [137 :error] [122 :error] [127 :error]]]
      (let [r (evaluate spec (machine exit))]
        (is (= status (get-in r [:results 0 :status])))
        (is (nil? (:attempts r)))))
    (is (apply distinct? @roots))
    (is (not-any? #(.exists (java.io.File. ^String %)) @roots))))
