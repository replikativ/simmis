(ns is.simm.desktop.large
  "Files that are too large for the history of a Memory, or that somebody may want
   erased, such as recordings. The Memory has a pointer of Git LFS to each, and a
   store beside it their bytes. All branches of a Memory share that store.

   Whoever holds a pointer that they were allowed to read may read the file.
   Nothing here checks that."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.io.binary :as binary]
            [geschichte.content :as content]
            [geschichte.lfs :as lfs]
            [geschichte.lfs.store :as store]
            [is.simm.desktop.contract :as contract]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def ^:private spare-bytes "What an upload leaves free on the disk." 2147483648)

(def least-spare
  "With less than this on the disk nothing new begins. A database that cannot write takes nothing any more until the
   server is started again, so what has begun needs room to end."
  (* 256 1024 1024))

(defn left
  "Bytes that are left where the database of `conn` is, nil for one in memory."
  [conn]
  (some-> (get-in @conn [:config :store :path]) io/file .getUsableSpace))

(defn full?
  "Whether the disk has no room for anything new. All stores are on one disk."
  [conn]
  (boolean (some-> (left conn) (< least-spare))))

(defonce ^{:private true :doc "Bytes that the uploads of this moment were promised. All stores are on one disk."} reserved (atom 0))

(defonce ^{:private true :doc "The open stores, by the store of their Memory."} stores (atom {}))

(defn- config [conn] (:config @conn))
(defn- id [conn] (get-in (config conn) [:store :id]))
(defn- folder [conn] (get-in (store/beside (config conn)) [:store :path]))

(defn store
  "The store of a Memory, or nil if it has none and `create?` is false."
  [conn create?]
  (let [k (id conn)]
    (or (get @stores k)
        (locking stores
          (or (get @stores k)
              (when (or create? (.exists (io/file (folder conn))))
                (let [opened (store/open! (store/beside (config conn)))]
                  (swap! stores assoc k opened)
                  opened)))))))

(defn close! [conn]
  (locking stores
    (let [k (id conn)]
      (when-let [opened (get @stores k)]
        (swap! stores dissoc k)
        (store/close! opened)))))

(defn pointer
  "The `:oid` and `:size` of the file that these bytes stand for, or nil if they are
   a file of their own."
  [^bytes raw]
  (some-> raw lfs/read-pointer))

(defn pointer-bytes ^bytes [file] (.getBytes ^String (lfs/pointer file) "UTF-8"))

(defn about
  "What readers are told: its `:size`, and `:state` if its bytes are not here,
   because the file is `:erased`, or `:missing` as nobody uploaded it."
  [conn {:keys [oid size]}]
  (let [found (some-> (store conn false) (store/info oid))]
    (cond-> {:oid oid :size size}
      (nil? found) (assoc :state :missing)
      (:erased found) (assoc :state :erased :at (inst-ms (:erased found))))))

(defn read-bytes
  "A bounded copy for the interpreter. Only the host opens the stream."
  [conn {:keys [oid size]} offset length]
  (let [n (or length size)]
    (check (and (int? offset) (int? n) (<= 0 offset size) (<= 0 n (- size offset))) :invalid)
    (check (<= n binary/max-bytes) :limit)
    (let [files (store conn false)
          info (when files (store/info files oid))]
      (check (and (= size (:size info)) (not (:erased info))) :missing)
      (with-open [^java.io.InputStream in (or (store/open-stream files oid offset n)
                                              (throw (ex-info "missing" {:reason :missing})))]
        (let [raw (byte-array n)]
          (check (= n (.readNBytes in raw 0 (int n))) :missing)
          raw)))))

(defn size
  "The size of a file in the tree of a Memory: that of the large one if it is a
   pointer. Only files that are about as long as one are read."
  [snapshot {:keys [content size]}]
  (or (when (<= 120 (or size 0) 320) (:size (pointer (content/read-by-id snapshot content)))) size))

(defn room?
  "The disk has room for this many bytes more."
  [conn size]
  (< (+ spare-bytes @reserved (or size 0)) (.getUsableSpace (.getParentFile (io/file (folder conn))))))

(defn room!
  "Refuse a file that is too large, for Simmis or for the disk."
  [conn size]
  (check (and (int? size) (<= 0 size contract/max-large-bytes)) :limit)
  (check (room? conn size) :space))

(defonce ^{:private true :doc "How often the files of a store changed since the server started."} changes (atom {}))

(defn version "Differs once a large file came or went, which makes no revision." [conn] (get @changes (id conn)))

(defn- changed! [conn] (swap! changes update (id conn) (fnil inc 0)))

(defn with-room!
  "Call `f` while `size` bytes are kept for it. What it has written already counts twice,
   so this errs on the side of too much room."
  [conn size f]
  (locking reserved
    (room! conn size)
    (swap! reserved + size))
  (try (f) (finally (swap! reserved - size) (changed! conn))))

(defn erase!
  "Remove a file for good, wherever this Memory has it. Its pointers stay. Waits for
   uploads that are going on. Harmless if it is erased already. Throws unless the store
   then has the note that it was."
  [conn oid by]
  (check (:erased (some-> (store conn false) (store/erase! oid {:by by}))) :missing)
  (changed! conn))

(defn put!
  "Store the `size` bytes of `in`. Returns what `pointer-bytes` takes."
  [conn in size]
  (try (with-room! conn size #(store/put! (store conn true) in size))
       (catch clojure.lang.ExceptionInfo e
         (check (not= ::store/erased (:type (ex-data e))) :erased)
         (check (not= :geschichte.content/stream-size-mismatch (:type (ex-data e))) :invalid)
         (throw e))))

(def attributes-path ".gitattributes")

(defn- line [path]
  (str/trim-newline (lfs/attributes (str "/" (str/replace path #"[*?\[\\]" "\\\\$0")))))

(defn attributes
  "`text` of `.gitattributes`, with a line for each of `paths` that Git clients need to
   get the file for the pointer, and none for those that are `ordinary` now or gone."
  [text paths ordinary]
  (let [old (some-> text str/split-lines)
        kept (remove (set (map line ordinary)) old)
        added (remove (set kept) (map line (sort paths)))]
    (if (and (= (count kept) (count old)) (empty? added))
      text
      (str/join (map #(str % "\n") (concat kept added))))))

(defn only-lines-differ?
  "Nothing but what `attributes` writes is different."
  [a b]
  (let [[a b] (map #(set (some-> % str/split-lines)) [a b])]
    (every? #(re-matches #"/\S+ filter=lfs diff=lfs merge=lfs -text" %) (concat (remove a b) (remove b a)))))

(defn merged-attributes
  "The text with the lines that both sides wrote or removed, or nil if they did more than that."
  [base ours theirs]
  (when (and (only-lines-differ? base ours) (only-lines-differ? base theirs))
    (let [[base ours theirs] (map #(some-> % str/split-lines) [base ours theirs])
          added (mapcat #(remove (set base) %) [ours theirs])]
      (str/join (map #(str % "\n") (distinct (concat (filter (set theirs) (filter (set ours) base)) added)))))))
