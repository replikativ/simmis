(ns is.simm.desktop.sync.directory-replica
  "Optional, bounded read partition. Never expose keys in the underlying
   Memory store: even an unpublished stage can contain private bytes."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [datahike.api :as d]
            [is.simm.desktop.operations :as ops]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.sync.directory-query :as query]
            [konserve.core :as k]
            [konserve.protocols :as p])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.io ByteArrayOutputStream]
           [java.util Base64]))

(defn- entries [{:keys [path size]}]
  (let [parts (str/split path #"/")]
    (loop [parent "/" [name & tail] parts rows []]
      (let [full (if (= parent "/") name (str parent "/" name))
            row {:entry/parent parent :entry/path full :entry/size (if tail -1 (long size))}]
        (if tail (recur full tail (conj rows row)) (conj rows row))))))

(defn- encode [store key]
  (let [out (ByteArrayOutputStream.)]
    (p/-serialize (get-in store [:serializers :FressianSerializer]) out (atom {})
                  (k/get store key nil {:sync? true}))
    (.encodeToString (Base64/getEncoder) (.toByteArray out))))

(defn build [{:keys [revision files] :as tree}]
  ;; File-backed PSS roots are flushed and portable. Discard the temporary
  ;; database after copying just this partition's immutable wire objects.
  (when (<= 1 (count files) 4096)
    (let [dir (.toFile (Files/createTempDirectory "simmis-directory-" (make-array FileAttribute 0)))
          id (random-uuid)
          cfg {:store {:id id :backend :file :path (.getPath (io/file dir "index"))}
               :schema-flexibility :write :keep-history? false}]
      (try
        (d/create-database cfg)
        (let [c (d/connect cfg)]
          (try
            (d/transact c [{:db/ident :entry/parent :db/valueType :db.type/string
                            :db/cardinality :db.cardinality/one :db/index true}
                           {:db/ident :entry/path :db/valueType :db.type/string :db/cardinality :db.cardinality/one}
                           {:db/ident :entry/size :db/valueType :db.type/long :db/cardinality :db.cardinality/one}])
            (d/transact c (vec (distinct (mapcat entries files))))
            (let [db @c store (:store db)
                  objects (into {} (for [{:keys [key type]} (k/keys store {:sync? true})
                                         :when (and (uuid? key) (= :edn type))]
                                     [(str key) (encode store key)]))]
              (when (and (< (reduce + (map count (vals objects))) 4194304)
                         (= (files/listing tree {:folder "/"})
                            (dissoc (query/page (d/q (query/request db "/")) revision nil) :head)))
                {:root {:store (str id) :commit (str (d/commit-id db)) :revision revision :state (:state tree)}
                 :objects objects}))
            (finally (d/release c))))
        (finally (doseq [f (reverse (file-seq dir))] (io/delete-file f)))))))

(defn- route [request] (select-keys request [:memory :room :generation]))

(defn observe [{:keys [directory-cache] :as host} actor {:keys [memory folder] :as request}]
  (if-not (and directory-cache folder
               (every? #{:memory :room :generation :folder :after-path} (keys request)))
    (ops/invoke! host actor :files request)
    (let [root (:root (get @directory-cache memory))
          listing (ops/invoke! host actor :files (cond-> request root (assoc :if-head (:state root))))]
      (cond
        (:unchanged? listing) {:directory-root root}
        (:error listing) listing
        :else
        (let [tree (ops/invoke! host actor :files (route request))
              part (when (= (:revision tree) (:head listing))
                     (try (build tree) (catch Exception _ nil)))]
          (if part
            (do (when (>= (count @directory-cache) 8) (reset! directory-cache {}))
                (swap! directory-cache assoc memory part)
                {:directory-root (:root part)})
            listing))))))

(defn read! [{:keys [directory-cache] :as host} actor {:keys [request root kind key]}]
  (let [part (when directory-cache (get @directory-cache (:memory request)))]
    (if (and part (= root (:root part))
             (:unchanged? (ops/invoke! host actor :files
                                       (assoc (route request) :if-head (:state root)))))
      (case kind
        :verify {:valid? true}
        :edn (if-let [body (get-in part [:objects key])] {:bytes body} {:error :denied})
        {:error :denied})
      {:error :denied})))
