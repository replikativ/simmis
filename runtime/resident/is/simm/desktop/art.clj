(ns is.simm.desktop.art
  "Draw texture sheets from plain data. The Run writes the result through
   its ordinary file tools. No host images, paths, fonts or callbacks."
  (:require [is.simm.desktop.scene-assets :as assets])
  (:import [java.awt BasicStroke Color Graphics2D RenderingHints]
           [java.awt.geom Ellipse2D$Double Path2D$Double Rectangle2D$Double]
           [java.awt.image BufferedImage]
           [java.io ByteArrayOutputStream]
           [java.security MessageDigest]
           [java.util HexFormat]
           [javax.imageio ImageIO]
           [javax.imageio.stream MemoryCacheImageOutputStream]))

(defn- check [ok message]
  (when-not ok (throw (ex-info message {:reason :invalid}))))

(defn- draw! [^Graphics2D g command]
  (check (and (vector? command) (<= 6 (count command) 130)) "Expected a shape vector with up to 64 points")
  (let [[op ink & args] command
        [x y w h] args]
    (check (and (string? ink) (re-matches #"#[a-fA-F0-9]{6}([a-fA-F0-9]{2})?" ink))
           "Use #RRGGBB or #RRGGBBAA")
    (check (every? #(and (number? %) (<= -4096 % 4096)) args) "Coordinates must be numbers from -4096 to 4096")
    (.setColor g (Color. (Integer/parseInt (subs ink 1 3) 16) (Integer/parseInt (subs ink 3 5) 16)
                         (Integer/parseInt (subs ink 5 7) 16) (if (= 9 (count ink)) (Integer/parseInt (subs ink 7) 16) 255)))
    (case op
      (:rect :oval)
      (do (check (and (= 4 (count args)) (pos? w) (pos? h)) "Give x y width height, with positive dimensions")
          (.fill g (if (= op :rect) (Rectangle2D$Double. x y w h) (Ellipse2D$Double. x y w h))))
      :line
      (do (check (and (= 5 (count args)) (pos? (last args)) (<= (last args) 256)) "Give x1 y1 x2 y2 thickness up to 256")
          (.setStroke g (BasicStroke. (float (last args)) BasicStroke/CAP_ROUND BasicStroke/JOIN_ROUND))
          (.draw g (doto (Path2D$Double.) (.moveTo x y) (.lineTo w h))))
      :poly
      (let [p (Path2D$Double.)]
        (check (and (even? (count args)) (<= 6 (count args))) "Give at least three pairs of polygon coordinates")
        (.moveTo p x y)
        (doseq [[u v] (partition 2 (drop 2 args))] (.lineTo p u v))
        (.fill g p))
      (check false "Use :rect, :oval, :poly or :line"))))

(def ^:private pad 4)

(defn- tile! [^BufferedImage image [x y w h] shapes]
  (let [tile (.getSubimage image x y w h)
        g (.createGraphics tile)]
    (try
      (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
      (run! #(draw! g %) shapes)
      (finally (.dispose g))))
  ;; Copy the outermost pixels, including the corners, to limit filtering bleed.
  (doseq [i (range pad) j (range y (+ y h))]
    (.setRGB image (- x i 1) j (.getRGB image x j))
    (.setRGB image (+ x w i) j (.getRGB image (+ x w -1) j)))
  (doseq [i (range pad) j (range (- x pad) (+ x w pad))]
    (.setRGB image j (- y i 1) (.getRGB image j y))
    (.setRGB image j (+ y h i) (.getRGB image j (+ y h -1)))))

(defn sheet
  "Draw [name shapes] tiles in row order. Returns PNG bytes, their digest,
   sheet dimensions and named [x y width height] regions in top-left pixels."
  [w h columns tiles]
  (check (and (vector? tiles) (<= 1 (count tiles) 64)
              (every? integer? [w h columns]) (<= 1 columns (count tiles)) (<= 1 w 2040) (<= 1 h 2040))
         "Use positive integer tile sizes, 1–64 tiles and at most one column per tile")
  (let [dx (+ w (* 2 pad)) dy (+ h (* 2 pad))
        width (* dx columns) height (* dy (inc (quot (dec (count tiles)) columns)))]
    (check (and (<= width 2048) (<= height 2048) (<= (* width height) 1048576))
           "Sheet exceeds 2048 per side or 1048576 pixels including four pixels of padding per edge")
    (doseq [tile tiles]
      (check (and (vector? tile) (= 2 (count tile)) (string? (first tile))
                  (re-matches #"[A-Za-z0-9_-]{1,64}" (first tile)) (vector? (second tile)))
             "Use [name shapes] with a short alphanumeric name and a vector of shapes"))
    (check (apply distinct? (map first tiles)) "Use distinct tile names")
    (let [n (reduce + (map (comp count second) tiles))]
      (check (and (<= n 4096) (<= (* n w h) 67108864)) "Too many shapes for this tile size"))
    (let [image (BufferedImage. width height BufferedImage/TYPE_INT_ARGB)
          regions (into {} (map-indexed (fn [i [name shapes]]
                                          (let [r [(+ pad (* dx (mod i columns))) (+ pad (* dy (quot i columns))) w h]]
                                            (tile! image r shapes)
                                            [name r])) tiles))
          out (ByteArrayOutputStream.)]
      (with-open [stream (MemoryCacheImageOutputStream. out)]
        (check (ImageIO/write image "png" stream) "No PNG writer"))
      (check (<= (.size out) assets/max-size) "PNG exceeds the scene file limit")
      (let [png (.toByteArray out)]
        {:png png :width width :height height :regions regions
         :sha256 (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") png))}))))

(def functions {'sheet #'sheet})
