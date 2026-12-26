(ns is.simm.desktop.memory.scene
  "Joins the worlds of a Memory and plays their 3D scenes. A scene runs in a
   frame without an origin. This side owns the connection, so the scene never
   sees a token, and speaks for the person who is signed in."
  (:require [cljs.reader :as edn]
            [clojure.core.async :refer [<! go]]
            [kabel.middleware.cbor :refer [cbor]]
            [kabel.peer :as peer]
            [kabel.pubsub :as pubsub]
            [kabel.pubsub.protocol :as proto]
            [superv.async :refer [S]]))

(defn- connect!
  "Follow a world over one ordered topic. `receive!` gets the text of each
   frame, `closed!` is called once when the connection ends. Gives `:send!`
   and `:close!`."
  [address ticket receive! ready! closed!]
  (let [url (if (string? address) address
                (str (if (= "https:" (.-protocol js/location)) "wss://" "ws://") (.-hostname js/location) ":" address "/"))
        client (peer/client-peer S (random-uuid) (pubsub/make-pubsub-peer-middleware {}) cbor)
        error? #(instance? js/Error %)]
    (go (let [connection (<! (peer/connect S client url))]
          (when-not (error? connection)
            (<! (pubsub/subscribe! client #{ticket}
                                   {:strategies {ticket (proto/pub-sub-only-strategy receive!)}
                                    :on-handshake-complete (fn [_] (ready!))}))
            (<! connection))
          (peer/unregister-peer! (:id @client))
          (closed!)))
    {:send! #(pubsub/publish! client ticket %)
     :close! #(peer/disconnect! client)}))

(defn link!
  "Join the world whose rules are `file` and stay joined until `:close!`.
   `receive!` gets each frame, `problem!` a sentence, or nil when it is over.
   Gives `:act!`, which does nothing while there is no connection."
  [token file viewer {:keys [receive! problem!]}]
  (let [link (atom nil) ended (atom false) branch (atom nil)
        ;; Each try to connect has a number, so that nothing late from an earlier one counts.
        tries (atom 0) heard (atom 0)
        act! (fn [op & [value n]]
               (let [text (js/JSON.stringify #js {:op op :value value :n n})]
                 (if (> (count text) 4000)
                   (problem! "More than 4000 characters were sent at once.")
                   (when-let [{:keys [send!]} @link] (send! text)))))]
    (letfn
      [(again! []
         (when-not @ended
           (swap! tries inc)
           (problem! "Disconnected. Trying again …")
           (js/setTimeout open! 2000)))
       (open! []
         (when-not @ended
           (let [this (swap! tries inc) current? #(and (not @ended) (= this @tries))]
             (js/setTimeout #(when (and (current?) (not= this @heard))
                               (problem! "The world does not answer. Trying again …")
                               (when-let [{:keys [close!]} @link] (reset! link nil) (close!))
                               (open!))
                            15000)
             (-> (js/fetch "/world" #js {:method "POST" :body (pr-str {:file file :viewer viewer})
                                         :headers #js {"Content-Type" "application/edn" "Authorization" (str "Bearer " token)}})
                 (.then (fn [^js r]
                          (if (.-ok r)
                            (.then (.text r)
                                   (fn [text]
                                     (let [{:keys [ticket address]} (edn/read-string text) before @branch]
                                       (when (current?)
                                         (reset! link (connect! address ticket
                                                                (fn [text]
                                                                  (when (current?)
                                                                    (reset! heard this)
                                                                    (let [^js f (js/JSON.parse text)]
                                                                      (when (.-tick f) (reset! branch (.-branch f)))
                                                                      (receive! f))))
                                                                #(when (current?)
                                                                   (problem! nil)
                                                                   (when before (act! "show" before)))
                                                                #(when (current?) (reset! link nil) (again!))))))))
                            (when (current?)
                              (reset! heard this)
                              (problem! (if (= 404 (.-status r))
                                          (str "No rules at " (:path file) ". The scene runs without a world.")
                                          "This world is unavailable."))))))
                 (.catch (fn [_] (when (current?) (again!))))))))]
      (open!)
      {:act! act!
       :close! (fn []
                 (reset! ended true)
                 (when-let [{:keys [close!]} @link] (close!)))})))

(defn while-shown! "Calls `gone!` once `node` has left the page." [^js node gone!]
  (let [watch (atom nil)]
    (reset! watch (js/setInterval #(when-not (.-isConnected node) (js/clearInterval @watch) (gone!)) 1000))))

(defn play!
  "Start scene `code` in a loaded frame. Gives `:frame!` to show the scene a
   frame of its world, and `:close!`. `fault!` gets what is wrong with the
   scene, or nil when it answers again."
  [^js frame code me {:keys [input! presence! fault!]}]
  (let [channel (js/MessageChannel.) port (.-port1 channel)
        answered (atom (js/performance.now)) silent? (atom false)
        beat (js/setInterval
              #(if (> (- (js/performance.now) @answered) 6000)
                 (do (reset! silent? true) (fault! "The scene does not respond."))
                 (.postMessage port #js {:type "ping"}))
              2000)]
    (set! (.-onmessage port)
          (fn [e]
            (let [^js m (.-data e)]
              (case (.-type m)
                "pong" (do (reset! answered (js/performance.now))
                           (when @silent? (reset! silent? false) (fault! nil)))
                "input" (input! (.-value m) (.-n m))
                "presence" (presence! (.-value m))
                "failed" (fault! (str "The scene failed: " (.-message m)))
                nil))))
    ;; The frame announced itself before its load event, so start at once.
    (.postMessage (.-contentWindow frame) #js {:type "simmis:scene" :code code :me (clj->js me)} "*" #js [(.-port2 channel)])
    {:frame! (fn [f] (.postMessage port #js {:type "frame" :frame f}))
     :close! (fn [] (js/clearInterval beat) (.close port))}))
