(ns is.simm.desktop.meaning-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [datahike.api :as d]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.meaning :as meaning]
            [is.simm.memory-query :as memory-query]))

(defn- with-memory [f]
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "meaning-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (files/with-store root c/memory f)
         (finally (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))

(defn- save! [conn path text]
  (files/save! conn "owner" {:command (str (random-uuid)) :basis (files/head conn) :path path :text text}))

(defn- ask [conn question name]
  (map (juxt :path :name) (:rows (meaning/answer conn {:question question :name name}))))

(def ^:private price "def price(n):\n    return 2 * n\n\n\ndef tax(n):\n    return n\n")

(deftest code-and-documents-refer-to-each-other
  (with-memory
    (fn [conn]
      (save! conn "shop/price.py" price)
      (save! conn "shop/order.py" "from shop.price import price\n\n\ndef total(items):\n    return sum(price(i) for i in items)\n")
      (save! conn "report.clj" "(ns report)\n\n(defn title [] \"Orders\")\n\n(defn page [] (title))\n\n(defn book [] [(page)])\n")
      (save! conn "doc/prices.md" "# Prices\n\nMade by `shop.price.price`.\n\n# Tax\n\nNone.\n")
      (save! conn "doc/index.md" "# Index\n\nSee [taxes](prices.md#tax).\n")
      (is (= [["shop/price.py" "price"]] (ask conn "definitions" "shop.price.price")))
      (is (= [["doc/prices.md" "Prices"] ["shop/order.py" "total"]]
             (filter second (ask conn "uses" "shop.price.price"))))
      (is (= [["report.clj" "page"]] (ask conn "uses" "report/title")))
      (testing "what a change may affect, also through others"
        (is (= [["page" 1] ["book" 2]]
               (map (juxt :name :distance) (:rows (meaning/answer conn {:question "impact" :name "report/title"}))))))
      (is (= [["doc/index.md" "Index"]] (ask conn "uses" "doc/prices.md#tax")))
      (testing "an answer cites the revision that it is about"
        (let [answer (meaning/answer conn {:question "definitions" :name "report/title" :memory c/memory :generation 3})]
          (is (= (files/head conn) (:revision answer)))
          (is (= (str "simmis:memory/" c/memory "/3/" (:revision answer) "/report.clj") (:citation (first (:rows answer)))))))
      (testing "history has the commits that changed it, the last first"
        (save! conn "shop/price.py" (.replace ^String price "2 * n" "3 * n"))
        (is (= [["def price(n):\n    return 2 * n" "def price(n):\n    return 3 * n"] [nil "def price(n):\n    return 2 * n"]]
               (map (juxt :before :after) (:rows (meaning/answer conn {:question "history" :name "shop.price.price"}))))))
      (testing "one query for code, documents and history"
        (is (= #{["doc/prices.md" "owner"]}
               (d/q '[:find ?path ?author
                      :in $ % ?name
                      :where (used ?name ?path ?form) [?form :code.form/kind :section]
                             (changed ?name ?commit) [?commit :geschichte.commit/author ?author]]
                    @conn memory-query/rules "shop.price.price"))))
      (testing "who changed what a page describes, as in doc/code.md"
        (is (= #{["shop.price.price" "owner"]}
               (d/q '[:find ?name ?author
                      :in $ % ?page
                      :where [?file :code.file/path ?page] [?file :code.file/forms ?section]
                             [?section :code.form/uses ?name]
                             (defined ?name ?path ?form) [?form :code.form/kind :function]
                             (changed ?name ?commit) [?commit :geschichte.commit/author ?author]]
                    @conn memory-query/rules "doc/prices.md"))))
      (is (thrown? clojure.lang.ExceptionInfo (meaning/answer conn {:question "other" :name "a"})))
      (is (thrown? clojure.lang.ExceptionInfo (meaning/answer conn {:question "uses" :name " "}))))))

(deftest names-follow-the-settings-of-a-project
  (with-memory
    (fn [conn]
      (save! conn "app/src/model.ts" "export function load() { return 1 }\n")
      (save! conn "app/src/page.ts" "import { load } from '@/model'\nexport const page = () => load()\n")
      (is (empty? (ask conn "uses" "app/src/model.load")))
      (save! conn "app/tsconfig.json" "{\"compilerOptions\": {\"baseUrl\": \".\", \"paths\": {\"@/*\": [\"./src/*\"]}}}")
      (is (some #{["app/src/page.ts" "page"]} (ask conn "uses" "app/src/model.load"))))))

(deftest what-a-change-affects
  (with-memory
    (fn [conn]
      (save! conn "shop/price.py" price)
      (save! conn "shop/order.py" "from shop.price import price, tax\n\n\ndef total(n):\n    return price(n)\n\n\ndef vat(n):\n    return tax(n)\n")
      (save! conn "doc/prices.md" "# Prices\n\nMade by `shop.price.price`.\n")
      (let [readers (meaning/index! conn)
            bytes #(some-> ^String % (.getBytes "UTF-8"))
            effects (fn [after]
                      (meaning/effects conn (meaning/compare-files readers [["shop/price.py" (bytes price) (bytes after)]])))
            found (effects "def price(n):\n    return 3 * n\n\n\ndef twice(n):\n    return 2 * price(n)\n")]
        (is (= {"shop/price.py" {:changes [{:kind :function :name "price" :change :edited}
                                           {:kind :function :name "twice" :change :added}
                                           {:kind :function :name "tax" :change :removed}]
                                 :affected []}}
               (:files found)))
        (is (= [["shop/order.py" "vat" true ["tax"]] ["doc/prices.md" "Prices" nil ["price"]] ["shop/order.py" "total" nil ["price"]]]
               (for [{:keys [path name gone? of]} (:uses found) :when name] [path name gone? (map :name of)])))
        (is (false? (:more? found)))
        (testing "a removed file"
          (is (= #{"price" "tax"} (into #{} (comp (filter :gone?) (mapcat :of) (keep :name)) (:uses (effects nil))))))))))
