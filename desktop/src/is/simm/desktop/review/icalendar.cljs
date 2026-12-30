(ns is.simm.desktop.review.icalendar
  "RFC 5545 snapshots of displayed occurrences. No live links or invitations."
  (:require [clojure.string :as str]
            [is.simm.desktop.memory.transfer :as transfer]))

(defn- stamp [ms]
  (str (str/replace (subs (.toISOString (js/Date. ms)) 0 19) #"[-:]" "") "Z"))

(defn- boundary [field ms all-day?]
  (if all-day?
    (str field ";VALUE=DATE:" (subs (stamp ms) 0 8))
    (str field ":" (stamp ms))))

(defn- summary [title]
  (-> title
      (str/replace #"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]" "")
      (str/replace #"[\\;,]" #(str "\\" %))
      (str/replace #"\r\n|\r|\n" "\\n")))

(defn- fold-line [line]
  ;; Fold by UTF-8 octets, keeping surrogate pairs together. The leading
  ;; space on a continuation line counts toward the 75-octet limit.
  (loop [i 0 width 0 start 0 parts []]
    (if (= i (count line))
      (str/join "\r\n " (conj parts (subs line start)))
      (let [cp (.codePointAt line i)
            size (cond (< cp 128) 1 (< cp 2048) 2 (< cp 65536) 3 :else 4)]
        (if (> (+ size width) 75)
          (recur i 1 i (conj parts (subs line start i)))
          (recur (+ i (if (= size 4) 2 1)) (+ width size) start parts))))))

(defn- occurrence [created {:keys [uid from until all-day? title]}]
  ["BEGIN:VEVENT" (str "UID:" uid) (str "DTSTAMP:" created)
   (boundary "DTSTART" from all-day?)
   ;; RFC 5545 has whole-second precision. Preserve a positive duration
   ;; even when both instants fall within one second.
   (boundary "DTEND" (if all-day? until (max until (+ 1000 (* 1000 (js/Math.floor (/ from 1000)))))) all-day?)
   (fold-line (str "SUMMARY:" (summary title))) "END:VEVENT"])

(defn download! [events]
  (let [created (stamp (js/Date.now))
        lines (concat ["BEGIN:VCALENDAR" "VERSION:2.0" "PRODID:-//Simmis//Timelines//EN"]
                      (mapcat #(occurrence created %) events) ["END:VCALENDAR" ""])
        blob (js/Blob. #js [(str/join "\r\n" lines)] #js {:type "text/calendar;charset=utf-8"})
        url (js/URL.createObjectURL blob)]
    (try
      (transfer/download! {:path "simmis.ics"} url)
      (finally (js/setTimeout #(js/URL.revokeObjectURL url) 1000)))))
