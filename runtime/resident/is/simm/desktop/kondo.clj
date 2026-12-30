(ns is.simm.desktop.kondo
  "Clojure checks for proposals and SCI. Never pass a Memory path as
   a lint target or read configuration from the project or the host."
  (:require [clj-kondo.core :as kondo]
            [clojure.string :as str]
            [is.simm.desktop.art :as art]
            [is.simm.desktop.library :as library]
            [is.simm.desktop.office-api :as api]
            [is.simm.desktop.world-tools :as world-tools])
  (:import [java.nio ByteBuffer]
           [java.nio.charset CharacterCodingException StandardCharsets]))

(defn- signature [args]
  (let [[fixed more] (split-with #(not= '& %) args)]
    (cond-> (mapv #(symbol (str "_arg" %)) (range (count fixed)))
      (seq more) (conj '& '_rest))))

(defn- sandbox-source [ns-name functions]
  {:filename (str "sandbox/" (str/replace ns-name "." "/") ".clj")
   :source (str "(ns " ns-name ")\n"
                (str/join "\n"
                          (for [[sym v] functions
                                :let [args (:arglists (meta v))]
                                :when (seq args)]
                            (pr-str (list* 'defn sym (for [a args] (list (signature a) nil)))))))})

(def ^:private sandbox-sources
  (into (mapv (fn [[lib bindings]] (sandbox-source (str lib) bindings))
              (assoc world-tools/primitives 'simmis.office api/functions
                     'simmis.art art/functions 'simmis.library library/functions))
        (map #(select-keys % [:filename :source]) library/sources)))

(defn- source [^bytes raw]
  (try (let [text (str (.decode (.newDecoder StandardCharsets/UTF_8) (ByteBuffer/wrap raw)))]
         (when-not (str/includes? text "\u0000") text))
       (catch CharacterCodingException _ nil)))

(defn- findings [{:keys [files read]}]
  (let [paths (sort (filter #(re-find #"\.(clj|cljc|cljs)$" %) (keys files)))
        bytes (volatile! 0)
        limit! #(when % (throw (ex-info "Too much code for clj-kondo" {:kind :too-much})))
        _ (limit! (> (count paths) 500))
        inputs (mapv (fn [path]
                       (let [raw (read path)]
                         (limit! (> (vswap! bytes + (alength ^bytes raw)) 2000000))
                         {:filename path :source (or (source raw)
                                                    (throw (ex-info "Unreadable source" {:kind :unreadable})))})) paths)
        result (locking sandbox-sources
                 (kondo/run! {:lint (into inputs sandbox-sources) :config-dir false :cache false
                              :config {:linters {:unresolved-var {:level :error}}}}))]
    (for [{:keys [filename row message level type]} (:findings result)
          :when (contains? files filename)]
      {:check :clj-kondo :path filename :line row :code (subs message 0 (min 500 (count message))) :type type :level level})))

(defn- find-new [before after]
  ;; Match occurrences rather than line numbers so inserting a line doesn't
  ;; turn every existing error below it into a new one.
  (let [key-of #(dissoc % :line)
        prior (frequencies (map key-of (findings before)))]
    (->> (findings after)
         (group-by key-of)
         (mapcat (fn [[k rows]] (drop (get prior k 0) rows)))
         (sort-by (juxt :path :line :code)))))

(defn- report [run]
  (try
    (let [rows (run)]
      (cond-> {:rows (vec (take 100 (sort-by #(if (= :error (:level %)) 0 1) rows)))}
        (> (count rows) 100) (assoc :more? true)))
    (catch InterruptedException e (throw e))
    (catch Exception e
      {:refused (or (#{:too-much :unreadable :invalid} (:kind (ex-data e))) :unavailable)})))

(defn compare-versions [before after]
  (report #(find-new before after)))

(defn lint
  "Check a map of virtual filenames to source text supplied by an agent."
  [sources]
  (report
   (fn []
     (when-not (and (map? sources) (<= 1 (count sources) 500)
                    (every? (fn [[path text]]
                              (and (string? path) (< (count path) 512)
                                   (re-find #"\.(clj|cljc|cljs)$" path)
                                   (string? text) (<= (count text) 2000000))) sources))
       (throw (ex-info "Expected Clojure sources" {:kind :invalid})))
     (findings {:files sources :read #(.getBytes ^String (sources %) "UTF-8")}))))
