(ns is.simm.desktop.transport
  "One owner for the current session's requests and observation loop.
   A reconnect always reads a fresh snapshot. Writes are never auto-retried."
  (:require [cljs.reader :as edn]))

(defn- post! [token path data abort]
  (let [timer (js/setTimeout #(.abort abort) 30000)]
    (-> (js/fetch path
                  #js {:method "POST" :body (pr-str data) :signal (.-signal abort)
                       :headers (clj->js (cond-> {"Content-Type" "application/edn"}
                                           token (assoc "Authorization" (str "Bearer " token))))})
        (.then (fn [r]
                 (cond
                   (= 401 (.-status r)) {:error :signed-out}
                   (or (= 400 (.-status r)) (.-ok r)) (-> (.text r) (.then edn/read-string))
                   :else {:error :unavailable})))
        (.catch (fn [_] {:error :unavailable}))
        (.finally #(js/clearTimeout timer)))))

(defn- request-data! [token path data ^js abort]
  ;; Each idle tab used to hold one HTTP/1.1 connection for 20 seconds.
  ;; Share only the right to wait for a given wakeup, never session data.
  ;; New cursors must not block readers catching up on an older cursor.
  (if (and (= path "/observe") (:cursor data) (.-locks js/navigator))
    (let [start (js/performance.now)
          signal (.-signal abort)]
      (-> (.request (.-locks js/navigator) (str "simmis.observe." (:cursor data))
                    #js {:signal signal}
                    (fn [_]
                      ;; After waiting behind another tab, reconcile immediately
                      ;; even if its poll ended on timeout without a cursor change.
                      (post! token path (if (> (- (js/performance.now) start) 1000)
                                          (dissoc data :cursor) data) abort)))
          (.catch (fn [_] {:error :unavailable}))))
    (post! token path data abort)))

(defn- reuse-files [previous result]
  ;; Only within this subscription. The server checks the actor and attachment
  ;; generation before each unchanged response. A denial drops the old data.
  (if-not (:browsers result) result
          (update result :browsers
                  (fn [entries]
                    (into {} (for [[pane entry] entries
                                   :let [old (get previous pane)]]
                               [pane (if (and (get-in entry [:data :unchanged?])
                                              (= (:request old) (:request entry)))
                                       old entry)]))))))

(defn open! [on-expired!]
  (let [requests (atom {})
        timer (atom nil)
        generation (atom 0)
        clear! (fn []
                 (swap! generation inc)
                 (js/clearTimeout @timer)
                 (doseq [a (vals (first (reset-vals! requests {})))] (.abort a)))]
    (letfn [(request! [token path data reply!]
              (let [abort (js/AbortController.)
                    key (if (= path "/command") abort path)
                    old (get (first (swap-vals! requests assoc key abort)) key)]
                (when old (.abort old))
                (.then (request-data! token path data abort)
                       (fn [response]
                         (when (identical? abort (get @requests key))
                           (swap! requests dissoc key)
                           (if (and token (= :signed-out (:error response)))
                             (do (clear!) (on-expired!))
                             (reply! response)))))))
            (observe! [token interest subscription apply! previous]
              (js/clearTimeout @timer)
              (let [epoch (swap! generation inc)]
                (request! token "/observe" (merge interest subscription)
                          (fn [{:keys [error cursor] :as result}]
                          ;; Roster reconciliation can subscribe again during apply!.
                            (let [result (reuse-files previous result)
                                  status (apply! result)
                                  heads (into {} (for [[pane entry] (:browsers result)
                                                       :let [head (get-in entry [:data :head])]
                                                       :when head] [pane head]))]
                              (when (= epoch @generation)
                                (cond
                                  (= :resync status) (observe! token interest {} apply! nil)
                                  (or error (nil? cursor)) (reset! timer (js/setTimeout #(observe! token interest {} apply! nil) 2000))
                                  :else (observe! token interest {:cursor cursor :after (:position result) :heads heads}
                                                  apply! (:browsers result)))))))))]
      {:stop! clear!
       :login! (fn [credentials reply!] (request! nil "/login" credentials reply!))
       :logout! (fn [token] (clear!) (post! token "/logout" {} (js/AbortController.)))
       :subscribe! (fn [token interest apply!] (observe! token interest {} apply! nil))
       :send! (fn [token command reply!] (request! token "/command" command reply!))})))
