(ns is.simm.schema.page
  "Managed records use the wiki page profile. The schema determines which
   strings denote references. Only the managed writer can publish row facts."
  (:require [clojure.string :as str]
            [is.simm.documents.identity :as identity]
            [lesart.markdown.syntax :as md]
            [is.simm.documents.metadata :as metadata]
            [is.simm.schema.value :as value]
            [jsonista.core :as json]))

(defn- require! [x]
  (or x (throw (ex-info "Invalid managed page" {:reason :invalid-record}))))

(defn- fields [{:keys [ids schema]}]
  (into {} (for [{k :name :keys [dom codom]} (concat (:attrs schema) (:homs schema))]
             [(ids k) {:alias (str (namespace k) "." (name k))
                       :type (ids dom) :codom codom}])))

(defn- scalar [v]
  ;; JSON flow values are YAML. Keep date-like strings, "yes", multi-line
  ;; text and Unicode line separators literal through the YAML reader.
  (str/escape (json/write-value-as-string v)
              {\u0085 "\\u0085" \u2028 "\\u2028" \u2029 "\\u2029"}))

(defn encode [definition id {:keys [roles values body card]}]
  (let [fs (fields definition)
        props (into (sorted-map)
                    (for [[k v] values :let [{:keys [alias type]} (require! (fs k))]]
                      [alias [(if (vector? v) (mapv value/to-page v) (value/to-page v)) (array-map "id" (str k) "type" (str type))]]))]
    (str "---\nsimmis-id: " id "\n"
         (apply str (for [[alias [v]] props] (str alias ": " (scalar v) "\n")))
         "simmis:\n  version: 1\n  types: " (scalar (mapv str (sort roles))) "\n"
         (when card (str "  card: " (scalar (mapv str card)) "\n"))
         (when (seq props)
           (str "  properties:\n"
                (apply str (for [[alias [_ binding]] props]
                             (str "    " alias ": " (scalar binding) "\n")))))
         "---\n" body)))

(defn decode [definition id text]
  (let [{:keys [properties to]} (md/frontmatter text)
        {:keys [document-id status page]} (metadata/decode properties #{})
        {:keys [bindings values types card]} page
        fs (fields definition)
        aliases (into {} (map (fn [[k f]] [(:alias f) k])) fs)]
    (require! (and (= :ready status) (= id document-id)
                   (empty? (get-in properties ["simmis" "blocks"]))
                   (= (set (keys bindings)) (set (keys values)))))
    (cond->
     {:roles (set types) :body (subs text to)
      :values
      (into {}
            (for [[alias {:keys [id declaring-type]}] bindings
                  :let [{:keys [type codom]} (require! (fs id))
                        ;; A schema rename may leave a historical alias.
                        _ (require! (and (= type declaring-type) (= id (get aliases alias id))))
                        value (values alias)
                        parse (fn [x]
                                (let [v (if (value/kinds codom) (value/from-page codom x) (identity/canonical-uuid x))]
                                  (require! (some? v))
                                  v))]]
              [id (if (sequential? value) (mapv parse value) (parse value))]))}
      card (assoc :card card))))
