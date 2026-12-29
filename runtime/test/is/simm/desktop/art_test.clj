(ns is.simm.desktop.art-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.sandbox :as sandbox]
            [is.simm.desktop.art :as art]
            [is.simm.desktop.memory-query :as memory])
  (:import [java.io ByteArrayInputStream]
           [java.security MessageDigest]
           [java.util HexFormat]
           [javax.imageio ImageIO]))

(def tiles [["front" [[:rect "#ffee22" -5 -5 60 60]]]
            ["side" [[:oval "#cc3322" 0 0 16 16]]]
            ["roof" [[:poly "#234567" 0 0 16 0 8 16] [:line "#ffeedd" 0 8 16 8 2]]]])

(deftest a-sheet-in-the-runs-interpreter
  (let [ctx (sandbox/create-base-ctx)
        _ (memory/inject! ctx nil)
        result (sandbox/eval-code ctx (str "(require '[simmis.art :as art]) (art/sheet 16 16 2 " (pr-str tiles) ")"))
        {:keys [png width height regions sha256]} (:value result)
        image (ImageIO/read (ByteArrayInputStream. png))
        pixel #(.getRGB image %1 %2)]
    (is (= [48 48] [width height] [(.getWidth image) (.getHeight image)]))
    (is (= {"front" [4 4 16 16] "side" [28 4 16 16] "roof" [4 28 16 16]} regions))
    (is (= (unchecked-int 0xffffee22) (pixel 0 0) (pixel 23 23) (pixel 4 4)))
    (is (= 0 (pixel 24 0) (pixel 47 47)))
    (is (= (unchecked-int 0xffcc3322) (pixel 36 12)))
    (is (= (unchecked-int 0xffffeedd) (pixel 12 36)))
    (is (= sha256 (:sha256 (art/sheet 16 16 2 tiles))
           (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") png))))))

(deftest refuse-excessive-or-invalid-work
  (doseq [args [[0 2 1 tiles] [1000 1000 2 tiles] [2041 1 1 [["x" []]]]
                [10 10 1 []] [10 10 1 (vec (repeat 65 ["x" []]))]
                [10 10 1 (conj tiles (first tiles))] [10 10 1 [["x" (repeat [])]]]
                [500 500 1 [["x" (vec (repeat 300 [:rect "#000000" 0 0 5 5]))]]]]]
    (is (thrown? clojure.lang.ExceptionInfo (apply art/sheet args))))
  (doseq [shape [[:rect "red" 0 0 5 5] [:oval "#000000" 2 2 1 ##NaN]
                 [:poly "#000000" 0 1 2 3 4] [:line "#ffffff" 1 1 2 2 -1]
                 [:unknown "#ff0000" 0 0 8 8] [:rect "#ffffff" 5 0 -1 8]]]
    (is (thrown? clojure.lang.ExceptionInfo (art/sheet 8 8 1 [["x" [shape]]])))))

(deftest transparency-and-limits
  (let [recipe [["tile" [[:rect "#ff000080" 0 0 8 8]]]]
        {:keys [png]} (art/sheet 8 8 1 recipe)
        image (ImageIO/read (ByteArrayInputStream. png))]
    (is (= 128 (bit-and 255 (bit-shift-right (.getRGB image 4 4) 24))))
    (is (= (.getRGB image 4 4) (.getRGB image 15 15)))
    (is (thrown? clojure.lang.ExceptionInfo (art/sheet 8 8 2 recipe)))))
