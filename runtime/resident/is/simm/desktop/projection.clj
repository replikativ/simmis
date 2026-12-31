(ns is.simm.desktop.projection
  "Share one pure read at an immutable database value. The slot belongs to
   one server, session or open desk. Call only outside the admission monitor.")

(defn at [slot db read!]
  ;; The delay leaves no reference to its function after forcing. Keep the
  ;; basis weak so an idle slot cannot pin an old database or its indexes.
  (let [entry (loop []
                (let [[^java.lang.ref.WeakReference basis :as prior] @slot]
                  (if (and basis (identical? db (.get basis)))
                    prior
                    (let [fresh [(java.lang.ref.WeakReference. db) (delay (read! db))]]
                      (if (compare-and-set! slot prior fresh) fresh (recur))))))]
    (try
      @(second entry)
      (catch Throwable t
        (compare-and-set! slot entry nil)
        (throw t)))))
