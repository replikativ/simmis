(ns is.simm.desktop.view-test
  (:require [clojure.test :refer [deftest is testing]]
            [is.simm.view.entered :as entered]
            [is.simm.view.page :as page]
            [is.simm.view.program :as program]
            [is.simm.view.records :as records]))

(defn- tree [value] ["div" {} ["text" ["ui/field" {:value value :on-change {:handler "a"}} []]]])
(defn- entry [value n at] {"a" {:entered (str value) :value value :n n :at at}})
(defn- kept [entries value seen now] (get-in (entered/settle entries (tree value) seen now) ["a" :entered]))

(deftest entries-wait-for-an-answer
  (testing "before the code has seen it, whatever it shows"
    (is (= "Nor" (kept (entry "Nor" 3 0) "N" 2 5000))))
  (testing "a value that comes back from the server later"
    (is (= "5" (kept (entry 5 3 0) 4 3 400)))
    (is (nil? (kept (entry 5 3 0) 4 3 1000)) "or never does"))
  (testing "the way it was written stays"
    (is (= "1.50" (kept {"a" {:entered "1.50" :value 1.5 :n 1 :at 0}} 1.5 1 90000))))
  (testing "a form that is cleared after saving is empty at once"
    (is (nil? (kept (entered/settle (entry "Nor" 3 0) (tree "Nor") 3 10) "" 4 20)))))

(def counter
  "(ns a) (def sources {:notes \"Notes\"}) (def n (atom 0))
   (defn view [{:keys [notes]}]
     (el/div (when (> @n 1) (el/p \"Many\"))
       (for [x notes] (el/p {:key (:file x)} (:title x)))
       (ui/button {:on-click (fn [_] (swap! n inc) (app/save! :notes {:title \"T\"}))} \"More\")))")

(deftest a-view-describes-and-asks
  (let [program (program/show (program/load! counter nil))
        press (fn [p] (program/hear p {:round (:round p) :n 1 :handler (some (fn [x] (get-in x [1 :on-click :handler])) (tree-seq vector? #(nth % 2 nil) (:tree p)))}))
        [once asked] (press program) [twice] (press once)]
    (is (= {:notes "Notes"} (:sources program)))
    (is (= [{:op "save!" :source "notes" :record {:title "T"}}] asked))
    (is (= (:round program) (:round once)) "nothing new to draw")
    (is (= ["p" "ui/button"] (map first (get-in twice [:tree 2]))))
    (is (= [once []] (update (program/hear once {:round 99 :n 1 :handler "/2.on-click"}) 0 identity)) "what is gone is not heard"))
  (testing "it can only ask while it answers"
    (is (thrown-with-msg? Exception #"works only in a handler" (program/load! "(app/open! \"a\") (defn view [_])" nil))))
  (testing "a mistake has its place"
    (is (re-find #"foo.*line 2" (try (program/load! "(ns a)\n(defn view [_] (foo))" nil) (catch Exception e (program/words e)))))
    (is (thrown-with-msg? Exception #"no function view" (program/load! "(ns a)" nil)))
    (is (thrown? Exception (program/load! "(defn view [_]) (slurp \"/etc/passwd\")" nil)))))

(deftest records-are-notes
  (doseq [record [{:title "A \"b\" ü" :n 3 :x 1.5 :done false :body "One\n\nTwo" :file "N/a.md"} {:title "12" :body "" :file "b.md"}]]
    (is (= record (records/parse (:file record) (records/write record)))))
  (is (= {:file "c.md" :body "Just text"} (records/parse "c.md" "Just text\n")))
  (is (re-matches #"Größere Öfen 3 Stück [0-9a-f]{4}\.md" (records/file-name {:title "Größere Öfen, 3 Stück?"})))
  (is (re-matches #"etc passwd [0-9a-f]{4}\.md" (records/file-name {:title "../etc/passwd"}))))

(deftest files-of-a-page
  (let [all ["Worlds/ferry.view.clj" "Worlds/ferry.world.clj" "Worlds/port.scene.js" "ferry.scene.js" "Worlds/ferry.md"]
        text "(ns a)\n(def title \"The ferry\")\n(def sources {:x \"ferry.world.clj\"}) (ui/scene {:file \"port.scene.js\"}) \"gone.scene.js\""
        found [{:kind :page :path "Worlds/ferry.view.clj"} {:kind :rules :path "Worlds/ferry.world.clj"} {:kind :scene :path "Worlds/port.scene.js"}]]
    (is (= found (page/files (first all) text all)))
    (is (= (pop found) (page/files (second all) "" all)) "the rules do not know a scene with another name")
    (is (= "Worlds/ferry.view.clj" (page/front found)))
    (is (= "Worlds/port.scene.js" (page/front [(peek found)])))
    (is (nil? (page/front [(second found)])))
    (is (= ["The ferry" "Tool loans" "Port"] [(page/title (first all) text) (page/title "a/tool-loans.view.clj" "(ns b)") (page/title "port.scene.js" text)]))
    (is (nil? (page/kind "a/b.clj")))))
