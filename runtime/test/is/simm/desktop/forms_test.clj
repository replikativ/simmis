(ns is.simm.desktop.forms-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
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
            (files/with-store root "team"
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
        (files/with-store root "team"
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
