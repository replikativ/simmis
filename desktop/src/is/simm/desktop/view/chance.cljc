(ns is.simm.desktop.view.chance
  "Repeatable chance that is the same on the server and in a browser.
   `hash` of a number differs between them, so this hashes the printed key.")

(defn- times32 [a b]
  #?(:clj (unchecked-multiply-int (unchecked-int a) (unchecked-int b)) :cljs (js/Math.imul a b)))
(defn- xor [a b] #?(:clj (bit-xor (unchecked-int a) (unchecked-int b)) :cljs (bit-xor a b)))
(defn- right [h n]
  #?(:clj (unsigned-bit-shift-right (bit-and (long h) 0xffffffff) n) :cljs (unsigned-bit-shift-right h n)))
(defn- mix [h]
  (let [h (times32 (xor h (right h 16)) 0x85ebca6b) h (times32 (xor h (right h 13)) 0xc2b2ae35)] (xor h (right h 16))))
(defn- digest [h ^String s]
  (loop [i 0 h h]
    (if (< i (count s))
      (recur (inc i) (times32 (xor h #?(:clj (int (.charAt s i)) :cljs (.charCodeAt s i))) 0x01000193)) h)))

(defn luck
  "Gives a function from any key to a number in [0, 1), the same for the same
   seed, tick and key."
  [seed tick]
  (let [start (digest (digest 0x811c9dc5 (str seed)) (str "/" tick "/"))]
    (fn [k] (/ (+ 0.5 (right (mix (digest start (pr-str k))) 0)) 4294967296.0))))
