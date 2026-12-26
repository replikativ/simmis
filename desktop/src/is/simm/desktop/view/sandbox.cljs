(ns is.simm.desktop.view.sandbox
  "Runs in a worker of its own. It evaluates a view that somebody wrote in a
   Memory and describes what it shows as plain data. The page draws that, so
   the code never holds an element, a session or an address. What it wants done
   it can only ask for, and only while it answers an event."
  (:require [clojure.string :as str]
            [is.simm.desktop.view.interpreter :as interpreter]))

(def ^:private tags
  '[div span p h2 h3 h4 ul ol li strong em small code pre table thead tbody tr th td])
(def ^:private parts
  "The components of `kit.cljs`."
  '[row column card figures stepper slider choice field button chart records scene note])

(defn- node [tag]
  (fn [& args]
    (let [attrs? (and (map? (first args)) (not (::tag (first args))))]
      {::tag tag :attrs (if attrs? (first args) {}) :children (if attrs? (rest args) args)})))

(def ^:private state (atom {:input {} :round 0 :tables {} :seen 0}))
(def ^:private asked "What the event at hand asks for, nil outside of one." (atom nil))

(defn- data
  "What the page sent, with keywords for keys. The names of key figures under
   `metrics` are words for people and stay strings, as the rules wrote them."
  [x]
  (cond (array? x) (mapv data x)
        (object? x) (persistent! (reduce (fn [m k] (assoc! m (keyword k) (if (= k "metrics") (js->clj (aget x k)) (data (aget x k)))))
                                         (transient {}) (js-keys x)))
        :else x))

(defn- post! [m] (js/self.postMessage (clj->js m)))
(defn- ask! [what]
  (when-not @asked (throw (ex-info (str "app/" (:op what) " works only in a handler such as on-click") {})))
  (swap! asked conj what)
  nil)

(defn- words [e]
  (let [{:keys [line column]} (ex-data e)]
    (str (.-message e) (when line (str " (line " line (when column (str ", column " column)) ")")))))

(defn- describe
  "`x` as data for the page. Functions stay here, under where they are."
  [x path handlers]
  (letfn [(value [v at]
            (cond (fn? v) (do (vswap! handlers assoc at v) #js {:handler at})
                  (map? v) (let [o #js {}] (doseq [[k v] v] (aset o (if (keyword? k) (name k) (str k)) (value v (str at "." (if (keyword? k) (name k) k))))) o)
                  (coll? v) (into-array (map-indexed #(value %2 (str at "." %1)) v))
                  (keyword? v) (name v)
                  (symbol? v) (str v)
                  :else v))
          (kids [children at]
            (let [out #js []]
              (doseq [[i c] (map-indexed vector children)]
                (cond (nil? c) nil
                      (boolean? c) nil
                      (and (coll? c) (not (::tag c))) (doseq [k (kids c (str at "/" i))] (.push out k))
                      :else (.push out (show c (str at "/" (if-let [k (:key (:attrs c))] (str "k" k) i))))))
              out))
          (show [x at]
            (if-let [tag (::tag x)]
              #js [tag (doto (value (dissoc (:attrs x) :key) at) (aset "key" at)) (kids (:children x) at)]
              (str x)))]
    (first (kids [x] path))))

(defn- render! []
  (when-let [view (:view @state)]
    (let [handlers (volatile! {})
          tree (js/JSON.stringify (describe (view (:input @state)) "" handlers))]
      (if (= tree (:tree @state))
        (swap! state assoc-in [:tables (:round @state)] @handlers)
        (let [{:keys [round]} (swap! state #(-> % (update :round inc) (assoc :tree tree)))]
          ;; A click may be on its way for something that was shown a moment ago.
          (swap! state update :tables #(-> % (assoc round @handlers) (dissoc (- round 20))))
          (post! {:type "view" :round round :tree tree :seen (:seen @state)}))))))

(def ^:private app
  {'send! (fn [value] (ask! {:op "send!" :value value}))
   'save! (fn [source record] (ask! {:op "save!" :source (name source) :record record}))
   'open! (fn [path] (ask! {:op "open!" :path path}))})

(defn- load! [{:keys [code me]}]
  (let [found (interpreter/load! code
                                 {'el (into {} (map (fn [t] [t (node (str t))])) tags)
                                  'ui (into {} (map (fn [t] [t (node (str "ui/" t))])) parts)
                                  'app app}
                                 [])
        view (found "view")]
    (when-not (fn? view) (throw (ex-info "The view defines no function view" {})))
    (swap! state assoc :view view :input {:me me})
    (post! {:type "loaded" :sources (or (found "sources") {})})))

(defn- event! [{:keys [round handler value n]}]
  (swap! state assoc :seen n)
  (when-let [f (get-in @state [:tables round handler])]
    (reset! asked [])
    (try (if (undefined? value) (f nil) (f value))
         (doseq [what @asked] (post! (assoc what :type "ask")))
         (finally (reset! asked nil)))
    (render!))
  (post! {:type "seen" :seen n}))

(defn init! []
  (set! js/self.onmessage
        (fn [e]
          (try
            (let [{:keys [type] :as m} (data (.-data e))]
              (case type
                "load" (load! m)
                "show" (do (swap! state update :input merge (:input m)) (render!))
                "event" (event! m)))
            (catch :default e (post! {:type "failed" :message (words e)})))
          (post! {:type "done"}))))
