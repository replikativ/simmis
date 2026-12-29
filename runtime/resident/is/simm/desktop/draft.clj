(ns is.simm.desktop.draft
  "What a person's edit would change in a Memory, for a draft or a proposal.
   Nothing here writes to it."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.wiki :as wiki]
            [is.simm.desktop.hidden :as hidden]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.schema.managed :as managed]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- ordinary! [path]
  (check (and (kg/markdown? path) (not (managed/reserved? path))) :invalid))

(defn- note [snapshot revision path]
  (when-not (= "empty" revision)
    (when-let [^bytes raw (hidden/read-at snapshot (parse-uuid revision) path)]
      (check (<= (alength raw) (long files/max-text-bytes)) :limit)
      (let [text (files/decode raw)]
        (check (and text (not (files/binary? path))) :invalid)
        (check (or (managed/record-id path) (not (managed/reserved? path))) :invalid)
        text))))

(defn- heading [text]
  (some-> (re-find #"(?m)^#{1,6}\s+(\S.*)$" (or text "")) second str/trim))

(defn title
  "What to call a draft that begins with this file."
  [path text]
  (or (when (kg/markdown? path) (heading text)) (str/replace path #"^.*/|\.[^./]+$" "")))

(defn- edit
  "One edited file as `branches/propose!` takes it. The command names the
   proposal, so that repeating it makes no second one."
  [conn actor {:keys [command basis path]} text title]
  {:id (parse-uuid command) :from {:revision basis} :files {path (files/write-bytes path text)}
   :title title :message title :branch (str "edits/" (files/slug title)) :author (files/author conn actor)})

(defn suggestion
  "A person's edit of an ordinary page, or of a record as `wiki/prepare` reads it."
  [conn actor {:keys [basis path text] :as request}]
  (check (= basis (files/head conn)) :stale)
  (if (:kind request)
    (edit conn actor request (:text (wiki/prepare conn request)) (str (str/capitalize (:kind request)) " a record"))
    (let [original (do (ordinary! path) (note conn basis path))]
      (check (and original (not= text original)) :invalid)
      (edit conn actor request text (str "Edit " path)))))

(defn change
  "One edited text file as `branches/save-draft!` takes it. The Memory can have
   changed since `basis`. A new draft is named after the page unless `title` says."
  [conn {:keys [basis path text] named :title}]
  (check (and (parse-uuid basis) (not (managed/reserved? path))) :invalid)
  (let [original (note conn basis path)]
    (check (and original (not= original text)) :invalid)
    {:basis basis :files {path (files/write-bytes path text)} :message (str "Edit " path)
     :title (or (some-> named str/trim not-empty) (title path text))}))

(defn new-note
  "A page for something that somebody said."
  [conn actor command message text]
  (let [path (str "Notes/" message ".md") basis (files/head conn)]
    (ordinary! path)
    (check (nil? (note conn basis path)) :conflict)
    (edit conn actor {:command command :basis basis :path path} text (or (heading text) "New note"))))

(defn program-edit
  "Host only. Use a freshly authorized Memory grant. One change to an existing
   program, for review."
  [conn actor access {:keys [memory basis path text] :as request}]
  (check (and (= memory (:id access)) (every? #(contains? (:rights access) %) [:read :propose])) :denied)
  (check (= basis (files/head conn)) :stale)
  (check (and (string? path) (.endsWith ^String path ".clj")) :invalid)
  (let [original (note conn basis path)]
    (check (and original (not= original text)) :invalid)
    (edit conn actor request text (str "Change " path))))
