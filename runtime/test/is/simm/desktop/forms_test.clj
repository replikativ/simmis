(ns is.simm.desktop.forms-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.forms :as forms]
            [jsonista.core :as json])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- error [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))

(defn- fenced [object]
  (str "```json\n" (json/write-value-as-string object) "\n```\n"))

(def client {"id" "client" "type" "text" "label" "Client" "required" true})
(def stage {"id" "stage" "type" "choice" "label" "Stage" "choices" ["New" "Closed"]})
(def definition {"title" "Matter" "fields" [client stage]})

(deftest schema-and-record-validation
  (let [shape (forms/schema definition)]
    (is (= "Matter" (:title shape)))
    (is (= {"client" "A"} (forms/validate! shape {"client" "A"})))
    (doseq [values [nil [] {} {"client" "   "} {"client" true}
                    {"client" "A" "stage" "Open"} {"client" "A" "unknown" "B"}
                    {"client" (apply str (repeat 2001 "x"))}]]
      (is (= :invalid (error #(forms/validate! shape values)))))
    (doseq [fields [[] [client client] [(assoc client "type" "eval")]
                    [(assoc client "required" "yes")] [(assoc client "html" "bogus")]
                    [(assoc stage "choices" [])] [(assoc stage "choices" ["a" "a"])]
                    [(assoc stage "id" "__proto__")] (vec (repeat 33 client))]]
      (is (= :invalid (error #(forms/schema (assoc definition "fields" fields))))))))

(defn- save [conn basis path text]
  (get-in (files/save! conn "reviewer" {:command (str (random-uuid)) :basis basis :path path :text text})
          [:receipt :revision]))

(deftest raw-writes-are-governed-and-revisions-are-pinned
  (let [root (.toFile (Files/createTempDirectory "simmis-types-" (make-array FileAttribute 0)))
        path "Types/matter.md"
        id (str (random-uuid))
        record (str "Records/" id ".md")]
    (try
      (let [original
            (files/with-store root c/memory
              (fn [c]
                (doseq [[name value] [[path "ordinary text"]
                                      [path "```json\n{\"title\":\"x\",\"title\":\"y\"}\n```"]
                                      ["Types/a/b.md" (fenced definition)]
                                      ["Records/not-an-id.md" (fenced {})]]]
                  (is (= :invalid (error #(save c "empty" name value)))))
                (let [pin (save c "empty" path (fenced definition))
                      contents (fn [values] (fenced {:schema path :schema-revision pin :values values}))
                      request {:command (str (random-uuid)) :basis pin :path record
                               :text (contents {"client" "A" "stage" "New"})}]
                  (is (= pin (get-in (files/document c {:path path}) [:form :schema-revision])))
                  (is (= :invalid (error #(save c pin record (contents {"stage" "New"})))))
                  (let [created (files/save! c "reviewer" request)
                        revision (get-in created [:receipt :revision])
                        updated (save c revision record (contents {"client" "B" "stage" "Closed"}))
                        changed (save c updated path (fenced (assoc definition "fields" [client])))]
                    (is (= :stale (error #(save c changed record (contents {"client" "C"})))))
                    (is (= :stale (error #(save c changed record
                                                (fenced {:schema path :schema-revision changed
                                                         :values {"client" "C"}})))))
                    (is (= created (files/save! c "reviewer" request)))
                    revision))))]
        (files/with-store root c/memory
          (fn [c]
            (let [old (:form (files/document c {:path record :revision original}))
                  current (:form (files/document c {:path record}))]
              (is (= id (:id old) (:id current)))
              (is (= "Matter" (:title current)))
              (is (= "A" (get-in old [:values "client"])))
              (is (= "B" (get-in current [:values "client"])))
              (is (= "Closed" (get-in current [:values "stage"])))
              (is (false? (:stale? old)))
              (is (true? (:stale? current)))
              (is (= 4 (count (:history (files/history c)))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(deftest page-properties-and-relations-follow-the-commit
  (let [root (.toFile (Files/createTempDirectory "wiki" (make-array FileAttribute 0)))
        t "Types/project.md"
        p "Projects/Alpha.md"
        shape (update definition "fields" into
                      [{"id" "links" "type" "ref" "label" "Links" "many" true}
                       {"id" "due" "type" "date" "label" "Due"}
                       {"id" "done" "type" "boolean" "label" "Done"}
                       {"id" "items" "type" "integer" "label" "Items"}])]
    (try
      (files/with-store root c/memory
        (fn [c]
          (let [put #(save c (files/head c) %1 %2)
                pin (put t (fenced shape))
                _ (put "Home.md" "Welcome")
                _ (put p "# Alpha")
                values {"client" "Example" "due" "2028-02-29" "done" false "items" 0 "links" ["Home.md"]}
                page #(str "```simmis\n" (json/write-value-as-string {:schema t :schema-revision pin :values %})
                           "\n```\n# Alpha")
                read! #(files/browse c %)]
            (is (= "# Alpha" (get-in (read! {:path p :as-type t}) [:document :form :body])))
            (doseq [bad [{"links" ["Missing.md"]} {"links" ["Home.md" "Home.md"]} {"links" ["./Home.md"]}
                         {"items" 1.2} {"done" "false"} {"due" "2027-02-29"}]]
              (is (= :invalid (error #(put p (page (merge values bad)))))))
            (let [v (put p (page values))
                  table #(get-in (read! (assoc % :path t)) [:document :table :rows])]
              (is (= [false] (get-in (table {}) [0 :values "done"])))
              (is (= [p] (mapv :path (table {:property "items" :equals "0"}))))
              (is (= [{:field "links" :path p}] (get-in (read! {:path "Home.md"}) [:document :incoming])))
              (is (= :conflict (error #(put p "stripped"))))
              (put p (page (assoc values "links" [] "items" 3)))
              (is (empty? (table {:property "items" :equals "0"})))
              (is (= [0] (get-in (table {:revision v}) [0 :values "items"])))
              (is (empty? (get-in (read! {:path "Home.md"}) [:document :incoming])))
              (put t (fenced (update shape "fields" conj {"id" "notes" "label" "Notes" "type" "text"})))
              (is (false? (get-in (read! {:path p}) [:document :form :stale?])))
              (is (= [3] (get-in (table {}) [0 :values "items"])))
              (put t (fenced (assoc-in shape ["fields" 5 "type"] "text")))
              (is (true? (get-in (table {}) [0 :incompatible?])))
              (is (empty? (table {:property "items" :equals "3"})))
              (is (= [false] (get-in (table {:revision v}) [0 :values "done"])))
              (is (= :stale (error #(put p (page values)))))))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))
