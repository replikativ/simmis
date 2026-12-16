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
                (.then (post! token path data abort)
                       (fn [response]
                         (when (identical? abort (get @requests key))
                           (swap! requests dissoc key)
                           (if (and token (= :signed-out (:error response)))
                             (do (clear!) (on-expired!))
                             (reply! response)))))))
            (observe! [token interest subscription apply!]
              (js/clearTimeout @timer)
              (let [epoch (swap! generation inc)]
                (request! token "/observe" (merge interest subscription)
                        (fn [{:keys [error cursor] :as result}]
                          ;; Roster reconciliation can subscribe again during apply!.
                          (let [status (apply! result)]
                            (when (= epoch @generation)
                              (cond
                                (= :resync status) (observe! token interest {} apply!)
                                (or error (nil? cursor)) (reset! timer (js/setTimeout #(observe! token interest {} apply!) 2000))
                                :else (observe! token interest {:cursor cursor :after (:position result)} apply!))))))))]
      {:stop! clear!
       :login! (fn [credentials reply!] (request! nil "/login" credentials reply!))
       :logout! (fn [token] (clear!) (post! token "/logout" {} (js/AbortController.)))
       :subscribe! (fn [token interest apply!] (observe! token interest {} apply!))
       :send! (fn [token command reply!] (request! token "/command" command reply!))})))
