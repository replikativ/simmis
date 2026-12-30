(ns is.simm.desktop.art-test
  (:require [clojure.test :refer [deftest is]]
            [dvergr.sandbox :as sandbox]
            [is.simm.desktop.art :as art]
            [is.simm.desktop.library :as library])
  (:import [java.io ByteArrayInputStream]
           [java.security MessageDigest]
           [java.util HexFormat]
           [javax.imageio ImageIO]))

(def tiles [["front" [[:rect "#ffee22" -5 -5 60 60]]]
            ["side" [[:oval "#cc3322" 0 0 16 16]]]
            ["roof" [[:poly "#234567" 0 0 16 0 8 16] [:line "#ffeedd" 0 8 16 8 2]]]])

(deftest a-sheet-in-the-runs-interpreter
  (let [ctx (sandbox/create-base-ctx)
        _ (library/inject! ctx nil)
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

(deftest compose-in-the-runs-interpreter
  (let [ctx (sandbox/create-base-ctx)
        _ (library/inject! ctx nil)
        {:keys [value]} (sandbox/eval-code
                         ctx "(require '[simmis.art :as art])
                              (let [src (art/compose 2 1 [[:rect \"#ff0000\" 0 0 1 1]
                                                          [:rect \"#00ff00\" 1 0 1 1]] {})
                                    raw (:png src) images {\"a\" raw}
                                    layers [[:image \"a\" nil [0 0 2 1]]
                                            [:image \"a\" [1 0 1 1] [2 0 2 1]]
                                            [:rect \"#0000ff\" 3 0 1 1]]]
                                [(art/inspect raw)
                                 (art/compose 4 1 layers images)
                                 (art/sheet 4 1 1 [[\"trim\" layers]] images)])")
        [info picture sheet] value
        pixels (fn [result x y]
                 (let [image (ImageIO/read (ByteArrayInputStream. (:png result)))]
                   (mapv #(bit-and 0xffffff (.getRGB image (+ x %) y)) (range 4))))]
    (is (= [2 1 "image/png"] ((juxt :width :height :mime) info)))
    (is (= #{"a"} (set (keys (:sources picture)))))
    (is (= info (get-in picture [:sources "a"]) (get-in sheet [:sources "a"])))
    (is (= #{:bytes :sha256 :width :height :mime} (set (keys info))))
    (is (= [0xff0000 0x00ff00 0x00ff00 0x0000ff] (pixels picture 0 0) (pixels sheet 4 4)))
    (is (= (:sha256 picture) (:sha256 (art/inspect (:png picture)))))))

(deftest a-run-can-encode-an-opaque-texture
  (let [ctx (sandbox/create-base-ctx)
        _ (library/inject! ctx nil)
        {:keys [jpeg source quality] :as result}
        (:value (sandbox/eval-code ctx "(require '[simmis.art :as art])
                                         (art/jpeg (:png (art/compose 20 12 [[:rect \"#ff0000\" 0 0 20 12]] {})) 91)"))
        raw (:png (art/compose 20 12 [[:rect "#ff0000" 0 0 20 12]] {}))]
    (is (= (art/inspect raw) source))
    (is (= 91 quality))
    (is (= (art/inspect jpeg) (dissoc result :jpeg :source :quality)))
    (is (= ["image/jpeg" 20 12] ((juxt :mime :width :height) result)))
    (is (= (:sha256 result) (:sha256 (art/jpeg raw 91))))
    (let [pixel (.getRGB (ImageIO/read (ByteArrayInputStream. jpeg)) 10 6)]
      (is (< 245 (bit-and 255 (bit-shift-right pixel 16))))
      (is (< (bit-and 255 pixel) 10)))
    (doseq [q [nil "90" 0 101 0.95]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"quality" (art/jpeg raw q))))
    (doseq [alpha ["00" "fe"]]
      (let [layer [:rect (str "#113355" alpha) 0 0 1 1]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"opaque" (art/jpeg (:png (art/compose 1 1 [layer] {})) 95)))))
    (is (thrown? clojure.lang.ExceptionInfo (art/jpeg "file.png" 80)))
    (with-redefs [is.simm.desktop.scene-assets/max-size (alength raw)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"JPEG exceeds" (art/jpeg raw 90))))))

(deftest jpeg-and-input-bounds
  (let [out (java.io.ByteArrayOutputStream.)
        _ (ImageIO/write (java.awt.image.BufferedImage. 20 10 java.awt.image.BufferedImage/TYPE_INT_RGB) "jpeg" out)
        raw (.toByteArray out)
        info (art/inspect raw)]
    (is (= ["image/jpeg" 20 10 (alength raw)] ((juxt :mime :width :height :bytes) info)))
    (is (= (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") raw)) (:sha256 info)))
    (doseq [invalid ["path.png" nil (byte-array 0) (.getBytes "fake") (byte-array 4194305)
                     (java.util.Arrays/copyOf raw 32)]]
      (is (thrown? clojure.lang.ExceptionInfo (art/inspect invalid))))
    (doseq [command [[:image "other" nil [0 0 1 1]] [:image "x" [1 0 20 1] [0 0 1 1]]
                     [:image "x" [-1 1 2 2] [0 0 1 1]] [:image "x" nil [0 0 0 1]]
                     [:image "x" false [0 0 1 1]] [:image "x" nil [0 0 1 1.1]]]]
      (is (thrown? clojure.lang.ExceptionInfo (art/compose 2 2 [command] {"x" raw}))))
    (doseq [sources [{"x" "url"} (zipmap (map str (range 17)) (repeat raw))
                     (zipmap ["a" "b" "c"] (repeat (byte-array 3000000)))]]
      (is (thrown? clojure.lang.ExceptionInfo (art/compose 1 1 [] sources))))
    (is (thrown? clojure.lang.ExceptionInfo (art/compose 2048 2048 [] {})))))

(deftest a-webp-still-goes-into-a-png
  ;; A single red pixel encoded with WebPEncodeLosslessRGB.
  (let [raw (.decode (java.util.Base64/getDecoder) "UklGRhwAAABXRUJQVlA4TA8AAAAvAAAAAAcQ/Y/+ByKi/wEA")
        result (art/compose 10 10 [[:image "pixel" nil [0 0 10 10]]] {"pixel" raw})
        image (ImageIO/read (ByteArrayInputStream. (:png result)))]
    (is (= "image/webp" (get-in result [:sources "pixel" :mime])))
    (is (= (unchecked-int 0xffff0000) (.getRGB image 5 5)))
    (aset-byte raw 15 (byte (int \X)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"simple WebP" (art/inspect raw)))))

(deftest check-the-pixel-budget-before-decoding
  ;; A header larger than the remaining budget must fail before any pixel read.
  (let [header (fn [width height]
                 (let [raw (:png (art/compose 1 1 [] {}))]
                   (doto (java.nio.ByteBuffer/wrap raw)
                     (.putInt 16 width)
                     (.putInt 20 height))
                   raw))]
    (doseq [src [{"wide" (header 8193 1)}
                 {"big" (header 4096 2049)}
                 (array-map "small" (:png (art/compose 1 1 [] {})) "large" (header 4096 2048))]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"input pixels" (art/compose 1 1 [] src))))))
