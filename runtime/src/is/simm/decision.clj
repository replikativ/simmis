(ns is.simm.decision
  "Whether something is decided, and if not, what is missing. Proposals and the
   actions that agents ask for both come here (D4 in doc/spec.md). Everything it
   needs to know is given to it, and it only computes. Whether somebody may
   agree at all is for the organization to say.")

(defn missing
  "What has to happen before this is accepted, in the order in which one can do
   it. Nil if it is decided. The agreement is missing until then.

   `:status`   `:open` until it is decided, and `:draft` before it is proposed.
   `:seen`     The version that this person looked at, and `:tip`, the last one.
   `:parent`   The `:title` and `:status` of the proposal that it builds on.
   `:merge`    What trying it gave: a `:state`, with `:reason`, `:paths` and
               the `:results` of checks.
   `:steps`    The actions in it that would not do the same now, with what they
               say and the `:problem`.
   `:final?`   Whether the checks that wait for the acceptance have run too.
   `:agrees?`  Whether this person may agree, and `:people` who else may."
  [{:keys [status seen tip parent merge steps final? agrees? people]}]
  (when (#{:draft :open} status)
    (let [{:keys [state reason paths results]} merge
          failed (into [] (comp (filter :required)
                                (remove #(or (= :passed (:status %)) (and (not final?) (= :pending (:status %)))))
                                (map :id))
                       results)]
      (cond-> []
        (not= seen tip) (conj {:need :version})
        (and parent (not= :accepted (:status parent))) (conj (assoc (select-keys parent [:title :status]) :need :parent))
        (= :conflict state) (conj {:need :conflict :paths paths})
        (= :merged state) (conj {:need :commits})
        (seq steps) (conj {:need :steps :steps steps})
        (or (seq failed) (= [:refused :checks] [state reason])) (conj {:need :checks :checks failed})
        (and (= :refused state) (not= :checks reason)) (conj {:need :contents :reason reason :paths paths})
        (= :draft status) (conj {:need :proposal})
        true (conj (cond-> {:need :agreement :yours? (boolean agrees?)}
                     (seq people) (assoc :people (vec people))))))))

(defn refusal
  "Why the yes of this person does not decide it now, or nil if it does."
  [subject]
  (if-let [found (missing subject)]
    (some (fn [{:keys [need yours? reason]}]
            (case need
              :agreement (when-not yours? :denied)
              :version :stale
              :commits :merged
              :proposal :draft
              :contents reason
              need))
          found)
    :decided))
