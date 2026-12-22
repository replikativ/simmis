;; Bundled, deterministic speakers. No room history, tools or model grant.
(require '[org.replikativ.spindel.core :as sp]
         '[room :as room]
         '[clojure.string :as str])

(defn answer [{:keys [persona content]}]
  (let [topic (str/trim (str/replace content #"^(?:/ask\s+)?(?:@[\w-]+[, :]*\s*)+" ""))
        subject (if (str/blank? topic) "this request" (subs topic 0 (min 240 (count topic))))]
    (case persona
      "secretary" (str "Draft follow-up\n- [ ] " subject "\n- [ ] Confirm owner and due date.\n\nNo reminder has been scheduled.")
      "researcher" (str "Research question — " subject "\n\nWhat baseline, comparison group and source would let us test this?")
      "reviewer" (str "Review — " subject "\n\n- [ ] Verify the evidence.\n- [ ] Record uncertainties.\n- [ ] Identify who can approve."))))

(sp/task
  (loop [cursor inbox]
    (when-let [[event tail] (sp/await cursor)]
      (room/commit (:id event) nil (answer event))
      (recur tail))))
