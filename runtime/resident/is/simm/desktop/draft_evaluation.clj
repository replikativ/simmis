(ns is.simm.desktop.draft-evaluation
  "An offer names a file on one draft and a trusted measurement. Only the
   room owner can select it. The host supplies the checker."
  (:require [clojure.string :as str]
            [dvergr.agent.checks :as checks]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.worlds :as worlds]
            [is.simm.rooms.review-host :as review]))

(defn- text! [bytes]
  (or (files/decode bytes) (throw (ex-info "Expected a text file" {:reason :invalid}))))

(defn text-check
  "Register an authored Dvergr expectation on the UTF-8 file. The host
   approves the data and scope. Use public expectations, as the ID hashes them."
  [label expect]
  (checks/validate! expect)
  {:label label :cases 1 :basis [:checks/expect :text-v1 expect]
   :check (fn [bytes]
            (if (:holds? (checks/evaluate expect (text! bytes))) 1 0))})

(def ^:private replay
  {:label "Replay twice · seed 7 · 1 second" :cases 1
   :basis [::replay 1 worlds/hz 7 1 []]
   :check (fn [bytes]
            (if (:mismatch (worlds/verified-sample (text! bytes) 7 1 [])) 0 1))})

(defn- offers [registry room {:keys [id memory status version tip paths]}]
  (when (= :draft status)
    (for [path paths
          {:keys [label cases basis check]}
          (cond-> (vec (get registry [room memory path]))
            (str/ends-with? path ".model.clj") (conj replay))
          :when (and (string? label) (<= 1 (count label) 120) (pos-int? cases) basis (fn? check))]
      {:id (str (hasch/uuid [::offer room memory id version tip path label cases basis]))
       :label label :path path :cases cases :check check})))

(defn choices [registry room draft]
  (let [removed (into #{} (keep #(when (= :removed (:change %)) (:path %))) (:changes draft))]
    (into [] (comp (remove #(removed (:path %))) (map #(dissoc % :check)))
          (offers registry room draft))))

(defn progress [{:keys [revision-plan status run measurement workflow published?]} active]
  (merge (:evaluation revision-plan)
         (select-keys workflow [:batch])
         (or measurement
             {:phase (cond
                       (#{:running :stopping} status) :waiting
                       (:batch workflow) (if published? :batch-ready :incomplete)
                       (= run active) :checking
                       :else :interrupted)})))

(defn resolve! [registry room draft id]
  (let [matches (filter #(= id (:id %)) (offers registry room draft))]
    (when-not (= 1 (count matches))
      (throw (ex-info "Draft or evaluation changed" {:reason :stale})))
    (first matches)))

(defn measure!
  "Run outside the room lock. Recover the pinned checker from trusted
   configuration, then let the review program verify receipt and output."
  [invoke! registry room {:keys [actor command run context revision-plan agent route workflow
                                 memory-authority measurement]}]
  (let [{:keys [review memory version tip evaluation]} revision-plan
        draft (cond-> (assoc revision-plan :id review)
                (:output workflow) (assoc :paths [(:output workflow)]))
        {:keys [id path cases check]} (resolve! registry room draft (:id evaluation))]
    (review/measure! (cond-> {:invoke! invoke! :room room :actor actor :evaluation id :cases cases :check check}
                       (:batch workflow)
                       (assoc :experiment (assoc (:batch workflow) :generation
                                                (get-in memory-authority [:bounds [memory :main] :generation]))
                              :resume measurement))
                     {:run run :command command
                      :basis {:proposal review :memory memory :version version :tip tip
                              :path path :agent agent :route route :digest (:digest context)}})))
