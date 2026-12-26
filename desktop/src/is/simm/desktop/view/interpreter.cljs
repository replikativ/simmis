(ns is.simm.desktop.view.interpreter
  "The interpreter for code that people and agents write in a Memory, in a
   browser. The same language as `worlds.clj` gives to rules on the server."
  (:require [clojure.math :as math]
            [goog.string :as gstring]
            [goog.string.format]
            [sci.core :as sci]))

(def math
  {'sin math/sin 'cos math/cos 'tan math/tan 'asin math/asin 'acos math/acos 'atan math/atan 'atan2 math/atan2
   'sinh math/sinh 'cosh math/cosh 'tanh math/tanh 'exp math/exp 'expm1 math/expm1 'log math/log 'log10 math/log10 'log1p math/log1p
   'sqrt math/sqrt 'cbrt math/cbrt 'pow math/pow 'hypot math/hypot 'floor math/floor 'ceil math/ceil 'rint math/rint 'round math/round
   'signum math/signum 'to-radians math/to-radians 'to-degrees math/to-degrees 'floor-mod math/floor-mod 'floor-div math/floor-div})

(def core
  "What the interpreter leaves out in a browser."
  {'abs abs 'parse-long parse-long 'parse-double parse-double 'parse-boolean parse-boolean 'parse-uuid parse-uuid
   'update-vals update-vals 'update-keys update-keys 'NaN? NaN? 'infinite? infinite?
   'format (fn [text & args] (apply gstring/format text args))})

(defn load!
  "Evaluates `text` and gives a function from a name to what it defines, or nil."
  [text namespaces deny]
  (let [ctx (sci/init {:deny (into '[eval load-string load-file js* set!] deny)
                       :namespaces (merge {'clojure.core core 'clojure.math math} namespaces)})
        space (second (re-find #"\(ns\s+([^\s()]+)" text))]
    (sci/eval-string* ctx text)
    (fn [name] (sci/eval-string* ctx (str "(some-> (resolve '" (or space "user") "/" name ") deref)")))))
