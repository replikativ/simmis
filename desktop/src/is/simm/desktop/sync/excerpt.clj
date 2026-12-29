(ns is.simm.desktop.sync.excerpt
  "A plain-text projection of an admitted target. No fallback to a different
   revision, block, adjacent message or route."
  (:require [clojure.string :as str]))

(defn- clip [s n]
  (let [s (str/trim (str s))]
    (if (> (.codePointCount s 0 (count s)) n)
      (str (subs s 0 (.offsetByCodePoints s 0 n)) "…") s)))

(defn- entity [{:keys [record fields]}]
  (let [{:keys [roles values title]} record
        rows (for [{:keys [id label target]} fields
                   :let [v (get values id)]
                   :when (and (seq v) (not= title v))]
               (str label " · " (cond target (if (vector? v) (str (count v) " linked") "Linked record")
                                       (vector? v) (str/join ", " (take 3 v))
                                       :else v)))]
    {:title title :detail (str/join "\n" (cons (str/join ", " roles) (take 3 rows)))}))

(defn- page [{:keys [path sections body-from fragments text domain binary size office]} {:keys [block fragment]}]
  (cond
    (and (:record domain) (not (or block fragment))) (entity domain)
    (and binary (not (or block fragment)))
    {:title path :detail (if (seq (:rows office))
                           (str/join " · " (map :text (take 3 (:rows office))))
                           (str size " bytes"))}
    text
    (if-let [item (some #(when (and block (= block (:id %))) %) (mapcat :items sections))]
      {:title path :detail (str/replace (subs text (:from item) (:to item)) #"(?m)[ \t]+\^[0-9a-f-]{36}[ \t]*$" "")}
      (when-let [start (cond block (:from (first (filter #(some #{block} (:groups %)) sections)))
                             fragment (get fragments fragment)
                             :else (or body-from 0))]
        (let [body (if sections
                     (str/join "\n" (for [{:keys [from to groups]} sections
                                          :when (and (>= from start) (or (nil? block) (some #{block} groups)))]
                                      (subs text from to)))
                     (subs text start))
              [_ heading rest] (re-matches #"(?s)^#+ +([^\r\n]+)\r?\n?(.*)" (str/trim body))]
          {:title (or heading path) :detail (or rest body)})))))

(defn read-target [invoke! {:keys [room message revision path block] :as target}]
  (let [result
        (cond
          (and room message)
          (let [row (first (:chat (invoke! :workspace {:room room :anchor message :compact true})))]
            (when (= message (:id row)) {:title (:author row) :detail (:text row)}))
          (and path (:memory target))
          (let [args (cond-> (select-keys target [:room :memory :generation :proposal :revision :path])
                       block (assoc :locate block))
                doc (:document (invoke! :files (assoc args :compact true)))]
            (when (and doc (or (nil? revision) (= revision (:revision doc))))
              (when-let [info (page doc target)]
                (assoc info :source (str (:path doc) " · " (if revision "Revision " "Current · ")
                                         (apply str (take 7 (:revision doc)))))))))]
    (if result
      (cond-> {:title (clip (:title result) 90) :detail (clip (:detail result) 280)}
        (:source result) (assoc :source (clip (:source result) 130)))
      {:error :unavailable})))
