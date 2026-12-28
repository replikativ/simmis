(ns is.simm.desktop.kondo
  "Experimental addition to the proposal findings. Never pass a Memory path as
   a lint target or read configuration from the project or the host."
  (:require [clj-kondo.core :as kondo]
            [clojure.string :as str]
            [is.simm.desktop.files :as files]
            [is.simm.desktop.memory-query :as memory]))

(defn- signature [args]
  (let [[fixed more] (split-with #(not= '& %) args)]
    (cond-> (mapv #(symbol (str "_arg" %)) (range (count fixed)))
      (seq more) (conj '& '_rest))))

(def ^:private office
  {:filename "sandbox/simmis/office.clj"
   :source (str "(ns simmis.office)\n"
                (str/join "\n"
                          (for [[sym v] memory/office-api
                                :let [args (:arglists (meta v))]
                                :when (seq args)]
                            (pr-str (list* 'defn sym (for [a args] (list (signature a) nil)))))))})

(defn- errors [{:keys [files read]}]
  (let [paths (sort (filter #(re-find #"\.(clj|cljc|cljs)$" %) (keys files)))
        bytes (volatile! 0)
        limit! #(when % (throw (ex-info "Too much code for clj-kondo" {:kind :too-much})))
        _ (limit! (> (count paths) 500))
        inputs (mapv (fn [path]
                       (let [raw (read path)]
                         (limit! (> (vswap! bytes + (alength ^bytes raw)) 2000000))
                         {:filename path :source (or (files/decode raw)
                                                    (throw (ex-info "Unreadable source" {:kind :too-much})))})) paths)
        result (kondo/run! {:lint (conj inputs office) :config-dir false :cache false
                            :config {:linters {:unresolved-var {:level :error}}}})]
    (for [{:keys [filename row message level type]} (:findings result)
          :when (and (= :error level) (contains? files filename))]
      {:check :clj-kondo :path filename :line row :code message :type type})))

(defn find-new [before after]
  ;; Match occurrences rather than line numbers so inserting a line doesn't
  ;; turn every existing error below it into a new one.
  (let [key-of #(dissoc % :line)
        prior (frequencies (map key-of (errors before)))]
    (->> (errors after)
         (group-by key-of)
         (mapcat (fn [[k rows]] (drop (get prior k 0) rows)))
         (sort-by (juxt :path :line :code)))))
