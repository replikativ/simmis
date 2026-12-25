(ns is.simm.desktop.search
  "Traverse only the viewer's directory. Resolve each result through its own grant."
  (:require [clojure.string :as str]
            [is.simm.desktop.search-index :as index]))

(defn- parse [query]
  (let [parts (str/split (str/trim query) #"\s+")
        attr #(re-matches #"(?i)(in|type|from):(.+)" %)
        filters (into {} (keep (fn [part] (when-let [[_ k v] (attr part)]
                                             [(str/lower-case k) (str/lower-case v)]))) parts)
        terms (vec (index/words (str/join " " (remove attr parts))))
        kind (get filters "type")
        author (get filters "from")]
    (when (or (and (empty? terms) (not author))
              (and kind (not (#{"room" "memory" "file" "message" "run" "proposal"} kind)))
              (and author (or (empty? (index/words author)) (#{"room" "memory" "file"} kind))))
      (throw (ex-info "Invalid search" {:reason :invalid})))
    {:terms terms :author author :in (get filters "in") :kind kind}))

(defn- scopes [{:keys [directory owned]} {:keys [in kind author]}]
  (let [selected? #(or (nil? in) (= in (:id %)) (str/includes? (str/lower-case (:title %)) in))
        rooms (filter selected? directory)
        mounts (concat (for [{room :id memories :memories :as desk} directory m memories
                             :when (or (selected? desk) (selected? m))]
                         (assoc m :room room))
                       (filter selected? owned))]
    (concat (when-not (#{"memory" "file"} kind)
              (map #(assoc (select-keys % [:id :title :run-history?]) :kind :room) rooms))
            (when-not (or author (#{"room" "message" "run" "proposal"} kind))
              (vals (reduce (fn [m {:keys [id native?] :as mount}]
                              (if (or native? (not (contains? m id)))
                                (assoc m id (assoc mount :kind :memory)) m))
                            (sorted-map) mounts))))))

(defn page [roster {:keys [query offset] :or {offset 0}} read-room read-memory]
  (let [{:keys [terms author kind] :as filters} (parse query)
        want? #(or (nil? kind) (= kind %))
        match? (fn [& values] (index/matches? terms (index/words (str/join " " values))))
        by? #(or (nil? author) (index/matches? (index/words author) (index/words (str %))))
        sources (vec (take 9 (drop offset (scopes roster filters))))]
    {:next (when (> (count sources) 8) (+ 8 offset))
     :groups
     (mapv
      (fn [{:keys [id title run-history?] :as scope}]
        (let [header (assoc (select-keys scope [:id :title :kind :generation :room :native?])
                            :matched? (boolean (and (not author) (want? (name (:kind scope))) (match? title))))]
          (case (:kind scope)
            :room
            (let [{:keys [messages runs limited? unavailable?]}
                  (when (or (want? "message") (want? "run"))
                    (read-room id (want? "message") (and run-history? (want? "run")) terms
                               (when author #(by? (str (:author %) " " (:handle %))))))]
              (assoc header
                     :messages messages :limited? limited? :unavailable? unavailable?
                     :runs (filterv #(and (by? (:handle %)) (match? (:handle %) (:run %) (some-> % :status name))) runs)
                     :proposals (when (want? "proposal")
                                  (into [] (comp (filter #(and (= id (:room %)) (by? (str (:agent %) " " (:author-name %)))
                                                              (apply match? (:title %) (:agent %) (:author-name %) (:paths %))))
                                                 (take 12)
                                                 (map #(select-keys % [:id :memory :room :title :agent :author-name :paths])))
                                        (:proposals roster)))))
            :memory (if (want? "file") (merge header (read-memory scope terms)) header))))
      (take 8 sources))}))
