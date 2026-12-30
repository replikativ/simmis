(ns is.simm.desktop.drive-import
  "Read a Drive selection for a reviewed import or a private mirror.
   The host owns credentials, decisions and publication."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [hasch.core :as hasch]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.git-exchange :as git]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.google-read :as google :refer [check]])
  (:import [java.nio.file Files Path]
           [java.nio.file.attribute PosixFilePermissions]))

(def ^:private folder "application/vnd.google-apps.folder")
(def ^:private exports
  {"application/vnd.google-apps.document" ["docx" "application/vnd.openxmlformats-officedocument.wordprocessingml.document"]
   "application/vnd.google-apps.spreadsheet" ["xlsx" "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"]
   "application/vnd.google-apps.presentation" ["pptx" "application/vnd.openxmlformats-officedocument.presentationml.presentation"]})
(def ^:private fields "id,name,version,parents,driveId,mimeType,size,trashed,capabilities(canDownload,canCopy)")

(defn- id! [id]
  (check (and (string? id) (re-matches #"[A-Za-z0-9_-]{1,200}" id)) :invalid)
  id)

(defn- metadata [fetch id]
  (let [row (google/request fetch (str "/drive/v3/files/" (id! id)) {:fields fields :supportsAllDrives true})]
    (check (and (or (= "root" id) (= id (:id row))) (false? (:trashed row))) :changed)
    row))

(defn- children [fetch {:keys [id driveId]}]
  (google/pages fetch "/drive/v3/files"
                {:q (str "'" (id! id) "' in parents and trashed = false")
                 :fields (str "nextPageToken,incompleteSearch,files(" fields ")")
                 :pageSize 250 :spaces "drive" :corpora (if driveId "drive" "user")
                 :driveId driveId :supportsAllDrives true :includeItemsFromAllDrives true}
                :files 100))

(defn- item [{:keys [name id version mimeType size capabilities] :as row} ancestors]
  (id! id)
  (check (and (seq name) (seq version) (seq mimeType) (false? (:trashed row))) :incomplete)
  (let [[extension export] (exports mimeType)
        bytes (if export office/max-bytes (some-> size str parse-long))
        reason (cond
                 (= mimeType "application/vnd.google-apps.shortcut") :shortcut
                 (and (str/starts-with? mimeType "application/vnd.google-apps.") (not export)) :unsupported
                 (not (and (:canDownload capabilities) (:canCopy capabilities))) :restricted
                 (not (nat-int? bytes)) :unknown-size
                 (> bytes (if (office/office? name) office/max-bytes files/max-bytes)) :too-large)
        suffix (if extension (str "." extension) (or (re-find #"\.[a-zA-Z0-9]{1,10}$" name) ""))
        base (str/replace name #"[^\p{L}\p{N}_. -]" "_")
        stem (subs base 0 (min 40 (count base)))
        path (str "Drive/" (hasch/uuid id) "-" (str/replace stem #"\.[a-zA-Z0-9]{1,10}$" "") suffix)]
    (cond-> {:id id :version version :name name :folders ancestors :mime mimeType
             :parents (vec (:parents row)) :drive (:driveId row)}
      reason (assoc :skipped reason)
      (not reason) (assoc :path path :max-bytes bytes :export export))))

(defn- selected-ids [selection]
  (let [modes (keys selection)
        _ (check (= 1 (count modes)) :invalid)
        ids (case (first modes)
              :my-drive (do (check (true? (:my-drive selection)) :invalid) ["root"])
              :shared-drive [(:shared-drive selection)]
              :folders (:folders selection)
              :files (:files selection)
              (check false :invalid))
        _ (check (and (vector? ids) (<= 1 (count ids) 200)) :invalid)
        _ (run! id! ids)]
    ids))

(defn accepts? [selection]
  (try (boolean (and (map? selection) (selected-ids selection)))
       (catch Exception _ false)))

(defn- inventory [fetch selection]
  (let [roots (mapv #(metadata fetch %) (selected-ids selection))]
    (doseq [row roots]
      (check (= (not (contains? selection :files)) (= folder (:mimeType row))) :invalid)
      (when-let [drive (:shared-drive selection)] (check (= drive (:driveId row)) :invalid)))
    (loop [todo (mapv #(vector % []) roots) seen #{} result []]
      (if-let [[row ancestors] (peek todo)]
        (let [id (id! (:id row))]
          (check (and (< (count seen) 25000) (< (count ancestors) 100)) :limit)
          (check (not (seen id)) :overlap)
          (if (= folder (:mimeType row))
            (let [path (conj ancestors (select-keys row [:id :name]))
                  rows (children fetch row)]
              (check (<= (+ (count seen) (count todo) (count rows)) 25000) :limit)
              (recur (into (pop todo) (map #(vector % path)) rows) (conj seen id) result))
            (recur (pop todo) (conj seen id) (conj result (item row ancestors)))))
        (vec (sort-by :id result))))))

(defn- inventory-plan [fetch selection target batch-count]
  (let [rows (mapv (fn [row]
                    (if (> (or (:max-bytes row) 0) target)
                      (assoc row :skipped :batch-limit)
                      row))
                  (inventory fetch selection))
        copies (remove :skipped rows)
        batches (loop [[row & more :as remaining] (seq copies) result [] batch [] total 0]
                  (cond
                    (nil? row) (cond-> result (seq batch) (conj batch))
                    (or (>= (count batch) batch-count) (> (+ total (:max-bytes row)) target))
                    (recur remaining (conj result batch) [] 0)
                    :else (recur more result (conj batch row) (+ total (:max-bytes row)))))]
    {:revision (str (hasch/uuid [selection target batch-count rows]))
     :files (count copies) :max-bytes (reduce + 0 (map :max-bytes copies))
     :skipped (filterv :skipped rows) :batches batches}))

(defn plan [fetch selection]
  ;; Leave room for Git framing and metadata when staging for an external push.
  (inventory-plan fetch selection (quot (* 3 git/max-pack) 4) 500))

(defn- bytes! [fetch {:keys [id export max-bytes path] :as row}]
  (let [read-current #(item (metadata fetch id) (:folders row))
        _ (check (= row (read-current)) :changed)
        data (fetch (str "/drive/v3/files/" (id! id) (when export "/export"))
                    (if export {:mimeType export} {:alt "media" :supportsAllDrives true}) max-bytes)]
    (check (and (if export (<= (alength ^bytes data) max-bytes) (= (alength ^bytes data) max-bytes))
                (= row (read-current))) :changed)
    (files/binary-path! path)
    (files/binary-bytes path data)))

(defn- changes [fetch drive start]
  (loop [token start seen #{} changed? false]
    (check (and (string? token) (seq token) (not (seen token))) :incomplete)
    (let [{:keys [changes nextPageToken newStartPageToken]}
          (google/request fetch "/drive/v3/changes"
                          {:pageToken token :driveId drive :supportsAllDrives true
                           :includeItemsFromAllDrives true :includeRemoved true
                           :fields "nextPageToken,newStartPageToken,changes(fileId,removed,changeType)"})
          _ (check (vector? changes) :incomplete)
          changed? (or changed? (seq changes))]
      (if nextPageToken
        (when (< (count seen) 99)
          (recur nextPageToken (conj seen token) changed?))
        (do (check (and (string? newStartPageToken) (seq newStartPageToken)) :incomplete)
            [newStartPageToken changed?])))))

(defn mirror [fetch selection cursor]
  ;; A personal feed cannot stand in for an arbitrary set of shared drives.
  ;; Each mapping follows exactly one corpus. Re-list even on a quiet feed:
  ;; access and copy capabilities are part of the selection.
  (let [drives (set (map #(:driveId (metadata fetch %)) (selected-ids selection)))
        drive (first drives)
        _ (check (and (= 1 (count drives)) (or (nil? cursor) (= drive (:drive cursor)))) :changed)
        ;; A long gap can exceed the page budget. Since we inventory from
        ;; scratch below, a fresh starting point is safe before the scan.
        start (or (when cursor (first (changes fetch drive (:token cursor))))
                  (:startPageToken (google/request fetch "/drive/v3/changes/startPageToken"
                                                   {:driveId drive :supportsAllDrives true})))
        _ (check (and (string? start) (seq start)) :incomplete)
        scan #(inventory fetch selection)
        items (scan)
        by-id (into {} (map (juxt :id identity)) items)]
    (check (every? #(= drive (:drive %)) items) :changed)
    {:rows (mapv #(-> (select-keys % [:id :name :version :skipped :max-bytes :folders :mime :export])
                      (update :folders (fn [folders] (mapv :name folders)))) items)
     :download! #(bytes! fetch (by-id (:id %)))
     :finish! (fn []
                (let [[token changed?] (changes fetch drive start)]
                  (check token :incomplete)
                  ;; Reject moves, deletes, lost access or edits during staging.
                  ;; Noise elsewhere in the account need not block publication.
                  (when changed? (check (= items (scan)) :changed))
                  {:drive drive :token token}))}))

(defn- browse [fetch selection page]
  ;; Only metadata of folders. No shortcuts, download URLs or file names.
  (let [dir (when selection (metadata fetch (first (selected-ids selection))))
        drive (:driveId dir)
        _ (when selection
            (check (and (= folder (:mimeType dir))
                        (or (not (:shared-drive selection)) (= drive (:shared-drive selection)))) :changed))
        result (if dir
                 (google/request fetch "/drive/v3/files"
                                 {:q (str "'" (id! (:id dir)) "' in parents and trashed = false and mimeType = '" folder "'")
                                  :fields "nextPageToken,incompleteSearch,files(id,name,mimeType,parents,driveId,trashed)"
                                  :pageSize 100 :pageToken page :spaces "drive"
                                  :corpora (if drive "drive" "user") :driveId drive
                                  :supportsAllDrives true :includeItemsFromAllDrives true})
                 (google/request fetch "/drive/v3/drives"
                                 {:fields "nextPageToken,drives(id,name)" :pageSize 100 :pageToken page}))
        rows (if dir (:files result) (:drives result))
        more (:nextPageToken result)]
    (check (and (vector? rows) (<= (count rows) 100) (not (:incompleteSearch result))
                (or (nil? more) (and (string? more) (seq more) (not= page more)))) :incomplete)
    {:more more
     :choices (into (if (or dir page) [] [{:name "My Drive" :selection {:my-drive true}}])
                    (for [{:keys [id name parents driveId mimeType trashed]} rows]
                      (do
                        (id! id)
                        (check (and (string? name) (not (str/blank? name))
                                    (or (not dir) (and (= folder mimeType) (false? trashed)
                                                       (= drive driveId) (= [(:id dir)] parents)))) :incomplete)
                        {:name name :selection (if dir {:folders [id]} {:shared-drive id})})))}))

(defn transport [token valid?]
  (let [fetch (google/drive-reader token valid?)]
    {:browse! (partial browse fetch)
     :mirror! (partial mirror fetch)
     :import!
     (fn [selection]
       ;; A draft holds its whole batch in memory. Keep the total within one
       ;; ordinary upload, and the list short enough for a terminal review.
       (let [scan #(inventory-plan fetch selection files/max-bytes 25)
             {:keys [revision batches] :as preview} (scan)
             recheck! #(check (= revision (:revision (scan))) :changed)]
         (assoc preview :read!
                (fn [index]
                  (let [batch (get batches index)]
                    (check (seq batch) :invalid)
                    (recheck!)
                    (let [values (into {} (map (fn [row] [(:path row) (bytes! fetch row)])) batch)]
                      (recheck!)
                      values))))))}))

(defn stage! [fetch selection revision index destination]
  (let [preview (plan fetch selection)
        batch (get (:batches preview) index)
        ^Path target (.toAbsolutePath (.toPath (io/file destination)))
        _ (check (and (= revision (:revision preview)) (seq batch) (not (.exists (.toFile target)))) :changed)
        temp (Files/createTempDirectory (.getParent target) ".drive-"
               (into-array java.nio.file.attribute.FileAttribute
                           [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rwx------"))]))]
    (try
      (Files/createDirectory (.resolve temp "Drive") (make-array java.nio.file.attribute.FileAttribute 0))
      (doseq [row batch]
        (with-open [out (io/output-stream (.toFile (.resolve temp ^String (:path row))))]
          (.write out ^bytes (bytes! fetch row))))
      (check (= revision (:revision (plan fetch selection))) :changed)
      (spit (.toFile (.resolve temp (str "Drive/batch-" index ".edn")))
            (pr-str {:revision revision :batch index :files batch}))
      (Files/move temp target (make-array java.nio.file.CopyOption 0))
      {:revision revision :batch index :staged (count batch)}
      (finally
        (when (.exists (.toFile temp))
          (doseq [f (reverse (file-seq (.toFile temp)))] (io/delete-file f true)))))))

(defn -main [& args]
  (try
    (let [[token-file input revision index destination] args]
      (check (#{2 5} (count args)) :invalid)
      (let [fetch (google/reader token-file) selection (edn/read-string input)]
        (check (map? selection) :invalid)
        (prn (if revision (stage! fetch selection revision (parse-long index) destination)
                 (plan fetch selection)))))
    (catch Exception e
      (binding [*out* *err*]
        (println "Drive import stopped" (or (:reason (ex-data e)) :unavailable)))
      (System/exit 1))))
