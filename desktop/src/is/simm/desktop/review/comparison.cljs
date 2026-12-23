(ns is.simm.desktop.review.comparison
  "Read-only Spindel views. The host supplies ranges over the frozen sources."
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.markdown :as markdown]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- version [label text]
  (el/div {}
    (el/strong {} label)
    (if (nil? text) (el/p {} "File absent") (el/pre {} (if (empty? text) "Empty file" text)))))

(defn- snapshot [label {:keys [state text]} {:keys [before after]}]
  (case state
    :base (version label before)
    :submitted (version label after)
    :changed (version label text)
    :absent (version label nil)
    (el/p {} (str label " unavailable"))))

(defn- lines [s] (str/split (or s "") #"\n" -1))

(defn- line [side a b i j]
  (let [source (if i a b)
        n (or i j)]
    (el/div {:key (str side i "-" j) :class (str "patch-line " (cond (nil? i) "patch-add" (nil? j) "patch-remove" :else ""))}
      (el/span {} (when i (str (inc i))))
      (el/span {} (when j (str (inc j))))
      (el/span {} (cond (nil? i) "+" (nil? j) "−" :else " "))
      (el/code {}
        (str/replace (source n) "\r" "␍")
        (when (= n (dec (count source)))
          (el/span {:class "patch-eof"} " No final newline"))))))

(defn- patch [{:keys [before after]} ranges split?]
  (let [a (lines before) b (lines after)]
    (el/div {:class (str "review-patch" (when split? " patch-split"))}
      (when split?
        (el/div {:class "patch-pair"} (el/strong {} "Base") (el/strong {} "Submitted")))
      (mapv
       (fn [[op i end j stop]]
         (el/div {:key (str i "-" j) :class "patch-range"}
           (if (= :same op)
             (let [same (fn [k] (let [n (+ j (- k i))]
                                  (if split?
                                    (el/div {:key (str k) :class "patch-pair"} (line "base" a b k n) (line "submitted" a b k n))
                                    (line nil a b k n))))
                   start (if (zero? i) i (+ i 3))
                   finish (if (= end (- (count a) (if (empty? (peek a)) 1 0))) end (- end 3))]
               (if (> (- finish start) 2)
                 (el/div {}
                   (mapv same (range i start))
                   (el/details {}
                     (el/summary {} (str (- finish start) " unchanged lines"))
                     (mapv same (range start finish)))
                   (mapv same (range finish end)))
                 (mapv same (range i end))))
             (if split?
               (mapv (fn [k]
                       (el/div {:key (str k) :class "patch-pair"}
                         (if (< (+ i k) end) (line "base" a b (+ i k) nil) (el/span {}))
                         (if (< (+ j k) stop) (line "submitted" a b nil (+ j k)) (el/span {}))))
                     (range (max (- end i) (- stop j))))
               (into (mapv #(line nil a b % nil) (range i end))
                     (mapv #(line nil a b nil %) (range j stop)))))))
       ranges))))

(defn- prose [source [start end]]
  ;; Resolve aliases as inert labels. A live path could point to another file.
  (markdown/view (subs source start end) {:paths #{} :rooms #{}}))

(defn- block-view [note changes]
  (el/div {:class "patch-blocks"}
    (el/p {} "Rendered changes only. Check source for properties, anchors and formatting.")
    (if-let [side (cond (nil? (:before note)) :after (nil? (:after note)) :before)]
      ;; The file header already says Added or Deleted.
      (el/div {:class "review-document"}
        (mapv #(el/div {:key (str (side %))} (prose (side note) (side %))) changes))
      (mapv (fn [{:keys [kind before after from to]}]
              (el/div {:key (str before after) :class "patch-block"}
                (el/strong {} (str (case kind :added "Added" :removed "Removed" :edited "Edited"
                                         :moved "Moved" :moved-edited "Moved and edited")
                                   (when (#{:moved :moved-edited} kind) (str " · " from " → " to))))
                (when (and before (not= :moved kind))
                  (el/div {:class "patch-remove"} (prose (:before note) before)))
                (when after
                  (el/div {:class (when-not (= :moved kind) "patch-add")}
                    (prose (:after note) after)))))
            changes))))

(defn- property-table [{:keys [schema title pins rows]}]
  (el/div {:class "review-fields"}
    (el/p {} (el/strong {} title) " · " schema)
    (el/element :table {}
      (el/element :thead {}
        (el/element :tr {}
          (el/element :th {:scope "col"} "Property")
          (mapv (fn [label pin]
                  (el/element :th {:scope "col" :title pin} label
                    (when pin (el/element :small {} (subs pin 0 7)))))
                ["Base" "Current main" "Submitted"] pins)))
      (el/element :tbody {}
        (mapv (fn [{:keys [id label type many values defined changed? contract-changed?]}]
                (el/element :tr {:key id :class (when changed? "field-change")}
                  (el/element :th {:scope "row" :title id}
                    label
                    (el/element :small {} (if contract-changed? "Definition changed · check source"
                                             (str type (when many " · many")))))
                  (mapv (fn [value present?]
                          (el/element :td {}
                            (cond
                              (not present?) "—"
                              (nil? value) "Unset"
                              (vector? value) (if (seq value) (mapv #(el/div {} (str %)) value) "Empty list")
                              (= "" value) "Empty text"
                              :else (str value))))
                        values defined)))
              rows)))
    (el/p {} "Schema revisions shown under each column. Check source for body changes.")))

(defn touched? [{:keys [before]} current]
  (not= (if (nil? before) :absent :base) (:state current)))

(defn view [{:keys [path before after] :as note} {:keys [ranges blocks properties]} current live stale? mode choose!]
  (let [blocked? (and stale? (touched? note current))
        fields? (seq (:rows properties))
        modes (cond-> []
                fields? (conj [:fields "Fields"])
                (seq ranges) (into [[:unified "Unified"] [:split "Split"]])
                (seq blocks) (conj [:blocks "Blocks"])
                current (conj [:three "Three-way"])
                true (conj [:source "Source"]))
        choice (if (some #(= mode (first %)) modes) mode
                   (cond (and fields? (not (:body-changed? properties))) :fields
                         blocked? :three
                         (seq ranges) :unified
                         :else :source))]
    (el/div {:class "review-versions"}
      (when (and (= choice :fields) (:body-changed? properties))
        (el/p {:class "patch-warning"} "The page body also changed. Review it in Source."))
      (when (:unavailable? properties)
        (el/p {:class "patch-warning"} "Field comparison unavailable. Check the source and schema revisions."))
      (when blocked?
        (el/p {:class "patch-warning"}
          (case (:state current)
            :unavailable "Current file unavailable. Adoption blocked."
            :submitted "Main already matches this submission. The original base has changed."
            "Main changed on this path. Automatic adoption is blocked.")))
      (el/div {:class "patch-controls"}
        (el/strong {} (cond (nil? before) "Added" (nil? after) "Deleted" :else "Modified"))
        (mapv (fn [[k label]]
                (el/button {:key k :type "button" :aria-pressed (str (= k choice))
                            :on-click #(choose! k)} label)) modes))
      (case choice
        (:unified :split) (patch note ranges (= choice :split))
        :fields (property-table properties)
        :blocks (block-view note blocks)
        :three (el/div {:class "patch-sources"}
                 (version "Base" before)
                 (snapshot "Current main" current note)
                 (version "Submitted" after))
        :source (el/div {:class "patch-sources"}
                  (when (some? before) (version "Base" before))
                  (when (some? after) (version "Submitted" after))))
      (when (and live (not= :closed (:status live)))
        (el/details {:class "review-comparison"}
          (el/summary {} "Live workspace")
          (if (= :open (:status live))
            (snapshot "Current draft" (get-in live [:files path]) note)
            (el/span {} "Workspace busy. Check again when the Run ends.")))))))
