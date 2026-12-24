(ns is.simm.desktop.git-exchange
  "Exchange one branch. Fetch into an unrelated database, copy only reachable
   objects into a disposable Memory fork, and publish only at the host fence."
  (:require [datahike.api :as d]
            [geschichte.code :as code]
            [geschichte.git.budget :as budget]
            [geschichte.git.checkout :as checkout]
            [geschichte.git.command :as git]
            [geschichte.git.http :as http]
            [geschichte.git.ls-refs :as refs]
            [geschichte.git.pack-write :as pack]
            [geschichte.git.push :as push]
            [geschichte.git.reachable :as reachable]
            [geschichte.git.receive-pack :as wire]
            [geschichte.git.receive-pack-server :as receive]
            [geschichte.git.store :as store]
            [geschichte.repo :as repo]
            [hasch.core :as hasch]
            [is.simm.desktop.forms :as forms]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.knowledge :as kg]
            [is.simm.desktop.office :as office]
            [is.simm.desktop.search-index :as search])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]))

(defn- check [ok reason]
  (when-not ok (throw (ex-info (name reason) {:reason reason}))))

(def ^:private max-pack (* 16 1024 1024))

(defn pack-bytes
  "Send only objects reachable from oid and absent from have."
  [objects oid have]
  (let [{:keys [oids known?]} (reachable/missing objects [oid] (if have [have] []))
        out (proxy [ByteArrayOutputStream] []
              (write
                ([x] (check (< (.size this) max-pack) :limit)
                     (proxy-super write x))
                ([buf off len] (check (<= (+ (.size this) len) max-pack) :limit)
                               (proxy-super write buf off len))))]
    (check (<= (count oids) 20000) :limit)
    (pack/write! objects oids out {:known known?})
    (.toByteArray out)))

