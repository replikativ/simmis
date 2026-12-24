(ns is.simm.desktop.ui.routes
  "How the desktop names a model route and what choosing it means."
  (:require [clojure.string :as str]))

(defn- claude
  "\"claude-code-sonnet-5-6\" reads as \"Claude Sonnet 5.6\"."
  [route]
  (when-let [[_ family version] (re-matches #"claude-code-([a-z]+)(?:-([0-9-]+))?" (or route ""))]
    (str "Claude " (str/capitalize family) (when version (str " " (str/replace version "-" "."))))))

(defn label [route]
  (case route "luna" "Luna" "rehearsal" "Local rehearsal" (or (claude route) route)))

(defn notice
  "What this model in a room means for the people in it, or nil when nothing
   leaves the machine."
  [route]
  (when (and route (not= "rehearsal" route))
    (str "Agents answer with " (label route) ". What they read is sent to its provider, and the owner's credit pays.")))
