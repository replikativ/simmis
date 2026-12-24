(ns is.simm.desktop.ui.routes
  "How the desktop names a model route and what choosing it means.")

(defn label [route]
  (case route "luna" "Luna" "rehearsal" "Local rehearsal" route))

(defn notice
  "What this model in a room means for the people in it, or nil when nothing
   leaves the machine."
  [route]
  (when (and route (not= "rehearsal" route))
    (str "Agents answer with " (label route) ". What they read is sent to its provider, and the owner's credit pays.")))
