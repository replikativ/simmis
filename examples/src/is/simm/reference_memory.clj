(ns is.simm.reference-memory
  "Offline pilot for a curated DBpedia extract. No network or room access.
   Build a fresh reference Memory and retrieve by alias at an immutable cut."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [jsonista.core :as json]))

(defn- check [x]
  (when-not x (throw (ex-info "Invalid reference extract" {}))))

(defn- page [{:keys [iri labels]}]
  (check (and (string? iri) (re-matches #"https?://dbpedia\.org/resource/[A-Za-z0-9_%.~-]{1,256}" iri)
              (vector? labels) (<= 1 (count labels) 16)
              (every? #(and (string? %) (not (str/blank? %)) (<= (count %) 256)
                            (not (re-find #"[\r\n]" %))) labels)))
  (let [id (hasch/uuid [::resource iri])]
    {:path (str "Resources/" id ".md")
     :text (str "---\nsimmis-id: " id "\naliases: " (json/write-value-as-string labels)
                "\n---\n[DBpedia](" iri ")\n")}))

(defn install!
  "Trusted operator, isolated empty store only. Publish the whole subset
   together so the revision identifies the exact external evidence."
  [conn entries]
  (check (and (vector? entries) (<= 1 (count entries) 100) (= "empty" (files/head conn))))
  (let [pages (mapv page entries)
        sources (into {} (map (juxt :path :text)) pages)
        _ (check (= (count entries) (count sources)))
        digest (str (hasch/uuid sources))
        command {:command (str (random-uuid)) :path (:path (first pages))
                 :basis "empty" :text digest}
        result (files/publish-files! conn "reference-import" command
                                     (fn [_] [sources (constantly [])]))]
    {:revision (get-in result [:receipt :revision]) :digest digest}))

(defn lookup [conn {:keys [revision]} label]
  (check (string? revision))
  (let [{:keys [matches more?]} (files/knowledge conn {:revision revision :alias label})]
    {:revision revision :more? more?
     :candidates (mapv (fn [{:keys [path identity]}]
                         (let [text (:text (files/document conn {:revision revision :path path}))
                               iri (second (re-find #"(?m)^\[DBpedia\]\((https?://dbpedia\.org/resource/[^)]+)\)$" text))]
                           (check (and identity iri (= identity (str (hasch/uuid [::resource iri])))))
                           {:id identity :path path :iri iri})) matches)}))
