(ns is.simm.desktop.large
  "Files that are too large for the history of a Memory, or that somebody may want
   erased, such as recordings. The Memory has a pointer of Git LFS to each, and a
   store beside it their bytes. All branches of a Memory share that store.

   Whoever holds a pointer that they were allowed to read may read the file.
   Nothing here checks that."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [geschichte.content :as content]
            [geschichte.lfs :as lfs]
            [geschichte.lfs.store :as store]
            [is.simm.desktop.contract :as contract]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def ^:private spare-bytes "What an upload leaves free on the disk." 2147483648)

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

(defn size
  "The size of a file in the tree of a Memory: that of the large one if it is a
   pointer. Only files of the length of a pointer are read."
  [snapshot {:keys [content size]}]
  (or (when (<= 126 (or size 0) 142) (:size (pointer (content/read-by-id snapshot content)))) size))

(defn room?
  "The disk has room for this many bytes more."
  [conn size]
  (< (+ spare-bytes @reserved (or size 0)) (.getUsableSpace (.getParentFile (io/file (folder conn))))))

(defn room!
  "Refuse a file that is too large, for Simmis or for the disk."
  [conn size]
  (check (and (int? size) (<= 0 size contract/max-large-bytes)) :limit)
  (check (room? conn size) :space))

(defn with-room!
  "Call `f` while `size` bytes are kept for it. What it has written already counts twice,
   so this errs on the side of too much room."
  [conn size f]
  (locking reserved
    (room! conn size)
    (swap! reserved + size))
  (try (f) (finally (swap! reserved - size))))

(defn put!
  "Store the `size` bytes of `in`. Returns what `pointer-bytes` takes."
  [conn in size]
  (try (with-room! conn size #(store/put! (store conn true) in size))
       (catch clojure.lang.ExceptionInfo e
         (check (not= ::store/erased (:type (ex-data e))) :erased)
         (check (not= :geschichte.content/stream-size-mismatch (:type (ex-data e))) :invalid)
         (throw e))))

(def attributes-path ".gitattributes")

(defn attributes
  "`text` of `.gitattributes`, with a line for each of `paths` that Git clients need to
   get the file for the pointer. Lines of files that are gone do no harm."
  [text paths]
  (let [known (set (str/split-lines (or text "")))
        lines (for [path (sort paths)
                    :let [line (str/trim-newline (lfs/attributes (str "/" (str/replace path #"[*?\[\\]" "\\\\$0"))))]
                    :when (not (known line))]
                line)]
    (if (seq lines)
      (str text (when (and (seq text) (not (str/ends-with? text "\n"))) "\n") (str/join "\n" lines) "\n")
      text)))

(defn only-lines-added?
  "`after` has nothing but what `attributes` adds to `before`."
  [before after]
  (let [before (set (some-> before str/split-lines)) after (set (some-> after str/split-lines))]
    (and (every? after before)
         (every? #(re-matches #"/\S+ filter=lfs diff=lfs merge=lfs -text" %) (remove before after)))))
