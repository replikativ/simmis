;; Simmis built-in. Input is one explicitly selected room message.
(require '[org.replikativ.spindel.core :as sp] '[room :as room])

(sp/task
  (loop [cursor inbox]
    (when-let [[event tail] (sp/await cursor)]
      (room/commit (:id event) nil
        (str "# Room note\n\n" (:quotation event) "\n\n"
             "[Source message](simmis:message/" (:room event) "/" (:message event) ")\n"))
      (recur tail))))
