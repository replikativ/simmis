(ns is.simm.desktop.graph-mirror
  "Microsoft Graph v1.0 root delta for one OneDrive or SharePoint document
   library. The caller supplies a transport. No live account offer yet."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Incomplete drive delta" {}))))

(defn- identifier [s]
  (check (and (string? s) (re-matches #"[a-zA-Z0-9!_-]{1,256}" s)))
  s)

(defn- update-node [drive nodes {:keys [id deleted root parentReference name file folder size eTag remoteItem]}]
  (identifier id)
  ;; Never retain download URLs or follow a shared item into another drive.
  (if deleted
    (dissoc nodes id)
    (let [parent (when-not root (identifier (:id parentReference)))]
      (check (and (or root (= drive (:driveId parentReference)))
                  (string? name) (seq name) (or file folder remoteItem)))
      (assoc nodes id
             (cond-> {:id id :name name :parent parent}
               remoteItem (assoc :skipped :remote)
               (and folder (not remoteItem)) (assoc :folder true)
               (and file (not remoteItem))
               (merge (if (and (nat-int? size) (<= size files/max-bytes))
                        {:version eTag :max-bytes size}
                        {:skipped :size})))))))

(defn- folders [nodes node]
  (loop [parent (:parent node) names () seen #{}]
    (check (and (< (count seen) 100) (not (seen parent))))
    (if-not parent
      (vec names)
      (when-let [folder (nodes parent)]
        (check (:folder folder))
        (recur (:parent folder) (if (:parent folder) (conj names (:name folder)) names)
               (conj seen parent))))))

(defn- delta [request drive cursor]
  (let [path (str "/v1.0/drives/" (identifier drive) "/root/delta")
        base (str "https://graph.microsoft.com" path)]
    (loop [link (:link cursor) nodes (or (:nodes cursor) {}) seen #{}]
      (check (and (< (count seen) 100) (not (seen link))))
      (let [page (request (or link base))
            next-link (get page (keyword "@odata.nextLink"))
            end (get page (keyword "@odata.deltaLink"))
            target (or next-link end)
            rows (:value page)]
        (if (and (= 410 (:status page)) cursor)
          (delta request drive nil)
          (do
            (check (and (vector? rows) (not (and end next-link))
                        (string? target) (<= (count target) 16384)
                        (or (str/starts-with? target (str base "?"))
                            (str/starts-with? target (str base "(token=")))))
            (let [nodes (reduce (partial update-node drive) nodes rows)]
              (check (<= (count nodes) 2500))
              (if next-link
                (recur next-link nodes (conj seen link))
                ;; Apply a page set before removing orphans. Descendants of
                ;; a renamed folder need not appear again in the feed.
                (let [reachable (into {} (filter (fn [[_ n]] (folders nodes n))) nodes)]
                  (check (= 1 (count (filter #(and (nil? (:parent %)) (:folder %)) (vals reachable)))))
                  {:nodes reachable :link end})))))))))

(defn scan [request download {:keys [drive]} cursor]
  (let [{:keys [nodes] :as current} (delta request drive cursor)]
    {:rows (vec (for [[_ node] nodes :when (not (:folder node))]
                  (assoc (dissoc node :parent) :folders (folders nodes node))))
     :download! (fn [{:keys [id max-bytes]}]
                  (let [data (download (str "https://graph.microsoft.com/v1.0/drives/" drive "/items/"
                                            (identifier id) "/content") max-bytes)]
                    (check (= max-bytes (alength ^bytes data)))
                    data))
     :finish! (fn []
                (let [after (delta request drive current)]
                  (check (= nodes (:nodes after)))
                  after))}))
