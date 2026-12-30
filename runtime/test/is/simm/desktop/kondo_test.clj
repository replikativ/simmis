(ns is.simm.desktop.kondo-test
  (:require [clojure.test :refer [deftest is]]
            [is.simm.desktop.kondo :as kondo]
            [is.simm.desktop.library :as library]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.desktop.memory-query :as memory]
            [dvergr.sandbox :as sandbox]))

(defn- version [source]
  (let [files {"src/shop.clj" "(ns shop) (defn total [n] (inc n))"
               "src/report.clj" (str "(ns report (:require [shop] [simmis.office :as office]))\n" source)}]
    {:files files :read #(some-> ^String (get files %) (.getBytes "UTF-8"))}))

(deftest cross-file-and-sandbox-errors
  (let [before (version "(shop/total)")
        after (version "(office/macros [])\n(shop/total)\n(office/macors [])\n(office/macros)\n(shop/total)")
        errors (:rows (kondo/compare-versions before after))]
    (is (= [[4 :unresolved-var] [5 :invalid-arity] [6 :invalid-arity]]
           (mapv (juxt :line :type) errors)))
    (is (= errors (get-in (meaning/findings [before after]) [:lint :rows])))))

(deftest independent-analyzers
  (let [before (version "(shop/total 1)")
        after (version "(shop/total)")
        bad (fn [v] (assoc v :files (assoc (:files v) "lesart.edn" "{:without 3}")
                              :read #(if (= "lesart.edn" %) (.getBytes "{:without 3}") ((:read v) %))))
        found (meaning/findings [(bad before) after])]
    (is (= :settings (:refused found)))
    (is (= :invalid-arity (get-in found [:lint :rows 0 :type]))))
  (let [before (version "(shop/total 2)")
        after (version "(defn show [{:keys [params]}] (slurp (:file params)))")
        found (with-redefs [kondo/compare-versions (fn [_ _] {:refused :too-much})]
                (meaning/findings [before after]))]
    (is (= :too-much (get-in found [:lint :refused])))
    (is (some #(= :path-from-outside (:check %)) (:rows found))))
  (is (= :too-much (:refused (kondo/compare-versions
                              {:files (zipmap (map #(str % ".clj") (range 501)) (repeat true))}
                              {})))))

(deftest lint-in-sci
  (let [ctx (sandbox/create-base-ctx)
        _ (memory/inject! ctx nil)
        result (sandbox/eval-code ctx "(require '[simmis.memory :as mem])
                                     (mem/lint {\"src/a.clj\" \"(ns a) (inc)\"})")]
    (is (= :invalid-arity (get-in result [:value :rows 0 :type])) (pr-str result)))
  (is (= :invalid (:refused (kondo/lint {"src/shop.clj" nil}))))
  (is (some #(= :warning (:level %)) (:rows (kondo/lint {"a.clj" "(ns a) (defn f [x] 1)"})))))

(deftest texture-sheet-signature-in-a-recipe
  (let [source "(ns panels (:require [simmis.art :as art]))
                (art/sheet 8 8 1 [[\"side\" []]])
                (art/sheet 8 8 1 [[\"side\" []]] {})
                (art/inspect (:png (art/compose 4 4 [] {})))
                (art/sheet 8 8 [])"]
    (is (= [[5 :invalid-arity]]
           (mapv (juxt :line :type) (:rows (kondo/lint {"panels.clj" source})))))))

(deftest an-agent-can-discover-the-injected-signatures
  (let [ctx (sandbox/create-base-ctx)
        _ (memory/inject! ctx nil)
        _ (library/inject! ctx nil)
        signatures #(-> (sandbox/ns-overview-data ctx :only %) first :sigs)]
    (is (= '([ids f]) (get-in (signatures 'simmis.memory) ["with-sources" :arglists])))
    (is (= '([memory name]) (get-in (signatures 'simmis.memory) ["history" :arglists])))
    (is (= '([raw]) (get-in (signatures 'simmis.office) ["workbook" :arglists])))
    (is (some #{'[w h columns tiles]} (get-in (signatures 'simmis.art) ["sheet" :arglists])))
    (is (= '([raw quality]) (get-in (signatures 'simmis.art) ["jpeg" :arglists])))
    (is (= '([rules code options]) (get-in (signatures 'simmis.scene) ["render" :arglists])))
    (is (= '([code source]) (get-in (signatures 'simmis.scene) ["assets" :arglists])))
    (is (= '([code]) (get-in (signatures 'simmis.camera) ["asset-plan" :arglists])))
    (is (= '([code frames options]) (get-in (signatures 'simmis.camera) ["draw" :arglists])))
    (is (= '([]) (get-in (signatures 'simmis.machine) ["status" :arglists])))
    (is (re-find #"run" (sandbox/ns-doc-md ctx 'simmis.programs)))
    (is (= '([handle folder base paths]) (get-in (signatures 'simmis.review) ["prepare!" :arglists])))
    (is (= '([model]) (get-in (signatures 'simmis.runs) ["call-reserve" :arglists])))
    (is (= {:status :unavailable}
           (:value (sandbox/eval-code ctx "(require '[simmis.programs :as p])
                                           (p/run {:dir \"/memories/id\" :argv [\"echo\"]})"))))
    (is (re-find #"with-sources ids f" (sandbox/ns-doc-md ctx 'simmis.memory)))))

(deftest lint-the-same-library-that-runs-in-sci
  (let [source "(ns coast.review (:require [simmis.library :as lib] [simmis.scene :as scene]
                                          [simmis.simulation :as sim] [simmis.camera :as camera] [simmis.programs] [simmis.machine]))
                (lib/source) (lib/source 'simmis.scene)
                (camera/draw \"code\" (:frames (sim/trial \"rules\" {})) {})
                (scene/render \"rules\" \"code\" {})
                (scene/render \"rules\" {})
                (camera/draw [])
                (sim/trial \"rules\")
                (lib/source 'a 'b)
                (simmis.programs/run {})
                (simmis.programs/manifest \"dir\" [])
                (simmis.machine/status)
                (simmis.programs/run)
                (simmis.machine/fingerprint)"]
    (is (= [[6 :invalid-arity] [7 :invalid-arity] [8 :invalid-arity] [9 :invalid-arity]
            [13 :invalid-arity] [14 :invalid-arity]]
           (mapv (juxt :line :type) (:rows (kondo/lint {"coast/review.clj" source})))))))