(defn- fetch [{:keys [send url ref]}]
  (let [cfg {:store {:backend :memory :id (random-uuid)}
             :schema-flexibility :write :keep-history? true :commit-graph? true}
        op (budget/create {:timeout-ms 60000
                           :limits {:objects 20000 :pack-bytes max-pack :response-bytes (* 2 max-pack)
                                    :object-bytes files/max-file-bytes :inflated-bytes (* 4 max-pack)
                                    :reconstructed-bytes (* 4 max-pack) :delta-depth 64}})]
    (d/create-database cfg)
    (try
      (let [conn (d/connect cfg)]
        (try
          (repo/init! conn)
          (let [result (http/fetch! send conn "origin" url
                         {:prefixes [ref] :exact-ref ref :haves [] :import-budget op})
                oid (get-in result [:refs 0 :oid])]
            (check (push/oid? oid) :missing)
            (with-open [objects (store/open conn)]
              (reachable/require-connected! objects [oid] #{})
              {:oid oid :bytes (pack-bytes objects oid nil)}))
          (finally (d/release conn))))
      (finally (d/delete-database cfg)))))

(defn- receive! [child {:keys [oid bytes]}]
  (let [empty? (= "empty" (files/head child))
        branch (str "incoming-" (random-uuid))
        ref (if empty? repo/default-branch (str "refs/heads/" branch))
        update {:ref ref :old nil :new oid}]
    (with-open [objects (store/open child)]
      (let [result (receive/update-refs! objects [update]
                     {:authorize #(= update (select-keys % [:ref :old :new]))
                      :max-pack-bytes max-pack :pack (ByteArrayInputStream. bytes)})]
        (check (= [update] (:updates result)) :invalid)))
    (when-not empty?
      (let [merged (git/execute {:conn child :config (atom {})} ["merge" branch])]
        (check (zero? (:exit merged)) :conflict))
      (repo/delete-branch! child branch {:force? true}))))

(defn- changes [child base]
  (let [before (if base (repo/tree-at child base) {})
        after (repo/tree-at child)
        paths (into (sorted-set) (concat (keys before) (keys after)))
        changed (filterv #(not= (before %) (after %)) paths)
        size #(or (:size %) 0)
        ;; Only what can be compared as text counts, and is loaded.
        text? (fn [path] (and (not (files/binary? path))
                              (every? #(<= (size %) files/max-text-bytes) [(before path) (after path)])))]
    (check (<= (count changed) 500) :limit)
    (check (<= (reduce + (for [p changed :when (text? p)]
                           (+ (size (before p)) (size (after p))))) (* 2 1024 1024)) :limit)
    (mapv (fn [path]
            (cond-> {:path path :change (cond (nil? (after path)) :removed
                                              (nil? (before path)) :added :else :modified)
                     :size (:size (after path))}
              (text? path)
              (merge (let [rows {:before (when base (files/source child path (str base)))
                                 :after (files/source child path (files/head child))}]
                       ;; Bytes on either side leave nothing to compare.
                       (when (and (= (some? (:before rows)) (some? (before path)))
                                  (= (some? (:after rows)) (some? (after path))))
                         rows)))))
          changed)))

(defn- incoming-docs [child revision rows]
  (into {}
        (keep (fn [{:keys [path change before after]}]
                (check (not (or (re-find #"^(Entities|Collections|Schema|Types|Records)/" path)
                                (and (kg/markdown? path) (or (forms/page? before) (forms/page? after)))))
                       :managed)
                (let [{:keys [mode content]} (files/revision-entry @child path)
                      raw (when-not (= change :removed)
                            (check (#{33188 33261} mode) :invalid)
                            (repo/read-at child revision path))]
                  (files/check-path! path)
                  (when raw (files/binary-bytes path raw))
                  (when-not (files/binary? path)
                    [path [(files/decode raw) content]]))))
        rows))

(defn prepare-incoming! [child incoming]
  (let [before (:geschichte.commit/id (repo/head-commit child))
        basis (files/head child)]
    (receive! child incoming)
    (if (= basis (files/head child))
      {:status :current}
      (let [revision (:geschichte.commit/id (repo/head-commit child))
            after (repo/tree-at child)
            rows (changes child before)
            docs (incoming-docs child revision rows)]
        (code/index! child office/options)
        (d/transact child (into [{:kg/cut (str revision)}]
                                (concat (kg/changes @child docs)
                                        (search/changes @child (update-vals docs first)))))
        {:status :review :tip (:oid incoming) :changes rows :tree (hasch/uuid after)}))))

(defn- outgoing [child {:keys [send url ref]}]
  (let [op (budget/create (push/recommended-policy 60000))
        response (http/advertise! send url "git-receive-pack" {:import-budget op})
        old (get-in (wire/parse-advertisement response) [:refs ref] wire/zero-oid)
        exists? (not= old wire/zero-oid)]
    (with-open [objects (store/open child)]
      (let [tip (get-in (refs/served-refs objects #{repo/default-branch}) [repo/default-branch :oid])]
        (check tip :missing)
        (if (= tip old)
          {:status :current}
          (do
            (check (or (not exists?) (and (store/stored? objects old)
                                          (reachable/ancestor? objects old tip))) :behind)
            (let [prior (when exists?
                          (d/q '[:find ?id . :in $ ?oid :where
                                 [?e :geschichte.commit/git-oid ?oid] [?e :geschichte.commit/id ?id]]
                               @child old))]
              (check (or (not exists?) prior) :behind)
              {:status :review :tip tip :old old
               :changes (changes child prior)
               :pack (pack-bytes objects tip (when exists? old))})))))))

(defn record-import! [child actor command review]
  (d/transact child [{:file-save/id (parse-uuid command) :file-save/actor actor
                      :file-save/revision (parse-uuid (files/head child))
                      :file-save/digest (hasch/uuid review)}])
  (d/commit-id @child))

(defn exchange!
  "An approval repeats the preview against fresh evidence. The host's fence
   rechecks ownership and the exact checkpoint at publication or send admission."
  [live {:keys [send url ref] :as remote} {:keys [direction actor command expected]} fence!]
  (let [checkpoint (d/commit-id @live)]
    (checkout/with-workspace! live
      (fn [child]
        (check (= checkpoint (d/commit-id @live)) :stale)
        (when expected (check (= checkpoint (:checkpoint expected)) :stale))
        (let [basis (files/head child)
              pull? (= direction :pull)
              result (if pull? (prepare-incoming! child (fetch remote)) (outgoing child remote))
              review (assoc (dissoc result :pack) :basis basis :direction direction :checkpoint checkpoint)]
          (cond
            (nil? expected) review
            (not= expected review) (throw (ex-info "Review changed" {:reason :stale}))
            pull?
            (let [target (record-import! child actor command review)]
              (fence! checkpoint #(d/fast-forward! live target))
              {:status :adopted :revision (files/head child) :tip (:tip result)})
            :else
            (let [{:keys [old tip pack]} result
                  op (budget/create (push/recommended-policy 60000))
                  remote (push/inspect-remote! send url ref old op)
                  prepared (assoc remote :version 1 :projection push/projection :new tip :pack pack)]
              (fence! checkpoint (constantly nil))
              (try (select-keys (push/send-http! send url prepared op) [:status :new])
                   (catch Exception _ {:status :unconfirmed})))))))))
