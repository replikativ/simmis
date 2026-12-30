(ns is.simm.desktop.spec-test
  "Keeps doc/spec.md in step with the code. It reads both as text, so it finds a
   name that is gone, and not a test that says less than its rule."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io File]))

(def ^:private root
  (nth (iterate #(.getParentFile ^File %) (io/file (io/resource "is/simm/desktop/spec_test.clj"))) 6))

(def ^:private text (slurp (io/file root "doc/spec.md")))

(def ^:private rules
  "Each rule as `[number text]`. A rule is an item that begins with its number."
  (for [item (rest (str/split text #"\n(?=\* |\n)"))
        :let [[_ id] (re-find #"^\* \*\*([A-Z]\d+)\b" item)] :when id]
    [id item]))

(defn- sources
  "Texts of the files below `dirs` by the last part of their namespace, as it is
   written in a file name."
  [& dirs]
  (reduce (fn [m ^File f]
            (if-let [[_ name] (re-find #"^(.+)\.clj[cs]?$" (.getName f))] (update m name str (slurp f) "\n") m))
          {} (mapcat #(file-seq (io/file root %)) dirs)))

(defn- defines? [form sources [file name]]
  (boolean (re-find (re-pattern (str "\\(" form "\\s+(\\^\\S+\\s+)*" (java.util.regex.Pattern/quote name) "[\\s)]"))
                    (get sources file ""))))

(defn- names [text] (map rest (re-seq #"`([a-z_]+)/([a-z0-9!?-]+)`" text)))
(defn- test? [[file]] (str/ends-with? file "_test"))

(deftest numbers-are-used-once
  (is (< 30 (count rules)))
  (is (= [] (for [[id n] (frequencies (map first rules)) :when (< 1 n)] id)))
  (testing "and nothing refers to a rule that is not there"
    (is (= #{} (set/difference (set (re-seq #"\b[A-Z]\d+\b" text)) (set (map first rules)))))))

(deftest a-rule-says-how-it-is-checked
  (doseq [[id item] rules :let [planned? (str/includes? item (str "**" id " Planned**"))]]
    (is (not= planned? (or (boolean (some test? (names item))) (str/includes? item "No test")))
        (str id " names a test, says \"No test\", or is planned"))))

(deftest what-the-page-names-exists
  (let [tests (sources "runtime/test" "desktop/test" "desktop/test-diagnostics" "examples/test")
        code (sources "runtime/src" "runtime/resident" "desktop/src")]
    (doseq [[file name :as found] (names text)]
      (is (if (test? found) (defines? "deftest" tests found) (defines? "defn?-?" code found))
          (str file "/" name))))
  (testing "and so do the theorems"
    (let [proofs (str/join (vals (sources "formal/src")))]
      (doseq [name (re-seq #"(?<=`)[a-z]+(?:-[a-z]+)+(?=`)" (second (str/split text #"\n## Proofs\n")))]
        (is (str/includes? proofs (str " " name)) name)))))
