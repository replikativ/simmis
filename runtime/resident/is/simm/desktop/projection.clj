(ns is.simm.desktop.projection
  "Share one pure read at an immutable database value. The slot belongs to
   one server, session or open desk.")

(defn- matches? [[^java.lang.ref.WeakReference basis] db]
  (and basis (identical? db (.get basis))))

(defn- entry [db read!]
  ;; The delay drops its function after forcing. An idle slot must not pin
  ;; an old database or its indexes.
  [(java.lang.ref.WeakReference. db) (delay (read! db))])

(defn at
  "Outside admission, share even an unfinished read at the same value."
  [slot db read!]
  (let [selected (loop []
                   (let [prior @slot]
                     (if (matches? prior db)
                       prior
                       (let [fresh (entry db read!)]
                         (if (compare-and-set! slot prior fresh) fresh (recur))))))]
    (try
      @(second selected)
      (catch Throwable t
        (compare-and-set! slot selected nil)
        (throw t)))))

(defn now
  "At admission, reuse only a finished read. Otherwise do the read here
   and offer the result to later readers without displacing a racing update."
  [slot db read!]
  (let [[_ pending :as prior] @slot]
    (if (and (matches? prior db) (realized? pending))
      @pending
      (let [fresh (entry db read!)
            result @(second fresh)]
        (compare-and-set! slot prior fresh)
        result))))
