(ns is.simm.view.program
  "Runs a view that somebody wrote in a Memory, in an interpreter without any
   host access. The view describes what it shows as plain data. What it wants
   done it can only ask for, and only while it answers an event.

   The browser runs this in a worker and draws what comes out with its kit. The
   server runs the same for the agent who writes the view."
  (:require [clojure.math :as math]
            [clojure.string :as str]
            [is.simm.view.parts :as parts]
            [sci.core :as sci]
            #?@(:cljs [[goog.string :as gstring] [goog.string.format]])))

(def ^:private numbers
  "Called directly, the same in both places."
  {'sin math/sin 'cos math/cos 'tan math/tan 'asin math/asin 'acos math/acos 'atan math/atan 'atan2 math/atan2
   'sinh math/sinh 'cosh math/cosh 'tanh math/tanh 'exp math/exp 'expm1 math/expm1 'log math/log 'log10 math/log10 'log1p math/log1p
   'sqrt math/sqrt 'cbrt math/cbrt 'pow math/pow 'hypot math/hypot 'floor math/floor 'ceil math/ceil 'rint math/rint 'round math/round
   'signum math/signum 'to-radians math/to-radians 'to-degrees math/to-degrees 'floor-mod math/floor-mod 'floor-div math/floor-div})

(def ^:private core
  "What the interpreter leaves out in a browser."
  {'abs abs 'parse-long parse-long 'parse-double parse-double 'parse-boolean parse-boolean 'parse-uuid parse-uuid
   'update-vals update-vals 'update-keys update-keys 'NaN? NaN? 'infinite? infinite?
   'format (fn [text & args] #?(:cljs (apply gstring/format text args) :clj (apply format text args)))})

(defn- node [tag]
  (fn [& args]
    (let [attrs? (and (map? (first args)) (not (::tag (first args))))]
      {::tag tag :attrs (if attrs? (first args) {}) :children (if attrs? (rest args) args)})))

(def ^:dynamic ^:private *asked* "What the event at hand asks for, nil outside of one." nil)

(defn- ask! [what]
  (when-not *asked* (throw (ex-info (str "app/" (:op what) " works only in a handler such as on-click") {})))
  (vswap! *asked* conj what)
  nil)

(defn load!
  "Evaluates `text` and gives a program: `:view`, `:sources`, and what changes
   while it runs. `options` are more for the interpreter."
  [text options]
  (let [ctx (sci/init (merge {:deny '[eval load-string load-file js* set!]
                              :namespaces {'clojure.core core 'clojure.math numbers
                                           'el (into {} (map (fn [t] [t (node (str t))])) parts/tags)
                                           'ui (into {} (map (fn [t] [t (node (str "ui/" t))])) (keys parts/parts))
                                           'app {'send! (fn [value] (ask! {:op "send!" :value value}))
                                                 'save! (fn [source record] (ask! {:op "save!" :source (name source) :record record}))
                                                 'open! (fn [path] (ask! {:op "open!" :path path}))}}}
                             options))
        space (or (second (re-find #"\(ns\s+([^\s()]+)" text)) "user")
        found (fn [name] (sci/eval-string* ctx (str "(some-> (resolve '" space "/" name ") deref)")))]
    (sci/eval-string* ctx text)
    (let [view (found "view") sources (or (found "sources") {})]
      (when-not (fn? view) (throw (ex-info "The view defines no function view" {})))
      (when-not (and (map? sources) (every? string? (vals sources)))
        (throw (ex-info "sources must be a map such as {:requests \"Requests\"}" {})))
      {:view view :sources sources :input {} :round 0 :tables {} :seen 0})))

(defn- describe
  "`[tree handlers]`: what to show as data, and the functions in it under where
   they stand."
  [x]
  (let [handlers (volatile! {})]
    (letfn [(value [v at]
              (cond (fn? v) (do (vswap! handlers assoc at v) {:handler at})
                    (map? v) (into {} (map (fn [[k v]] (let [k (if (keyword? k) (name k) (str k))] [(keyword k) (value v (str at "." k))]))) v)
                    (coll? v) (into [] (map-indexed #(value %2 (str at "." %1))) v)
                    (keyword? v) (name v)
                    (symbol? v) (str v)
                    :else v))
            (kids [children at]
              (into [] (comp (map-indexed vector)
                             (mapcat (fn [[i c]]
                                       (cond (or (nil? c) (boolean? c)) nil
                                             (and (coll? c) (not (::tag c))) (kids c (str at "/" i))
                                             :else [(show c (str at "/" (if-let [k (:key (:attrs c))] (str "k" k) i)))]))))
                    children))
            (show [x at]
              (if-let [tag (::tag x)]
                [tag (assoc (value (dissoc (:attrs x) :key) at) :key at) (kids (:children x) at)]
                (str x)))]
      (let [tree (first (kids [x] ""))] [tree @handlers]))))

(defn show
  "The program after it described itself again. `:round` counts what is new."
  [{:keys [view input] :as program}]
  (let [[tree handlers] (describe (view input))
        {:keys [round] :as program} (cond-> program (not= tree (:tree program)) (-> (update :round inc) (assoc :tree tree)))]
    ;; A click may be on its way for something that was shown a moment ago.
    (update program :tables #(-> % (assoc round handlers) (dissoc (- round 20))))))

(defn hear
  "Lets the program answer an event. Gives the program and what it asks for."
  [program {:keys [round handler value n]}]
  (let [program (assoc program :seen n) asked (volatile! [])]
    (if-let [f (get-in program [:tables round handler])]
      (do (binding [*asked* asked] (f value))
          [(show program) @asked])
      [program []])))

(defn words
  "What went wrong, with the place in the code."
  [e]
  (let [{:keys [line column]} (ex-data e)]
    (str (or (ex-message e) (str e)) (when line (str " (line " line (when column (str ", column " column)) ")")))))
