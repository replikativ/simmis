(ns is.simm.desktop.comparison-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [is.simm.desktop.comparison :as c]
            [is.simm.schema.crm :as crm]
            [is.simm.schema.managed :as managed]
            [geschichte.diff :as diff]))

(defn- project [before after] (c/project {:path "Note.md" :before before :after after}))

(deftest reconstruct-both-sides
  (doseq [a [nil "" "a" "a\n" "first\nlast" "Ω\r\na\n" "a\nb\nc\n"]
          b [nil "" "a" "a\n" "a\nb\n" "b\na\n" "first\nextra\nlast" "a\nc\n"]]
    (let [{:keys [ranges]} (project a b)
          lines #(:lines (diff/text-lines %))
          left (lines a) right (lines b)]
      (is (= (range (count left)) (mapcat (fn [[_ i j]] (range i j)) ranges)))
      (is (= (range (count right)) (mapcat (fn [[_ _ _ i j]] (range i j)) ranges)))
      (doseq [[op i j k l] ranges :when (= op :same)]
        (is (= (subvec left i j) (subvec right k l))))))
  (is (= [[:change 0 1 0 1]] (:ranges (project "x" "x\n"))))
  (is (= :source (:format (project nil (apply str (repeat 2000 "\n"))))))
  (is (not (contains? (c/project {:path "file.clj" :after "1"}) :blocks))))

(deftest stable-identity-and-untrusted-markup
  (let [a "Alpha ^00000000-0000-0000-0000-000000000001"
        b "Bravo ^00000000-0000-0000-0000-000000000002"
        doc #(str/join "\n\n" %)
        changes #(:blocks (project (doc [a b]) (doc %)))]
    (is (= [:moved] (mapv :kind (changes [b a]))))
    (is (= [:edited] (mapv :kind (changes [(str "New " a) b]))))
    (is (= [:added] (mapv :kind (changes ["Intro" a b])))))
  (is (= :lines (:format (project nil "<!-- simmis:block malformed -->"))))
  (is (nil? (:blocks (project nil "<!-- simmis:block malformed -->")))))

(deftest properties-of-a-page
  (let [definition {:schema crm/schema :ids (zipmap (managed/names-of crm/schema) (repeatedly random-uuid))}
        id (random-uuid)
        page (fn [text values]
               (managed/page-text definition "Maya.md" nil id
                                  {:roles #{((:ids definition) :person)} :values (update-keys values (:ids definition)) :body text}))
        review (fn [current before after]
                 (:properties (c/review-file (constantly (pr-str definition)) {:files {"Maya.md" current}}
                                             {:path "Maya.md" :before before :after after})))
        cells (fn [table] (:values (some #(when (= "party/name" (:label %)) %) (:rows table))))
        [maya maja] (map #(page "Body" {:party/name %}) ["Maya" "Maja"])]
    (is (= ["Maya" "Maya" "Maja"] (cells (review {:state :base} maya maja))))
    (is (= ["Maya" "Mia" "Maja"] (cells (review {:state :changed :text (page "" {:party/name "Mia"})} maya maja))))
    (is (= [nil nil "Maja"] (cells (review {:state :base} "Body" maja))) "a plain page gets a type")
    (is (false? (:body-changed? (review {:state :base} "Body" maja))))
    (is (:body-changed? (review {:state :base} maya (page "Other" {:party/name "Maya"}))))
    (is (nil? (review {:state :base} "Body" "Other")))
    (is (:unavailable? (review {:state :base} maya (str/replace maja "\"Maja\"" "7"))))))

(deftest changes-to-types-in-words
  (let [text (fn [objects requires attrs homs]
               (let [names (concat objects (map :name attrs) (map :name homs))]
                 (pr-str {:schema {:name :Memory :objects objects :requires requires :attrs attrs :homs homs :equations []
                                   :attr-types (vec (distinct (map :codom attrs)))}
                          :ids (into {} (map (fn [k] [k (java.util.UUID/nameUUIDFromBytes (.getBytes (str k)))])) names)})))
        price {:name :tool/price :dom :tool :codom :Decimal}
        state {:name :tool/state :dom :tool :codom :String :choices ["In" "Out"]}
        before (text [:tool] {} [price state] [])
        after (text [:tool :saw :loan] {:saw #{:tool}} [price (update state :choices conj "Lost")]
                    [{:name :loan/tools :dom :loan :codom :tool :required true :cardinality :many}])
        rows (fn [main before after]
               (mapv (juxt :label :values)
                     (get-in (c/review-file nil {:files {"Schema/managed.edn" main}} {:path "Schema/managed.edn" :before before :after after})
                             [:properties :rows])))]
    (is (= [["loan" [nil nil "type"]] ["loan/tools" [nil nil "link to tool, several, required"]]
            ["saw" [nil nil "type, builds on tool"]]
            ["tool/state" ["choice, In / Out" "choice, In / Out" "choice, In / Out / Lost"]]]
           (rows {:state :base} before after)))
    (is (= [["tool" [nil nil "type"]] ["tool/price" [nil nil "decimal"]] ["tool/state" [nil nil "choice, In / Out"]]]
           (rows {:state :base} nil before)))
    (is (empty? (rows {:state :base} before "{")))))
