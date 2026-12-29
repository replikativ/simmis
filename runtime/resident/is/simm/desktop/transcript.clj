(ns is.simm.desktop.transcript
  "A bounded WebVTT speech transcript. One meeting is one citable room post."
  (:require [clojure.string :as str]
            [is.simm.desktop.contract :as limits]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Invalid meeting transcript" {:reason :invalid}))))

(defn- millis [s]
  (let [[_ h m sec ms] (re-matches #"(?:(\d{2,6}):)?([0-5]\d):([0-5]\d)\.(\d{3})" s)]
    (check ms)
    (+ (* 3600000 (parse-long (or h "0"))) (* 60000 (parse-long m))
       (* 1000 (parse-long sec)) (parse-long ms))))

(defn- cue [block]
  (let [lines (str/split-lines block)
        [timing & speech] (if (str/includes? (first lines) "-->") lines (next lines))
        [_ start end] (re-matches #"(\S+)[ \t]+-->[ \t]+(\S+)(?:[ \t]+.*)?" (or timing ""))
        _ (check start)
        from (millis start)
        text (str/trim (str/join " " speech))
        [_ speaker words] (re-matches #"<v(?:\.[^ >]+)? +([^>]+)>(.*)" text)
        words (if speaker (str/trim (str/replace words #"</v>$" "")) text)]
    (check (and (< from (millis end)) (not (str/blank? words))
                (not (str/includes? words "-->")) (not (str/includes? words "<v "))))
    [from (str start " – " end "  " (when speaker (str speaker ": ")) words)]))

(defn- webvtt [title source]
  (let [[header & blocks] (-> source (str/replace #"^\uFEFF" "")
                              (str/replace #"\r\n?" "\n") str/trimr
                              (str/split #"\n(?:[ \t]*\n)+"))
        cues (mapv cue (remove #(re-find #"^NOTE(?:\s|$)" %) blocks))]
    (check (and (re-matches #"WEBVTT(?:[ \t][^\n]*)?" header)
                (seq cues) (apply <= (map first cues))))
    (str "Meeting transcript · " (str/trim title) "\n" (str/join "\n" (map second cues)))))

(defn post-text [title source format]
  (check (not (re-find #"[\p{Cntrl}\u2028\u2029]" title)))
  (let [text (if (= format "narration")
               (str "Screen narration · " (str/trim title) "\n" source)
               (webvtt title source))]
    (when (> (count text) limits/wiki-batch-chars)
      (throw (ex-info "Meeting exceeds one wiki batch" {:reason :limit})))
    text))

(defn- label [s]
  (if (str/blank? s) "Unknown speaker"
      (str/replace (str/trim s) #"\s+" " ")))

(defn- sections [lines]
  ;; Split only between utterances. Keep space for the same meeting header
  ;; and a part number on every independently citable wiki input.
  (reduce (fn [parts line]
            (let [last-part (peek parts)
                  joined (str last-part (when last-part "\n") line)]
              (check (<= (count line) (- limits/wiki-batch-chars 512)))
              (if (or (empty? parts) (> (count joined) (- limits/wiki-batch-chars 512)))
                (conj parts line)
                (conj (pop parts) joined))))
          [] lines))

(defn spoken
  "What was said while `who` shared their screen, from lines that each start with
   their time."
  [start end who lines]
  (when (seq lines)
    (let [parts (sections lines)
          instant #(str (java.time.Instant/ofEpochMilli %))]
      (mapv (fn [n body]
              (str "Meeting · " (instant start) " – " (instant end)
                   (when (< 1 (count parts)) (str " · " (inc n) "/" (count parts)))
                   "\nParticipants · " (label who) " and others who could be heard\n" body))
            (range) parts))))

(defn- conference-of [room-name]
  (let [[_ id] (re-matches #"([a-f0-9-]{36})(?:@[^@/\s]+)?" (or room-name ""))]
    (check (and id (parse-uuid id)))
    id))

(defn sentence
  "One finished sentence of a running call as the transcriber of Jitsi sends it,
   or nil for what else it reports, such as that somebody came."
  [{:keys [room_name event participant timestamp transcript is_interim]}]
  (let [words (:text (first transcript))]
    (when (and (= event "SPEECH") (not is_interim) (string? words) (not (str/blank? words)))
      (check (and (int? timestamp) (<= (count words) 8000)))
      {:conference (conference-of room_name) :at timestamp
       :who (let [who (label (:name participant))] (subs who 0 (min 80 (count who)))) :text (label words)})))

(defn jigasi
  "Only accept a final LocalJsonTranscriptHandler document. A conference
   is reused across calls. The start instant identifies the occurrence."
  [{:keys [room_name start_time end_time initial_participants events]}]
  (let [conference (conference-of room_name)
        start (java.time.Instant/parse start_time)
        end (java.time.Instant/parse end_time)
        _ (check (not (.isBefore end start)))
        names (->> (concat initial_participants (map :participant events))
                   (keep :name) (map label) distinct (take 12) (str/join ", "))
        lines (for [{:keys [event participant timestamp transcript is_interim]} events
                    :when (and (= event "SPEECH") (not is_interim))
                    :let [words (:text (first transcript))]
                    :when (not (str/blank? words))]
                (str (java.time.Instant/ofEpochMilli timestamp) "  " (label (:name participant)) ": " (label words)))
        parts (sections lines)
        title (str "Meeting · " start " – " end)]
    {:conference conference :start (str start)
     :parts (mapv (fn [n body]
                    (str title (when (< 1 (count parts)) (str " · " (inc n) "/" (count parts)))
                         "\n" (when (seq names) (str "Participants · " (apply str (take 240 names)) "\n")) body))
                  (range) parts)}))

(def ^:private page-bytes "Fewer than a text file can have, for its heading." 200000)

(defn pages
  "The posts of one meeting as Markdown files, of which a very long one needs several."
  [parts]
  (let [[title who & _] (str/split-lines (first parts))
        named? (str/starts-with? (or who "") "Participants · ")
        said (mapcat #(remove (fn [line] (re-find #"^(Meeting|Participants) · " line)) (str/split-lines %)) parts)]
    (->> said
         ;; What was said is no Markdown.
         (map #(str/replace % #"([\\`*_\[\]<>#|])" "\\\\$1"))
         (reduce (fn [[pages page size] line]
                   (let [n (+ 2 (alength (.getBytes ^String line "UTF-8")))]
                     (if (and (seq page) (< page-bytes (+ size n)))
                       [(conj pages page) [line] n]
                       [pages (conj page line) (+ size n)])))
                 [[] [] 0])
         ((fn [[pages page]] (conj pages page)))
         (mapv #(str "# " (str/replace title #" · \d+/\d+$" "") "\n\n" (when named? (str who "\n\n")) (str/join "\n\n" %) "\n")))))
