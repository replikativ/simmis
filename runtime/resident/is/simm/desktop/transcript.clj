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

(defn post-text [title source]
  (check (not (re-find #"[\p{Cntrl}\u2028\u2029]" title)))
  (let [[header & blocks] (-> source (str/replace #"^\uFEFF" "")
                              (str/replace #"\r\n?" "\n") str/trimr
                              (str/split #"\n(?:[ \t]*\n)+"))
        cues (mapv cue (remove #(re-find #"^NOTE(?:\s|$)" %) blocks))]
    (check (and (re-matches #"WEBVTT(?:[ \t][^\n]*)?" header)
                (seq cues) (apply <= (map first cues))))
    (let [text (str "Meeting transcript · " (str/trim title) "\n" (str/join "\n" (map second cues)))]
      (when (> (count text) limits/wiki-batch-chars)
        (throw (ex-info "Meeting exceeds one wiki batch" {:reason :limit})))
      text)))
