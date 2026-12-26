(ns is.simm.desktop.issues
  "What people and assistants of a room have to solve. An issue lives in the
   journal of its room and is seen by whoever can read the room. One person or
   assistant is responsible, others can help. Whoever is responsible says that
   it is solved, and whoever raised it agrees. That is always a person, so the
   word of an assistant alone never closes an issue."
  (:require [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.agents :as agents]))

(def ops #{:raise-issue :change-issue :settle-issue})
(def stages "Where people put an open issue." ["todo" "doing" "waiting"])
(def ^:private shown-log 20)
(def ^:private shown-done 10)

(defn- require! [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- date? [s]
  (try (= s (str (java.time.LocalDate/parse s))) (catch java.time.DateTimeException _ false)))

(defn- assistants [s] (into {} (comp (filter :active) (map (juxt :id identity))) (agents/visible s)))
(defn- members-of [{:keys [members]}] (into {} (comp (filter :active) (map (juxt :actor identity))) members))

(defn decider
  "Who agrees that an issue is solved: whoever raised it, or the owner of the
   room once that person has left."
  [{:keys [owner] :as host} {:keys [by]}]
  (if (contains? (members-of host) by) by owner))

(defn- rights [host actor {:keys [stage solved owner] :as issue}]
  (let [decides? (= actor (decider host issue)) done? (= "done" stage)]
    (cond-> #{}
      (and (not done?) (not solved) (or decides? (nil? owner) (= actor owner))) (conj :solved)
      (and solved (not done?) decides?) (conj :agreed)
      (and (or solved done?) (or decides? (and done? (= actor owner)))) (conj :reopened))))

(defn prepare
  "Check a command against the room, and add what it depends on: the time, and
   whether it closes the issue. Replaying the journal needs nothing else."
  [{:keys [state] :as host} {:keys [op issue basis actor title owner helpers due answer] :as cmd}]
  (let [s @state current (get-in s [:issues issue])
        known? #(or (contains? (members-of host) %) (contains? (assistants s) %))]
    (when title (require! (not (str/blank? title)) :invalid))
    (when-not (str/blank? owner) (require! (known? owner) :invalid))
    (require! (every? #(or (known? %) (some #{%} (:helpers current))) helpers) :invalid)
    (when-not (str/blank? due) (require! (date? due) :invalid))
    (when-not (= op :raise-issue)
      (require! current :missing)
      (require! (= basis (:version current)) :stale))
    (when (= op :change-issue) (require! (not= "done" (:stage current)) :invalid))
    (when (= op :settle-issue) (require! (contains? (rights host actor current) (keyword answer)) :denied))
    (assoc cmd :outcome (cond-> {:at (System/currentTimeMillis)}
                          (= op :settle-issue) (assoc :done? (or (= "agreed" answer)
                                                                 (and (= "solved" answer) (= actor (decider host current)))))))))

(defn- given [s] (when-not (str/blank? s) s))

(defn- changed [issue {:keys [title owner helpers due stage] :as row}]
  (let [has? (partial contains? row)
        owner' (if (has? :owner) (given owner) (:owner issue))]
    (cond-> (assoc issue :owner owner')
      (has? :title) (assoc :title title)
      (has? :due) (assoc :due (given due))
      true (assoc :helpers (vec (remove #{owner'} (distinct (if (has? :helpers) helpers (:helpers issue))))))
      ;; Somebody took it, or gave it back.
      (and (has? :owner) (not stage)) (assoc :stage (cond (nil? owner') "todo" (= "todo" (:stage issue)) "doing" :else (:stage issue)))
      stage (assoc :stage stage)
      ;; What was said to be solved is worked on again.
      (or stage (has? :owner)) (dissoc :solved))))

(defn- settled [issue {:keys [actor answer] {:keys [at done?]} :outcome}]
  (cond-> issue
    (and (= "solved" answer) (nil? (:owner issue))) (assoc :owner actor)
    (= "solved" answer) (assoc :solved {:by actor :at at})
    done? (assoc :stage "done" :closed at)
    (= "reopened" answer) (-> (dissoc :solved :closed) (assoc :stage (if (:owner issue) "doing" "todo")))))

(defn project [s {:keys [op command issue actor position outcome message] :as row}]
  (let [id (if (= op :raise-issue) command issue)
        ;; the message that stands for a new issue in the room
        post (or message (str (hasch/uuid [::post command])))
        entry (merge {:by actor :at (:at outcome) :op op} (select-keys row [:title :owner :helpers :due :stage :answer :note]))
        update-issue (fn [i]
                       (-> (case op
                             :raise-issue (changed {:id id :by actor :at (:at outcome) :stage "todo" :said (:title row)
                                                    :message post :posted? (nil? message) :log []}
                                                   row)
                             :change-issue (changed i row)
                             :settle-issue (settled i row))
                           (assoc :version position)))
        before (get-in s [:issues id]) after (update-issue before)
        ;; Choosing what was already chosen is not worth a line.
        same (when (= op :change-issue) (filter #(= (% before) (% after)) [:title :owner :helpers :due :stage]))
        entry (apply dissoc entry same)
        news? (some #(contains? entry %) [:title :owner :helpers :due :stage :answer])]
    (cond-> (assoc-in s [:issues id] (cond-> after news? (update :log conj entry)))
      (= op :raise-issue) (assoc-in [:issue-posts post] id))))

(defn view
  "One issue as this person sees it, with the names to show."
  [{:keys [people] :as host} s actor {:keys [stage solved] :as issue}]
  (let [who (fn [id] (when id
                       (let [a (get-in s [:roster id])]
                         (cond-> {:id id :name (or (:name a) (get people id) "Somebody")} a (assoc :assistant? true)))))
        rights (rights host actor issue)]
    (-> (select-keys issue [:id :title :due :at :closed :version :message])
        (assoc :stage (if (and solved (not= "done" stage)) "review" stage)
               :by (who (:by issue)) :owner (who (:owner issue)) :helpers (mapv who (:helpers issue))
               :mine? (boolean (or (= actor (:owner issue)) (some #{actor} (:helpers issue)) (:agreed rights)))
               :can (vec (sort (map name rights)))
               :log (mapv #(cond-> (update % :by who) (:owner %) (update :owner who) (:helpers %) (update :helpers (partial mapv who)))
                          (take-last shown-log (:log issue))))
        (cond-> solved (assoc :solved (update solved :by who) :decider (who (decider host issue)))))))

(defn listing
  "The issues of one room, and who can be asked to solve them."
  [{:keys [state] :as host} actor]
  (let [s @state
        {done true open false} (group-by #(= "done" (:stage %)) (vals (:issues s)))]
    {:who (into (mapv #(select-keys % [:id :name :assistant?]) (for [{:keys [actor name]} (vals (members-of host))] {:id actor :name name}))
                (for [{:keys [id name]} (vals (assistants s))] {:id id :name name :assistant? true}))
     :rows (mapv (partial view host s actor)
                 (concat (sort-by (juxt #(or (:due %) "9999") :at) open)
                         (take shown-done (sort-by :closed > done))))}))
