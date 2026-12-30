(ns is.simm.desktop.chat.tried
  "What an agent tried in a simulation of the room: the figures as it is and with
   the change, and the way to the copy."
  (:require [clojure.string :as str]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- lasting [seconds]
  (if (< seconds 120) (str (js/Math.round seconds) " s") (str (js/Math.round (/ seconds 60)) " min")))

(defn- figure [x] (cond (nil? x) "–" (number? x) (.toLocaleString x) :else (str x)))

(defn card
  "`info` is the room. Without the Memory in it there is nothing to open."
  [dispatch! info {:keys [title memory generation path copy seconds with without decision run model-only?]}]
  (let [mount (some #(when (= [memory generation] [(:id %) (:generation %)]) %) (:memories info))
        ;; What differs comes first.
        names (->> (distinct (concat (keys without) (keys with)))
                   (sort-by #(= (get with %) (get without %)))
                   (take 6))]
    (el/div {:key (str path "-" copy) :class "tried"}
      (el/div {:class "proposal-heading"}
        (el/strong {} title)
        (el/element :small {} (str (first (str/split (last (str/split path #"/")) #"\.")) " · after " (lasting seconds) ", with the same luck")))
      (when (seq names)
        (el/element :table {}
          (el/element :thead {} (el/element :tr {} (el/element :td {}) (el/element :th {:scope "col"} "As it is") (el/element :th {:scope "col"} "Tried")))
          (el/element :tbody {}
            (mapv (fn [k] (el/element :tr {:key k} (el/element :th {:scope "row"} k)
                            (el/element :td {} (figure (get without k))) (el/element :td {} (figure (get with k)))))
                  names))))
      (when decision
        (el/div {}
          (el/p {} (str (:action decision) " · " (:text decision)))
          (el/element :small {} (str "Copy " copy " · tick " (:tick decision)
                                     " · model " (str/replace path #"\.scene\.js$" ".model.clj")
                                     " · revision " (:revision decision)))
          (when (and mount (#{"write" "propose"} (:permission mount)))
            (el/button {:type "button"
                        :on-click #(dispatch! [:act {:op :draft-trial :room (:id info) :memory memory
                                                    :generation generation :run run :trial (:id decision)}
                                               nil (fn [reply]
                                                     (when-let [id (get-in reply [:receipt :proposal])]
                                                       (dispatch! [:layout :open (layout/proposal-tab memory id)])))])}
              "Save action in a draft"))))
      (when (and mount (not model-only?))
        (el/button {:type "button"
                    :on-click #(dispatch! [:follow (layout/attachment (:id info) mount) {:path path :fragment (str "copy-" copy)}])}
          "Open the copy")))))
