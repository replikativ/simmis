(ns is.simm.desktop.chat.link-card
  "What a linked page says of itself, under the message. The server asked for it, so the page does not
   learn who reads here. Only playing a video contacts its site."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(def ^:private most 3)

;; Slow sites must not take all of the few connections that a browser has to this server.
(defonce ^:private queue (atom {:running 0 :waiting []}))
(defn clear! "Whoever signs out gets no more answers." [] (reset! queue {:running 0 :waiting []}))

(defn ask!
  "Run `ask`, with a function to call when it is done, after some of the earlier ones."
  [ask]
  (swap! queue update :waiting conj ask)
  (letfn [(next! []
            (let [{:keys [running waiting]} @queue]
              (when (and (< running 2) (seq waiting))
                (swap! queue assoc :running (inc running) :waiting (subvec waiting 1))
                ((first waiting) #(do (swap! queue update :running dec) (next!))))))]
    (next!)))

(defn- links
  "The first web addresses of a message, without those in code."
  [text]
  (->> (str/replace text #"(?s)```.*?(?:```|$)|`[^`\n]*`" " ")
       (re-seq #"https://[^\s<>\"\]]+")
       (map (fn [link]
              (let [link (str/replace link #"[.,;:!?*_'~]+$" "")]
                ;; A bracket belongs to the address only if it was opened there.
                (if (> (count (re-seq #"\)" link)) (count (re-seq #"\(" link)))
                  (subs link 0 (str/index-of link ")" (or (some->> (str/last-index-of link "(") (str/index-of link ")") inc) 0)))
                  link))))
       distinct (take most)))

(defn- card [{:keys [title text site image video]} link message playing? dispatch!]
  (el/div {:class (str "link-card" (when video " with-video"))}
    (if (and video playing?)
      (el/element :iframe {:class "link-video" :src (str "https://www.youtube-nocookie.com/embed/" video "?autoplay=1")
                           :title title :allow "autoplay; encrypted-media; fullscreen; picture-in-picture" :allowfullscreen true
                           ;; YouTube plays nothing for a page that does not say which site it is on.
                           :referrerpolicy "strict-origin-when-cross-origin"})
      (when image
        (if video
          (el/button {:class "link-play" :type "button" :title "Play. This contacts YouTube." :aria-label (str "Play " title)
                      :on-click #(dispatch! [:play-link message link])}
            (el/img {:src image :alt ""}))
          (el/img {:class "link-picture" :src image :alt ""}))))
    (el/div {:class "link-words"}
      (el/span {:class "link-site"} site)
      (el/a {:class "web-link" :href link :target "_blank" :rel "noopener noreferrer"} title)
      (when text (el/span {:class "link-text"} text)))))

(defn view [{:keys [link-cards playing]} room message text dispatch!]
  (mapv (fn [link]
          (let [found (get link-cards link)]
            (el/div {:key (str "link" link) :class "link-place"
                     :ref (fn [node] (when node (dispatch! [:link-card {:room room :message message :link link}])))}
              (when (:title found) (card found link message (= playing [message link]) dispatch!)))))
        (links text)))
