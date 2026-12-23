(ns is.simm.reference-memory-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.company :as c]
            [is.simm.desktop.files :as files]
            [is.simm.reference-memory :as ref]))

(deftest separate-versioned-reference-memory
  (let [root (.toFile (java.nio.file.Files/createTempDirectory "reference-test" (make-array java.nio.file.attribute.FileAttribute 0)))
        iri "https://dbpedia.org/resource/"
        records [{:iri (str iri "Synthetic_One") :labels ["Example" "One"]}
                 {:iri (str iri "Synthetic_Two") :labels ["Example"]}]]
    (try
      (files/with-stores root
        (fn [open]
          (let [project (open c/memory)
                external (open (str (random-uuid)))
                _ (is (thrown? Exception (ref/install! external (conj records (first records)))))
                cut (ref/install! external records)
                find! #(ref/lookup external cut %)]
            (is (= (set (map :iri records)) (set (map :iri (:candidates (find! "Example"))))))
            (is (= [(:iri (first records))] (mapv :iri (:candidates (find! "One")))))
            (is (empty? (:candidates (find! "Unknown"))))
            (is (thrown? Exception (ref/install! external records)))
            (is (= "empty" (files/head project))))))
      (finally (doseq [f (reverse (file-seq root))] (io/delete-file f true))))))
