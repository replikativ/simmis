(ns is.simm.desktop.scene-assets
  "A scene can read only the media it names under NAME.assets/. Resolve
   once before startup, so loading a frame never needs a network capability."
  (:require [clojure.string :as str]
            [is.simm.desktop.large :as large])
  (:import [java.security MessageDigest]
           [java.util Base64 HexFormat]))

(defn sha256 [^bytes raw]
  (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") raw)))

(def ^:private formats
  {"glb" "model/gltf-binary" "webp" "image/webp" "jpg" "image/jpeg" "jpeg" "image/jpeg"
   "png" "image/png" "ktx2" "image/ktx2" "ogg" "audio/ogg" "wav" "audio/wav" "mp3" "audio/mpeg"})

(def max-size (* 4 1024 1024))
(def max-total (* 8 1024 1024))

(defn- problem! [message]
  (throw (ex-info message {::problem true})))

(defn- media-type [path]
  (when (and (<= 1 (count path) 160)
             (every? #(re-matches #"[a-zA-Z0-9][a-zA-Z0-9._-]*" %) (str/split path #"/" -1)))
    (get formats (some-> (second (re-find #"\.([^.]+)$" path)) str/lower-case))))

(defn plan
  "Validate all declarations before reading any media. Keep each relative name once, in order."
  [code]
  (let [names (->> (str/split-lines code)
                   (keep #(second (re-matches #"[ \t]*// @asset[ \t]+(.*)" %)))
                   (map str/trim) distinct (take 33) vec)]
    (when (> (count names) 32) (problem! "A scene can declare up to 32 assets."))
    (doseq [path names]
      (when-not (media-type path)
        (problem! (str "Invalid scene asset name or format: " (subs path 0 (min 160 (count path)))))))
    {:names names :max-size max-size :max-total max-total}))

(defn bundle
  "Resolve declared assets under base.assets, or by name for supplied data when base is nil."
  [base code read!]
  (try
    (let [{:keys [names max-size max-total]} (plan code)]
      (when (seq names)
        (let [left (volatile! max-total)]
          {:items
           (mapv (fn [name]
                   (let [mime (media-type name)
                         path (if base (str base ".assets/" name) name)
                         ^bytes raw (read! path)]
                     (when (or (not (bytes? raw)) (large/pointer raw))
                       (problem! (str "Scene asset unavailable: " path)))
                     (when (or (> (alength raw) max-size) (neg? (vswap! left - (alength raw))))
                       (problem! (str "Scene asset exceeds 4 MiB per file or 8 MiB in total: " path)))
                     [name mime (.encodeToString (Base64/getEncoder) raw)]))
                 names)})))
    (catch clojure.lang.ExceptionInfo e
      (if (::problem (ex-data e)) {:problem (ex-message e)} (throw e)))))
