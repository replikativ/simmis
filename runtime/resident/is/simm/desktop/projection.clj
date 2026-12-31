(ns is.simm.desktop.projection
  "Share one pure read at an immutable database value. The slot belongs to
   one server, session or open desk.")

(defn- matches? [[^java.lang.ref.WeakReference basis] db]
  (and basis (identical? db (.get basis))))

(defn- entry [db read! retain?]
  ;; The delay drops its function after forcing. An idle slot must not pin
  ;; an old database or its indexes. Check retention once per computation.
  [(java.lang.ref.WeakReference. db)
   (delay (let [result (read! db)] [result (or (nil? retain?) (retain? result))]))])

(defn at
  "Outside admission, share even an unfinished read at the same value.
   An oversized result can serve the waiting readers without staying cached."
  ([slot db read!] (at slot db read! nil))
  ([slot db read! retain?]
   (let [selected (loop []
                    (let [prior @slot]
                      (if (matches? prior db)
                        prior
                        (let [fresh (entry db read! retain?)]
                          (if (compare-and-set! slot prior fresh) fresh (recur))))))]
     (try
       (let [[value keep?] @(second selected)]
         (when-not keep? (compare-and-set! slot selected nil))
         value)
       (catch Throwable t
         (compare-and-set! slot selected nil)
         (throw t))))))
