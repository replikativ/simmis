(ns is.simm.desktop.research
  "Reviewable public observations. Neither a prompt nor a tool argument
   can set the URL, headers, request body, credential or executable code."
  (:require [clojure.string :as str]
            [dvergr.effects :as effects]
            [dvergr.sandbox.ns.io :as sandbox]
            [hasch.core :as hasch]
            [jsonista.core :as json]
            [org.replikativ.spindel.core :as sp]))

(def sources
  {"vancouver-weather"
   {:title "Vancouver weather" :provider "Open-Meteo"
    :url "https://api.open-meteo.com/v1/forecast?latitude=49.28&longitude=-123.12&current=temperature_2m,precipitation&timezone=America%2FVancouver"}
   "tech-headlines"
   {:title "Hacker News front page" :provider "Algolia"
    :url "https://hn.algolia.com/api/v1/search?tags=front_page&hitsPerPage=5"}})

(def schedules
  {"preview" {:interval 300000 :limit 3 :label "Every 5 minutes · 3 checks"}
   "hourly" {:interval 3600000 :limit 6 :label "Hourly · 6 checks"}
   "daily" {:interval 86400000 :limit 7 :label "Every 24 hours · 7 checks"}})

(defn suggestion [source frequency]
  (when-let [feed (sources source)]
    (when-let [schedule (schedules frequency)]
      (let [spec (merge feed schedule {:source source :frequency frequency})]
        (assoc spec :revision (str (hasch/uuid [::v1 spec])))))))

(defn current? [{:keys [source frequency] :as spec}]
  (and (some? spec) (= spec (suggestion source frequency))))

(def tool
  {:name "suggest_automation"
   :description (str "Suggest one read-only public check for room admin review. No scheduling or fetch until approved. Each result posts to this channel as a threaded reply. "
                     (str/join ". " (for [[id feed] sources] (str id " = " (:title feed) " (" (:url feed) ")"))) ". "
                     (str/join ". " (for [[id s] schedules] (str id " = " (:label s))))
                     ". First check on approval. For one-time lookups instead use clojure_eval with http/get on the appropriate public URL. Do not substitute a different location, topic, alert or time.")
   :parameters {:type "object" :additionalProperties false
                :properties {:source {:type "string" :enum (vec (keys sources))}
                             :frequency {:type "string" :enum (vec (keys schedules))}}
                :required ["source" "frequency"]}})

(defn- summarize [source data]
  (case source
    "vancouver-weather"
    (let [{t "temperature_2m" p "precipitation" at "time"} (get data "current")]
      (when (and (number? t) (number? p) (string? at) (re-matches #"[0-9T:-]{10,24}" at))
        (str t " °C · " p " mm precipitation · " at " Vancouver")))
    "tech-headlines"
    (let [titles (->> (get data "hits") (keep #(get % "title")) (filter string?)
                      (remove str/blank?) (take 5) (map #(subs % 0 (min 140 (count %)))))]
      (when (seq titles) (str/join "\n" titles)))))

(defn observe! [world {:keys [source url] :as spec}]
  (when-not (current? spec) (throw (ex-info "Source changed" {:reason :stale})))
  (let [sink (effects/make-sink)
        boundary (effects/boundary-resolver nil sink
                   {:world #(effects/world-handlers world) :world-sink #(effects/world-sink world)})
        get! (sandbox/http-requester
              {:effects boundary :allowed-domains #{(re-find #"^https://[^/]+" url)}
               :fixture-transport (:transport (sp/get-in-world world [::sandbox/http-fixture]))})
        response (get! {:url url :method :get :as :bytes :max-bytes 262144 :timeout 8000})
        summary (when (= 200 (:status response))
                  (summarize source (json/read-value (:body response))))]
    (when-not summary (throw (ex-info "Unexpected source response" {:reason :invalid})))
    {:summary summary :observed (System/currentTimeMillis)
     :digest (str (hasch/uuid (:body response)))}))
