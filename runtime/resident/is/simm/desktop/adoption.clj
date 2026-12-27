(ns is.simm.desktop.adoption
  "Host settlement of a single Simmis-owned Memory overlay. The caller owns
   the review decision, access fence and overlay lifetime. Never also call
   merge-down! for this component."
  (:require [datahike.api :as d]
            [geschichte.repo :as repo]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg]
            [yggdrasil.adapters.geschichte :as gy]
            [yggdrasil.protocols :as p]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(defn- workspace [conn]
  (gy/workspace-id (gy/create conn)))

(defn- entries [snapshot revision]
  (if (= "empty" revision) {} (repo/tree-at snapshot (parse-uuid revision))))

(defn- inspect-overlay [parent overlay]
  (let [conn (gy/connection overlay)
        _ (check (and conn (identical? parent (gy/connection (p/peek-parent overlay)))) :denied)
        child (atom @conn)
        basis (or (p/base-ref overlay) "empty")
        revision (files/head child)
        _ (check (= basis (files/head parent)) :stale)
        graph (kg/at @child revision)
        _ (check (and (or (= basis "empty") (kg/at @parent basis))
                      (not= basis revision) graph
                      (= repo/default-branch (repo/current-ref child))
                      (:clean? (repo/status child))) :unavailable)
        before (entries parent basis)
        after (entries child revision)
        changes (into (sorted-map)
                      (for [path (into (set (keys before)) (keys after))
                            :when (not= (before path) (after path))]
                        [path (cond (nil? (after path)) :remove
                                    (nil? (before path)) :add
                                    :else :edit)]))]
    (check (seq changes) :unchanged)
    {:child child :entries after
     :cut {:parent (workspace parent) :workspace (workspace conn)
           :basis basis :revision revision :checkpoint (d/commit-id @child)
           :changes changes :graph (kg/projection-id graph (keys changes))}}))

(defn review
  "Capture the exact source checkpoint and changed paths. Call while the
   fork is quiescent. This creates neither a branch nor an approval."
  [parent overlay]
  (locking parent (:cut (inspect-overlay parent overlay))))

(defn- plan [parent overlay cut]
  (let [{:keys [child entries] actual :cut} (inspect-overlay parent overlay)
        _ (check (= cut actual) :stale)
        {:keys [revision changes]} cut
        paths (set (keys changes))
        sources (into {} (for [path paths]
                           [path (or (files/source child path revision)
                                     (repo/read-at child (parse-uuid revision) path))]))]
    [sources
     (fn [docs]
       (doseq [[path [_ content]] docs]
         (check (= content (:content (entries path))) :conflict)))]))

(defn adopt!
  "Publish one parent commit with child provenance. Pass the exact reviewed
   cut, authenticated reviewer and stable command ID under the host policy
   fence. Replaying the receipt after child release permits a nil overlay."
  [parent reviewer command cut overlay]
  (check (= (workspace parent) (:parent cut)) :denied)
  (files/publish-adoption! parent reviewer command cut
                           (fn [_] (plan parent overlay cut))))
