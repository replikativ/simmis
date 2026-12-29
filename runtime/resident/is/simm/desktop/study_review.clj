(ns is.simm.desktop.study-review
  "Use ordinary Memory proposals as the two human decisions in a study."
  (:require [is.simm.desktop.operations :as ops]
            [is.simm.simulation.evaluation :as evaluation])
  (:import [java.util Base64]))

(defn- accepted! [host actor {:keys [version tip path] :as pin} page]
  (let [request (select-keys pin [:memory :proposal :version])
        read! #(ops/invoke! host actor :read-proposal (merge request %))
        {:keys [status shown changes decided-by decided] :as row} (:proposal (read! {}))]
    (when-not (and (= status :accepted) decided-by decided
                   (= (:proposal pin) (:id row))
                   (= tip (:tip row) (:oid shown)) (= version (:version row) (:number shown))
                   (some #(= path (:path %)) changes)
                   (= (.encodeToString (Base64/getEncoder) (.getBytes ^String page "UTF-8"))
                      (get-in (read! {:path path :side "after"}) [:document :base64])))
      (throw (ex-info "Expected this exact page in an accepted proposal" {})))
    (select-keys row [:id :version :tip :opened :decided :decided-by])))

(defn comparison-page [decision score]
  (str (evaluation/review-page score)
       "\nForecast proposal `" (:id decision) "` at `" (:tip decision) "`.\n"))

(defn evaluate!
  "Verify the accepted forecast before asking the host for observations.
   The reader is responsible for current source rights and release policy."
  [host actor pin forecast read-observations!]
  (let [decision (accepted! host actor pin (evaluation/forecast-page forecast))
        score (evaluation/score forecast (read-observations!))]
    {:decision decision :score score
     :page (comparison-page decision score)}))

(defn checked!
  "Reconstruct both decisions for this reader. Fail closed on stale pins,
   missing access or a changed comparison. Never cache a model-wide badge."
  [host actor forecast-pin review-pin forecast read-observations!]
  (when-not (and (= (:memory forecast-pin) (:memory review-pin))
                 (not= (:proposal forecast-pin) (:proposal review-pin)))
    (throw (ex-info "Expected separate proposals in the same Memory" {})))
  (let [{:keys [decision score page]} (evaluate! host actor forecast-pin forecast read-observations!)
        review (accepted! host actor review-pin page)]
    (when-not (< (:decided decision) (:opened review))
      (throw (ex-info "Accept the forecast before opening its review" {})))
    {:checked? true :forecast decision :review review :comparison (:id score)}))
