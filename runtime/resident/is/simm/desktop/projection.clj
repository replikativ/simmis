(ns is.simm.desktop.projection
  "Share one pure read at an immutable database value. The slot belongs to
   one server, session or open desk.")

(defn- matches? [{:keys [basis] completed :token} db token]
  (or (and basis (identical? db (.get ^java.lang.ref.WeakReference basis)))
      (and token (identical? token completed))))

(defn- entry [db read! retain?]
  ;; The delay drops its function after forcing. An idle slot must not pin
  ;; an old database or its indexes. Check retention once per computation.
  {:basis (java.lang.ref.WeakReference. db)
   :result (delay (let [result (read! db)] [result (or (nil? retain?) (retain? result))]))})

(defn at
  "Outside admission, share even an unfinished read at the same value.
   A checked Datahike dependency token from db can also reuse a completed,
   retained result. An oversized result serves only the waiting readers."
  ([slot db read!] (at slot db read! nil))
  ([slot db read! retain?] (at slot db read! retain? nil))
  ([slot db read! retain? token]
   (let [selected (loop []
                    (let [prior @slot]
                      (if (matches? prior db token)
                        prior
                        (let [fresh (entry db read! retain?)]
                          (if (compare-and-set! slot prior fresh) fresh (recur))))))]
     (try
       (let [[value keep?] @(:result selected)]
         ;; Publish the token only after success. A newer value must
         ;; never wait for an older delay, even with the same token.
         (cond
           (not keep?) (compare-and-set! slot selected nil)
           (and token (nil? (:token selected))) (compare-and-set! slot selected (assoc selected :token token)))
         value)
       (catch Throwable t
         (compare-and-set! slot selected nil)
         (throw t))))))
