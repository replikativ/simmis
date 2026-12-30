(ns is.simm.desktop.library
  "The SCI standard library shipped with Simmis. Only explicitly listed sources
   are installed. Project code uses the workspace loader and Memory admission."
  (:require [clojure.java.io :as io]
            [dvergr.sandbox :as sandbox])
  (:import [java.security MessageDigest]
           [java.util HexFormat]))

(defn sha256 [^bytes raw]
  (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") raw)))

(defn- bundled [lib path]
  (let [text (slurp (io/resource (str "is/simm/desktop/library/" path)) :encoding "UTF-8")]
    {:namespace lib :filename path :source text :sha256 (sha256 (.getBytes text "UTF-8"))}))

;; Installation order is dependency order. The linter sees these same files.
(def sources [(bundled 'simmis.scene "simmis/scene.clj")])

(defn source
  "Return shipped SCI source by namespace symbol, or nil. With no argument list shipped namespaces and their source SHA-256."
  ([] (into {} (map (juxt :namespace :sha256)) sources))
  ([lib] (some #(when (= lib (:namespace %)) (:source %)) sources)))

(def functions {'source #'source})

(defn install! [ctx primitives]
  (doseq [[lib bindings] (assoc primitives 'simmis.library functions)]
    (sandbox/add-namespace! ctx lib
      (update-vals bindings #(with-meta @% (select-keys (meta %) [:arglists :doc])))))
  (doseq [{:keys [source]} sources]
    (sandbox/load-source! ctx source)))
