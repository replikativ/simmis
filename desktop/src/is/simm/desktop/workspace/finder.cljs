(ns is.simm.desktop.workspace.finder
  (:require [clojure.string :as str]
            [is.simm.desktop.ui.controls :refer [jump]]
            [is.simm.desktop.workspace.layout :as layout]
            [is.simm.desktop.review.reviews :as reviews]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- group-view [dispatch! {:keys [kind title id room limited? unavailable? files messages proposals runs] :as group}]
  (let [dest (if (= :room kind) (layout/pane :room id) (layout/attachment (or room "owned") group))
        message #(layout/address dest {:anchor %})]
    (el/section {:key (str kind id)}
      (el/h3 {} (jump dispatch! dest title) (el/span {:class "team-note"} (if (= kind :room) " · Team" " · Memory")))
      (mapv (fn [{:keys [path title snippet] :as hit}]
              (el/div {:key path}
                (jump dispatch! (layout/address dest (select-keys hit [:path :block])) (if title (el/span {:title path} title) path))
                (when snippet (el/p {:class "team-note"} snippet)))) files)
      (mapv (fn [{:keys [id summary author]}]
              (el/div {:key id} (jump dispatch! (message id) (str author " · " summary)))) messages)
      (mapv (fn [{:keys [handle status trigger response run]}]
              (el/div {:key run}
                (let [label (str handle " · " (name status) " · Run " (subs run 0 7))]
                  (if-let [anchor (or trigger response)] (jump dispatch! (message anchor) label)
                          (el/span {} label))))) runs)
      (mapv (fn [{:keys [id title] :as row}]
              (el/div {:key (str "proposal-" id)}
                (jump dispatch! (reviews/destination row) (str "Proposal · " title)))) proposals)
      (when unavailable? (el/p {:class "team-note"} "Search index unavailable for this source."))
      (when limited? (el/p {:class "team-note"} "Showing the first 12 matches. Add another word to narrow the results.")))))

(defn view [{:keys [request result perspectives]} dispatch!]
  (let [{:keys [query offset] :or {offset 0}} request
        page! #(dispatch! [:editor :search {:query query :offset %}])
        pages (when (and query (zero? offset))
                (filterv #(str/includes? (str/lower-case (layout/titles %)) (str/lower-case query))
                         perspectives))
        matches (filter (fn [group] (or (:matched? group) (:unavailable? group) (:limited? group)
                                        (some #(seq (get group %)) [:files :messages :runs :proposals])))
                        (:groups result))]
    (el/div {:class "tasks-view team-view"}
      (el/div {:class "activity-view search-results"}
        (el/h2 {} (if query (str "Search · " query) "Search"))
        (el/p {:class "team-note"}
          "Word prefixes in published files, room and Memory names, messages, recent proposals and the last 30 Run summaries per room.")
        (el/p {:class "team-note"} "Narrow with in:launch, type:file or from:@mira.")
        (when (seq pages)
          (el/div {:class "activity-links"}
            (mapv #(el/span {:key %} (jump dispatch! % (layout/titles %))) pages)))
        (cond
          (nil? query) (el/p {} "Enter a search in the sidebar.")
          (:error result) (el/p {} "Search unavailable. Enter a word in the sidebar and try again.")
          (nil? result) (el/p {} "Searching…")
          (seq matches) (mapv #(group-view dispatch! %) matches)
          (empty? pages) (el/p {} "No matches in these sources."))
        (el/div {:class "activity-links"}
          (when (pos? offset) (el/button {:class "desk-action" :on-click #(page! (max 0 (- offset 8)))} "Previous sources"))
          (when-let [n (:next result)] (el/button {:class "desk-action" :on-click #(page! n)} "More sources")))))))
