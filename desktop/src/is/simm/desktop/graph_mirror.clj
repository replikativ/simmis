(ns is.simm.desktop.graph-mirror
  "Microsoft Graph v1.0 drive discovery, root delta and bounded folder reads.
   The account adapter supplies the verified read transport."
  (:require [clojure.string :as str]
            [is.simm.desktop.files :as files]))

(defn- check [ok]
  (when-not ok (throw (ex-info "Incomplete drive delta" {}))))

(defn- identifier [s]
  (check (and (string? s) (re-matches #"[a-zA-Z0-9!_-]{1,256}" s)))
  s)

(defn- update-node [drive nodes {:keys [id deleted root parentReference name file folder size eTag remoteItem package]}]
  (identifier id)
  ;; Never retain download URLs or follow a shared item into another drive.
  (if deleted
    (dissoc nodes id)
    (let [parent (when-not root (identifier (:id parentReference)))]
      (check (and (or root (= drive (:driveId parentReference)))
                  (string? name) (seq name) (or file folder remoteItem package)))
      (assoc nodes id
             (cond-> {:id id :name name :parent parent}
               remoteItem (assoc :skipped :remote)
               package (assoc :skipped :package)
               (and folder (not remoteItem) (not package)) (assoc :folder true)
               (and file (not remoteItem) (not package))
               (merge (if (and (nat-int? size) (<= size files/max-bytes))
                        {:version eTag :max-bytes size}
                        {:skipped :size})))))))

(defn- folders [nodes node]
  (loop [parent (:parent node) names () seen #{}]
    (check (and (< (count seen) 100) (not (seen parent))))
    (if-not parent
      (vec names)
      (when-let [folder (when-not (:skipped (nodes parent)) (nodes parent))]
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
            (check (and (= 200 (:status page)) (vector? rows) (not (and end next-link))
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

(def ^:private api "https://graph.microsoft.com/v1.0")

(defn- children-url [drive folder]
  (str api "/drives/" (identifier drive)
       (if folder (str "/items/" (identifier folder)) "/root") "/children"))

(defn- read-page [response url token]
  (let [more (get response (keyword "@odata.nextLink"))
        rows (:value response)]
    (check (and (= 200 (:status response)) (vector? rows) (<= (count rows) 1000)
                (or (nil? more) (and (string? more) (<= (count more) 16384)
                                     (not= token more) (str/starts-with? more (str url "?"))))))
    [rows more]))

(defn- page [request url token]
  (read-page (request (or token url)) url token))

(defn- browse [request {:keys [drive folder]} token]
  (let [parent (when drive
                 (or folder
                     (let [root (request (str api "/drives/" (identifier drive) "/root"))]
                       (check (and (= 200 (:status root)) (:root root) (:folder root)))
                       (identifier (:id root)))))
        [rows more] (page request (if drive (children-url drive folder) (str api "/me/drives")) token)]
    {:more more
     :choices (mapv (fn [{:keys [name id parentReference]}]
                      (check (and (string? name) (not (str/blank? name))))
                      (when drive
                        (check (and (= drive (:driveId parentReference))
                                    (= parent (:id parentReference)))))
                      {:name name :selection (if drive {:drive drive :folder (identifier id)}
                                                {:drive (identifier id)})})
                    (if drive (filter #(and (:folder %) (not (:package %)) (not (:remoteItem %)) (not (:deleted %))) rows)
                        rows))}))

(defn- subtree [request drive folder]
  ;; Root delta would retain names outside the selected folder. Walk only
  ;; this subtree and verify the complete inventory again before publishing.
  (let [root (request (str api "/drives/" (identifier drive) "/items/" (identifier folder)))]
    (check (and (= 200 (:status root)) (= folder (:id root)) (:folder root) (not (:package root)) (not (:remoteItem root))
                (not (:deleted root)) (= drive (get-in root [:parentReference :driveId]))))
    (loop [todo [[folder nil (get-in root [:folder :childCount]) 0]]
           nodes (update-node drive {} (assoc root :root {})) seen #{}]
      (if-let [[id token expected prior] (peek todo)]
        (do
          (check (and (< (count seen) 500) (not (seen [id token]))))
          (let [[rows more] (page request (children-url drive id) token)
                total (+ prior (count rows))
                new-nodes (reduce (fn [acc row]
                                    (check (and (= id (get-in row [:parentReference :id]))
                                                (not (contains? acc (:id row))) (not (:root row))
                                                (not (:deleted row))))
                                    (update-node drive acc row))
                                  nodes rows)
                pending (into (pop todo) (for [row rows :when (:folder (new-nodes (:id row)))]
                                           [(:id row) nil (get-in row [:folder :childCount]) 0]))]
            ;; Count every direct child across pages, including skipped items.
            (check (or (nil? expected)
                       (and (nat-int? expected) (if more (<= total expected) (= total expected)))))
            (check (<= (count new-nodes) 2500))
            (recur (cond-> pending more (conj [id more expected total])) new-nodes (conj seen [id token]))))
        {:nodes nodes}))))

(defn- scan [request download {:keys [drive folder]} cursor]
  (let [read! #(if folder (subtree request drive folder) (delta request drive %))
        {:keys [nodes] :as current} (read! cursor)
        prefix (if folder [(get-in nodes [folder :name])] [])
        item-url #(str api "/drives/" drive "/items/" (identifier %))
        checked (atom #{})
        ;; Delta propagation can lag the item endpoint, even when a file
        ;; changes without changing size. Revalidate on either side of I/O.
        verify! (fn [{:keys [id]}]
                  (let [item (request (item-url id))]
                    (check (and (= 200 (:status item)) (= id (:id item)) (:file item)
                                (= (nodes id) (get (update-node drive {} item) id))))))]
    {:rows (vec (for [[_ node] nodes :when (not (:folder node))]
                  (assoc (dissoc node :parent) :folders (into prefix (folders nodes node)))))
     :verify! (fn [row]
                (verify! row)
                ;; Root delta may also omit a rename of an ancestor.
                ;; Folder selections already re-list the full subtree.
                (when-not folder
                  (loop [id (:parent (nodes (:id row)))]
                    (when (and (:parent (nodes id)) (not (@checked id)))
                      (let [item (request (item-url id))]
                        (check (and (= 200 (:status item)) (= id (:id item))
                                    (= (nodes id) (get (update-node drive {} item) id)))))
                      (swap! checked conj id)
                      (recur (:parent (nodes id)))))))
     :download! (fn [{:keys [id max-bytes] :as row}]
                  (verify! row)
                  (let [data (download (str (item-url id) "/content") max-bytes)]
                    (check (= max-bytes (alength ^bytes data)))
                    (verify! row)
                    data))
     :finish! (fn []
                (let [after (read! current)]
                  (check (= nodes (:nodes after)))
                  after))}))

(defn transport [request download]
  {:browse! (partial browse request)
   :mirror! (partial scan request download)})

(defn- libraries [request site]
  (let [url (str api "/sites/" site "/drives")]
    (loop [token nil seen #{} result []]
      (check (and (< (count seen) 100) (not (seen token))))
      (let [response (request (or token url))]
        ;; A later page can be denied independently of the site metadata.
        ;; Discard all partial choices for this site and continue discovery.
        (when-not (#{403 404} (:status response))
          (let [[rows more] (read-page response url token)
                choices (into result
                              (for [{:keys [name id driveType]} rows :when (= "documentLibrary" driveType)]
                                (do (check (and (string? name) (not (str/blank? name))))
                                    {:name name :selection {:site site :drive (identifier id)}})))]
            (check (<= (count choices) 1000))
            (if more (recur more (conj seen token) choices) choices)))))))

(defn selected-sites
  "Discover only explicitly listed sites visible to this person. Present the
   libraries at the drive level. A site itself is never a mirror selection."
  [request download sites]
  (let [available (fn [site]
                    (check (contains? sites site))
                    (let [response (request (str api "/sites/" site))]
                      (when-not (#{403 404} (:status response))
                        (check (and (= 200 (:status response)) (= site (:id response))
                                    (string? (:displayName response)) (not (str/blank? (:displayName response)))))
                        (mapv #(update % :name (fn [name] (str (:displayName response) " / " name)))
                              (libraries request site)))))
        verify! (fn [{:keys [site drive]}]
                  (check (some #(= drive (get-in % [:selection :drive])) (available site))))]
    {:browse! (fn [{:keys [site] :as selection} token]
                (if selection
                  (do (verify! selection)
                      (update (browse request selection token) :choices
                              #(mapv (fn [item] (assoc-in item [:selection :site] site)) %)))
                  (do (check (nil? token))
                      {:choices (vec (mapcat available (sort sites)))})))
     :mirror! (fn [selection cursor]
                (verify! selection)
                (let [{:keys [finish!] :as plan} (scan request download selection cursor)]
                  (assoc plan :finish! #(let [result (finish!)] (verify! selection) result))))}))
