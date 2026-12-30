(ns is.simm.desktop.art
  "Compose images and texture sheets from data and supplied bytes. The Run writes the result through
   its ordinary file tools. No paths, network, fonts or callbacks."
  (:require [is.simm.desktop.scene-assets :as assets])
  (:import [java.awt BasicStroke Color Graphics2D RenderingHints]
           [java.awt.geom Ellipse2D$Double Path2D$Double Rectangle2D$Double]
           [java.awt.image BufferedImage]
           [java.io ByteArrayInputStream ByteArrayOutputStream]
           [javax.imageio IIOImage ImageIO ImageReader ImageWriter ImageWriteParam]
           [javax.imageio.stream MemoryCacheImageInputStream MemoryCacheImageOutputStream]))

(defn- check [ok message]
  (when-not ok (throw (ex-info message {:reason :invalid}))))

(defn- decode [^bytes raw pixels-left]
  (check (and (bytes? raw) (<= 1 (alength raw) assets/max-size)) "Supply up to 4 MiB of PNG, JPEG or simple WebP bytes")
  ;; A stable copy ties the digest to the bytes we decode. Ignore optional
  ;; metadata and check the pixel budget before allocating the raster.
  (let [raw (aclone raw)]
    (with-open [stream (MemoryCacheImageInputStream. (ByteArrayInputStream. raw))]
      (let [^ImageReader reader (first (iterator-seq (ImageIO/getImageReaders stream)))]
        (check reader "Expected PNG, JPEG or simple WebP")
        (try
          (let [mime (case (.getFormatName reader) "png" "image/png" "JPEG" "image/jpeg" "webp" "image/webp" nil)]
            (check mime "Expected PNG, JPEG or simple WebP")
            ;; Extended WebP can contain a separate canvas and multiple frames.
            (when (= "image/webp" mime)
              (check (and (>= (alength raw) 16) (#{"VP8 " "VP8L"} (String. raw 12 4 "US-ASCII")))
                     "Use a simple WebP still, PNG or JPEG"))
            (.setInput reader stream true true)
            (let [w (.getWidth reader 0) h (.getHeight reader 0)]
              (check (and (<= 1 w 8192) (<= 1 h 8192) (<= (* w h) pixels-left))
                     "Images exceed 8192 per side or 8388608 input pixels together")
              {:image (.read reader 0) :width w :height h :mime mime :bytes (alength raw) :sha256 (assets/sha256 raw)}))
          (catch clojure.lang.ExceptionInfo e (throw e))
          (catch Exception _ (check false "Cannot decode PNG, JPEG or simple WebP"))
          (finally (.dispose reader)))))))

(defn inspect
  "Decode PNG, JPEG or simple WebP bytes. Return dimensions, MIME type, byte count and SHA-256."
  [raw]
  (dissoc (decode raw 8388608) :image))

(defn jpeg
  "Encode opaque still-image bytes at integer quality 1–100. Returns :jpeg bytes,
   :quality, :source metadata and the same output fields as inspect. Keep the original."
  [raw quality]
  (check (and (integer? quality) (<= 1 quality 100)) "JPEG quality must be an integer from 1 to 100")
  (let [{:keys [^BufferedImage image width height] :as source} (decode raw 8388608)
        rgb (BufferedImage. width height BufferedImage/TYPE_INT_RGB)
        row (int-array width)
        out (ByteArrayOutputStream.)]
    ;; An opaque composition may still have an alpha channel. Check actual
    ;; pixels while converting to sRGB and never silently flatten a cutout.
    (dotimes [y height]
      (.getRGB image 0 y width 1 row 0 width)
      (dotimes [x width]
        (check (= -1 (bit-shift-right (aget row x) 24))
               "JPEG needs opaque pixels. Keep PNG or compose over a solid background."))
      (.setRGB rgb 0 y width 1 row 0 width))
    (let [^ImageWriter writer (first (iterator-seq (ImageIO/getImageWritersByFormatName "jpeg")))]
      (check writer "No JPEG writer")
      (try
        (with-open [stream (MemoryCacheImageOutputStream. out)]
          (.setOutput writer stream)
          (let [params (doto (.getDefaultWriteParam writer)
                         (.setCompressionMode ImageWriteParam/MODE_EXPLICIT)
                         (.setCompressionQuality (float (/ quality 100.0))))]
            (.write writer nil (IIOImage. rgb nil nil) params)))
        (finally (.dispose writer))))
    (check (<= (.size out) assets/max-size) "JPEG exceeds the scene file limit")
    (let [result (.toByteArray out)]
      {:jpeg result :quality quality :source (dissoc source :image)
       :width width :height height :mime "image/jpeg" :bytes (alength result)
       :sha256 (assets/sha256 result)})))

(defn- inputs [sources]
  (check (and (map? sources) (<= (count sources) 16)
              (every? #(and (string? %) (<= 1 (count %) 128)) (keys sources))
              (every? bytes? (vals sources))
              (<= (reduce + (map alength (vals sources))) assets/max-total))
         "Supply a map of up to 16 short names to image bytes, 8 MiB total")
  (loop [remaining (seq sources) left 8388608 result {}]
    (if-let [[id raw] (first remaining)]
      (let [{:keys [width height] :as source} (decode raw left)]
        (recur (next remaining) (- left (* width height)) (assoc result id source)))
      result)))

(defn- rectangle? [r]
  (and (vector? r) (= 4 (count r)) (every? integer? r)
       (pos? (r 2)) (pos? (r 3))))

(defn- place! [^Graphics2D g sources [_ id crop dest :as command]]
  (let [{:keys [^BufferedImage image width height]} (get sources id)
        region (if (nil? crop) [0 0 width height] crop)]
    (check (and (= 4 (count command)) (string? id) image) "Use [:image name crop destination] with a supplied image")
    (check (and (rectangle? region) (every? #(<= 0 % 8192) region)
                (<= (+ (region 0) (region 2)) width) (<= (+ (region 1) (region 3)) height))
           "Crop must be nil or a rectangle inside the image")
    (check (and (rectangle? dest) (every? #(<= -4096 % 4096) dest))
           "Give destination [x y width height] in integer pixels from -4096 to 4096")
    (let [[x y w h] dest [sx sy sw sh] region]
      (.drawImage g (.getSubimage image sx sy sw sh) (int x) (int y) (int w) (int h) nil))))

(defn- shape! [^Graphics2D g command]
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

(defn- paint! [^BufferedImage tile shapes sources]
  (let [g (.createGraphics tile)]
    (try
      (.setRenderingHint g RenderingHints/KEY_ANTIALIASING RenderingHints/VALUE_ANTIALIAS_ON)
      (.setRenderingHint g RenderingHints/KEY_INTERPOLATION RenderingHints/VALUE_INTERPOLATION_BILINEAR)
      (doseq [command shapes]
        (if (and (vector? command) (= :image (first command)))
          (place! g sources command)
          (shape! g command)))
      (finally (.dispose g)))))

(defn- tile! [^BufferedImage image [x y w h] shapes sources]
  (paint! (.getSubimage image x y w h) shapes sources)
  ;; Copy the outermost pixels, including the corners, to limit filtering bleed.
  (doseq [i (range pad) j (range y (+ y h))]
    (.setRGB image (- x i 1) j (.getRGB image x j))
    (.setRGB image (+ x w i) j (.getRGB image (+ x w -1) j)))
  (doseq [i (range pad) j (range (- x pad) (+ x w pad))]
    (.setRGB image j (- y i 1) (.getRGB image j y))
    (.setRGB image j (+ y h i) (.getRGB image j (+ y h -1)))))

(defn- encode [^BufferedImage image sources]
  (let [out (ByteArrayOutputStream.)]
    (with-open [stream (MemoryCacheImageOutputStream. out)]
      (check (ImageIO/write image "png" stream) "No PNG writer"))
    (check (<= (.size out) assets/max-size) "PNG exceeds the scene file limit")
    (let [png (.toByteArray out)]
      (cond-> {:png png :width (.getWidth image) :height (.getHeight image) :sha256 (assets/sha256 png)}
        (seq sources) (assoc :sources (update-vals sources #(dissoc % :image)))))))

(defn- work! [n w h]
  (check (and (<= n 4096) (<= (* n w h) 67108864)) "Too many shapes for this image size"))

(defn compose
  "Paint ordered shapes and [:image name crop destination] layers without padding.
   Sources map names to bytes. Crop is nil for the full image."
  [w h shapes sources]
  (check (and (every? integer? [w h]) (<= 1 w 2048) (<= 1 h 2048)
              (<= (* w h) 1048576) (vector? shapes))
         "Use a vector of shapes and up to 2048 per side and 1048576 pixels")
  (work! (count shapes) w h)
  (let [inputs (inputs sources)
        image (BufferedImage. w h BufferedImage/TYPE_INT_ARGB)]
    (paint! image shapes inputs)
    (encode image inputs)))

(defn sheet
  "Draw [name shapes] tiles in row order. Returns PNG bytes, their digest,
   sheet dimensions and named [x y width height] regions in top-left pixels."
  ([w h columns tiles] (sheet w h columns tiles {}))
  ([w h columns tiles sources]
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
     (work! (reduce + (map (comp count second) tiles)) w h)
     (let [inputs (inputs sources)
           image (BufferedImage. width height BufferedImage/TYPE_INT_ARGB)
           regions (into {} (map-indexed (fn [i [name shapes]]
                                           (let [r [(+ pad (* dx (mod i columns))) (+ pad (* dy (quot i columns))) w h]]
                                             (tile! image r shapes inputs)
                                             [name r])) tiles))]
       (assoc (encode image inputs) :regions regions)))))

(def functions {'sheet #'sheet 'inspect #'inspect 'compose #'compose 'jpeg #'jpeg})
