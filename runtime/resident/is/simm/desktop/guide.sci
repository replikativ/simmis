;; The host pins the room checklist to the addressed message.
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

(defn check-fields [fields args]
  (if (seq fields)
    (let [reported (set (str/split (str/lower-case (or args "")) #"[\s,]+"))
          missing (remove reported fields)]
      (if (seq missing)
        (str "Checklist — confirm " (str/join ", " missing) ".")
        "All checklist fields were reported. A person must verify the details."))
    "Ask the room owner to set a checklist in Room context."))

(defn answer [content fields]
  (let [[command args] (str/split (str/trim content) #"\s+" 2)]
    (case (str/lower-case command)
      "check" (check-fields fields args)
      "intake" (intake (or args ""))
      "research" (research args)
      "Try @guide intake name contact to check missing fields, or @guide research <topic> for a plan. I only read this message.")))

(sp/task
  (loop [cursor inbox]
    (when-let [[event tail] (sp/await cursor)]
      (room/commit (:id event) nil (answer (:content event) (:fields event)))
      (recur tail))))
