;; A deterministic local speaker. Its only input is the addressed message.
(require '[org.replikativ.spindel.core :as sp]
         '[room :as room]
         '[clojure.string :as str])

(defn intake [fields]
  (let [reported (set (str/split (str/lower-case fields) #"[\s,]+"))
        missing (remove reported ["name" "contact" "summary"])]
    (if (seq missing)
      (str "Intake checklist — confirm " (str/join ", " missing)
           ". Use the Intake form for the details. A person must review the enquiry.")
      "All three fields were reported. Check them in Intake and request human review. I haven't submitted anything.")))

(defn research [topic]
  (if (or (str/blank? topic) (> (count topic) 160))
    "Give me a short topic, e.g. @guide research callback delays."
    (str "Research plan — " topic
         "\n1. State a testable hypothesis and a baseline."
         "\n2. Choose a metric and a comparison period."
         "\n3. Record the evidence, uncertainty and a result that would change your mind.")))

(defn answer [content]
  (let [[command args] (str/split (str/trim content) #"\s+" 2)]
    (case (str/lower-case command)
      "intake" (intake (or args ""))
      "research" (research args)
      "Try @guide intake name contact to check missing fields, or @guide research <topic> for a plan. I only read this message.")))

(sp/task
  (loop [cursor inbox]
    (when-let [[event tail] (sp/await cursor)]
      (room/commit (:id event) nil (answer (:content event)))
      (recur tail))))
