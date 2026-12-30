(ns is.simm.desktop.chat.link-card
  "What a linked page says of itself, under the message. The server asked for it, so the page does not
   learn who reads here. Only playing a video contacts its site."
  (:require [is.simm.desktop.links :as links]
            [is.simm.desktop.workspace.layout :as layout]
            [org.replikativ.spindel.dom.elements :as el]))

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

(defn- card [{:keys [title text site image video]} playing? link play!]
  (el/div {:class (str "link-card" (when video " with-video"))}
    (if (and video playing?)
      (el/element :iframe {:class "link-video" :src (str "https://www.youtube-nocookie.com/embed/" video "?autoplay=1")
                           :title title :allow "autoplay; encrypted-media; fullscreen; picture-in-picture" :allowfullscreen true
                           ;; YouTube plays nothing for a page that does not say which site it is on.
                           :referrerpolicy "strict-origin-when-cross-origin"})
      (when image
        (if video
          (el/button {:class "link-play" :type "button" :title "Play. This contacts YouTube." :aria-label (str "Play " title)
                      :on-click (fn [_] (play!) nil)}
            (el/img {:src image :alt ""}))
          (el/img {:class "link-picture" :src image :alt ""}))))
    (el/div {:class "link-words"}
      (el/span {:class "link-site"} site)
      (el/a {:class "web-link" :href link :target "_blank" :rel "noopener noreferrer"} title)
      (when text (el/span {:class "link-text"} text)))))

(defn view [{:keys [link-cards playing pane]} message text dispatch!]
  (mapv (fn [link]
          (let [found (get link-cards link)]
            (el/div {:key (str "link" link) :class "link-place"
                     :ref (fn [node] (when node (dispatch! [:link-card {:room (layout/room pane) :message message :link link}])))}
              (when (:title found) (card found (= playing [pane message link]) link #(dispatch! [:play-link [pane message link]]))))))
        (links/in-text text)))
