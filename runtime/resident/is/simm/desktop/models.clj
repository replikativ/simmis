(ns is.simm.desktop.models
  "Which models this instance offers, and what people need to know to choose
   one: its name, who provides it and what it costs.

   An admin allows models by id or allows a whole provider by name. What a
   provider then offers is what Dvergr knows how to run there. Prices are the
   ones Dvergr charges credit at."
  (:require [clojure.string :as str]
            [dvergr.model.providers :as providers]
            [dvergr.model.registry :as registry]))

(def ^:private provider-names
  {"claude-code" "Claude Code" "codex-subscription" "Codex" "anthropic" "Anthropic"
   "openai" "OpenAI" "fireworks" "Fireworks"})

(def ^:private reserved #{"luna" "rehearsal" "off" "inherit"})

(defn- charged
  "The entry a model is charged at. A subscription has no price of its own, so
   its tokens cost what the same model costs over the provider's API."
  [{:keys [list-price-of] :as model}]
  (if list-price-of (registry/get-model list-price-of) model))

(defn- usable? [{:keys [capabilities retired] :as model}]
  (let [{:keys [input output]} (:pricing (charged model))]
    (and (not retired) (contains? capabilities :tools) (number? input) (number? output) (pos? output))))

(defn- title
  "A model's name without what the provider next to it says already."
  [{:keys [name provider]}]
  (let [of (provider-names (clojure.core/name provider))]
    (cond-> (str/replace name #"\s*\([^)]*\)$" "")
      of (str/replace (re-pattern (str "^" of " ")) ""))))

(defn- offered-by
  "One id per name: a subscription also lists its default model under an id of
   its own, which sorts first."
  [provider]
  (->> (registry/models-for-provider (keyword provider)) (filter usable?) (sort-by :id)
       (into {} (map (juxt title :id))) (sort-by key) (mapv val)))

(defn configured
  "The model ids `setting` allows, a comma-separated list of ids and provider
   names. A provider this server has no access to offers nothing, which
   `unreachable` tells."
  [setting]
  (let [names (remove str/blank? (map str/trim (str/split (or setting "") #",")))]
    (when (some reserved names) (throw (ex-info "Reserved model route" {})))
    (when (seq names)
      (providers/ensure-initialized!)
      (registry/ensure-models-loaded!))
    (into [] (comp (mapcat #(cond (not (provider-names %)) [%]
                                  (providers/registered? (keyword %)) (offered-by %)))
                   (distinct))
          names)))

(defn unreachable
  "The providers `setting` names that this server has no access to."
  [setting]
  (into [] (comp (map str/trim) (filter provider-names) (remove #(providers/registered? (keyword %))) (distinct))
        (str/split (or setting "") #",")))

(defn- describe [id]
  (when-let [{:keys [provider] :as model} (registry/get-model id)]
    (let [{:keys [pricing long-context]} (charged model)
          rates #(select-keys % [:input :output])]
      (cond-> {:name (title model)
               :provider (get provider-names (name provider) (name provider))}
        (:input pricing) (merge (rates pricing))
        long-context (assoc :long (assoc (rates (:pricing long-context)) :above (:above long-context)))))))

(defn catalog
  "What to show for each of `routes`. `aliases` names the model behind a route
   that is not a model id. Prices are US dollars per million tokens."
  [aliases routes]
  (into {} (keep (fn [route]
                   (when-let [row (and (not= "rehearsal" route) (describe (get aliases route route)))]
                     [route row])))
        routes))

(defn keep-prices-current!
  "Take today's list prices now and once a day, on a thread of its own. Until
   the first answer, and when there is none, the prices that came with Dvergr
   apply. The request says nothing about this instance."
  []
  (doto (Thread. ^Runnable (fn []
                             (while true
                               (registry/refresh-prices-from-models-dev!)
                               (Thread/sleep (* 24 60 60 1000)))))
    (.setName "simmis-prices") (.setDaemon true) .start))
