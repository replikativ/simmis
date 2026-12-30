(ns is.simm.desktop.library
  "The SCI standard library shipped with Simmis. Only explicitly listed sources
   are installed. Project code uses the workspace loader and Memory admission."
  (:require [clojure.java.io :as io]
            [dvergr.sandbox :as sandbox]
            [dvergr.model.registry :as registry]
            [is.simm.desktop.allowance :as allowance]
            [is.simm.desktop.art :as art]
            [is.simm.desktop.machine :as machine]
            [is.simm.desktop.office-api :as office]
            [is.simm.desktop.scene-assets :as assets]
            [is.simm.desktop.world-tools :as world-tools]
            [is.simm.presentation :as ui]))

(defn- bundled [lib path]
  (let [text (slurp (io/resource (str "is/simm/desktop/library/" path)) :encoding "UTF-8")]
    {:namespace lib :filename path :source text :sha256 (assets/sha256 (.getBytes text "UTF-8"))}))

;; Installation order is dependency order. The linter sees these same files.
(def sources [(bundled 'simmis.scene "simmis/scene.clj")
              (bundled 'simmis.programs "simmis/programs.clj")
              (bundled 'simmis.review "simmis/review.clj")])

(defn source
  "Return shipped SCI source by namespace symbol, or nil. With no argument list shipped namespaces and their source SHA-256."
  ([] (into {} (map (juxt :namespace :sha256)) sources))
  ([lib] (some #(when (= lib (:namespace %)) (:source %)) sources)))

(defn call-reserve
  "Opening hold in microdollars for one model, as estimated by the room. No credit is reserved. Actual dispatch depends on the request. Unknown models return nil."
  [model]
  (when (and (string? model) (registry/get-model model))
    (allowance/reserve-for model)))

(defn ui-guide
  "Read how to compose forms, dashboard reports, notebooks and custom scenes."
  []
  (slurp (io/resource "is/simm/desktop/ui.md") :encoding "UTF-8"))

(def primitives
  {'simmis.office office/functions
   'simmis.runs {'call-reserve #'call-reserve}
   'simmis.art art/functions
   'simmis.ui {'guide #'ui-guide 'compose #'ui/compose}
   'simmis.simulation {'trial #'world-tools/trial}
   'simmis.camera {'draw #'world-tools/draw-frames 'asset-plan #'world-tools/asset-plan}
   'simmis.machine {'status #'machine/status 'fingerprint #'machine/fingerprint
                    'monotonic-ms #'machine/monotonic-ms}
   'simmis.library {'source #'source}})

(defn exposed [v]
  ;; Dvergr reads this metadata for sandbox/doc and sandbox/namespaces.
  (with-meta @v (select-keys (meta v) [:arglists :doc])))

(defn inject! [ctx _]
  (doseq [[lib bindings] primitives]
    (sandbox/add-namespace! ctx lib (update-vals bindings exposed)))
  (doseq [{:keys [source]} sources]
    (sandbox/load-source! ctx source)))
