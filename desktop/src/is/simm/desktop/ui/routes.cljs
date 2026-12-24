(ns is.simm.desktop.ui.routes
  "How the desktop names a model route and what choosing it means. `catalog`
   is what the server says about each route: name, provider and price.")

(defn label [catalog route]
  (if (= "rehearsal" route) "Local rehearsal" (or (get-in catalog [route :name]) route)))

(defn- dollars [n]
  (str "$" (.toFixed n (if (= n (/ (js/Math.round (* n 100)) 100)) 2 3))))

(defn price
  "\"$2.00 in, $10.00 out\", per million tokens."
  [{:keys [input output]}]
  (when (and input output) (str (dollars input) " in, " (dollars output) " out")))

(defn option-label [catalog route]
  (let [{:keys [provider] :as model} (get catalog route)]
    (if (and model (price model)) (str (label catalog route) " · " provider " · " (price model)) (label catalog route))))

(defn pricing
  "What the prices in a list of models mean, or nil when none is charged."
  [catalog route]
  (when (seq catalog)
    (str "Prices are per million tokens an agent reads and writes, at the provider's list price."
         (when-let [{:keys [above] :as long} (get-in catalog [route :long])]
           (str " " (label catalog route) " charges " (price long) " for a request above "
                (.toLocaleString above "en-US") " tokens.")))))

(defn notice
  "What this model in a room means for the people in it, or nil when nothing
   leaves the machine."
  [catalog route]
  (when (and route (not= "rehearsal" route))
    (str "Agents answer with " (label catalog route) ". What they read is sent to its provider, and the owner's credit pays.")))
