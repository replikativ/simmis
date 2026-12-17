(ns is.simm.desktop.layout
  "Ordered stacks own geometry and selection. Tabs name pane instances.
   Shared paths include the attachment generation, never an access token."
  (:require [clojure.string :as str]))

(def perspectives [:inbox :intake :history :campaigns :research])
(defn pane [kind room] [kind room 0])
(defn kind [tab] (if (vector? tab) (first tab) tab))
(defn room [tab] (when (vector? tab) (second tab)))
(defn resource [tab] (when (and (vector? tab) (map? (peek tab))) (peek tab)))
(defn base [tab] (if (resource tab) (pop tab) tab))
(defn thread [tab] (:thread (resource tab)))
(defn document [tab]
  (when (and (vector? tab) (= 5 (count (base tab)))) [(room tab) (nth tab 3) (nth tab 4)]))
(defn address [tab resource] (conj (assoc (base tab) 2 0) resource))
(defn attachment [room {:keys [id generation native?]}]
  (if native? (pane :memory room) [:memory room 0 id generation]))
(defn- id? [id] (and (string? id) (re-matches #"[a-z0-9-]{1,64}" id)))
(defn- uuid-text? [x] (and (string? x) (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}" x)))
(defn- valid-target? [tab]
  (let [{:keys [thread anchor execution path revision block fragment] :as t} (resource tab)]
    (or (nil? t)
        (case (kind tab)
          :room (and (= 1 (count t)) (every? #{:thread :anchor :execution} (keys t))
                     (uuid-text? (or thread anchor execution)))
          :memory (and (every? #{:path :revision :block :fragment} (keys t))
                       (string? path) (<= 1 (count path) 512)
                       (or (nil? revision) (uuid-text? revision))
                       (or (nil? block) (uuid-text? block))
                       (or (nil? fragment)
                           (and (nil? block) (string? fragment) (re-matches #"[^!\r\n]{1,512}" fragment))))
          false))))
(defn- known [tab]
  (or (some #{tab} perspectives)
      (and (vector? tab) (valid-target? tab) (#{3 5} (count (base tab))) (#{:room :memory} (kind tab))
           (id? (room tab)) (nat-int? (nth tab 2)) (<= (nth tab 2) 9999)
           (or (= 3 (count (base tab)))
               (and (= :memory (kind tab)) (id? (nth tab 3)) (pos-int? (nth tab 4)))))))

(defn tabs [layout] (mapcat :tabs (:columns layout)))
(defn showing [layout] (mapv :selected (:columns layout)))
(defn focused [layout] (get (showing layout) (:focus layout)))
(defn interests [layout]
  (let [visible (showing layout)]
    (cond-> {:rooms (->> visible
                         (keep #(when-not (or (thread %) (document %)) (or (room %) (when (#{:research :inbox} %) "team"))))
                         distinct sort vec)
             :study? (boolean (some #{:campaigns} visible))}
      (some document visible) (assoc :documents (vec (distinct (keep document visible)))))))

(def ^:private themes {:system :light :light :dark :dark :system})
(defn- stack [k] {:tabs [k] :selected k :height 36})
(defn initial []
  {:columns [(stack :intake)] :focus 0 :pins #{} :contexts #{} :bottom #{} :cuts [] :theme :system})
(defn- index-of [columns k]
  (first (keep-indexed #(when (some #{k} (:tabs %2)) %1) columns)))

(defn- normalize [layout allowed?]
  (let [{:keys [columns focus cuts theme]} layout
        original (when (vector? columns) (take 3 columns))
        active (when (nat-int? focus) (:selected (get columns focus)))
        cols (reduce (fn [out {:keys [tabs selected height]}]
                       (let [ks (when (vector? tabs)
                                  (into [] (comp (filter allowed?) (remove #(index-of out %)) (distinct)) tabs))]
                         (cond-> out
                           (seq ks) (conj {:tabs ks :selected (or (some #{selected} ks) (first ks))
                                           :height (if (integer? height) (min 65 (max 20 height)) 36)}))))
                     [] (filter map? original))
        open (set (mapcat :tabs cols))
        keep-open #(if (set? %) (into #{} (filter open) %) #{})
        cuts (if (and (vector? cuts) (= (count cuts) (dec (count cols)))
                      (every? integer? cuts)
                      (every? #(>= (- (second %) (first %)) 20)
                              (partition 2 1 (concat [0] cuts [100]))))
               cuts (case (count cols) 2 [50] 3 [33 67] []))]
    (assoc (initial) :columns (if (seq cols) cols [(stack :intake)])
           :cuts cuts :focus (or (index-of cols active) 0)
           :pins (keep-open (:pins layout)) :contexts (keep-open (:contexts layout))
           :bottom (keep-open (:bottom layout))
           :theme (if (contains? themes theme) theme :system))))

(defn restore [layout] (normalize layout known))
(defn reconcile
  ([layout directory] (reconcile layout directory []))
  ([layout directory owned]
   (let [destinations (into (set (map #(attachment "owned" %) owned)) (mapcat (fn [{:keys [id memories]}]
                                                                                (cons (pane :room id) (map #(attachment id %) memories))) directory))]
     (normalize layout #(or (some #{%} perspectives)
                            (and (room %) (known %) (destinations (assoc (base %) 2 0))))))))

(defn- toggle [s k] ((if (contains? s k) disj conj) s k))
(defn- remove-tab [column k]
  (let [ks (filterv #(not= % k) (:tabs column))]
    (assoc column :tabs ks :selected (if (= k (:selected column)) (first ks) (:selected column)))))
(defn- select-tab [l i k]
  (-> l (assoc :focus i) (assoc-in [:columns i :selected] k)))

(defn step [{:keys [columns focus pins cuts] :as l} [op k target]]
  (let [i (index-of columns k)
        n (count columns)
        active (focused l)]
    (case op
      :visit (if (and (known k) (resource k))
               (let [same? #(and (vector? %) (= k (assoc % 2 0)))
                     local (some #(when (same? %) %) (:tabs (get columns focus)))
                     available (some #(let [c (assoc k 2 %)] (when-not (index-of columns c) c))
                                     (range 10000))]
                 (step l [:open (or local available)])) l)
      :open (cond i (select-tab l i k)
                  (known k) (-> l (update-in [:columns focus :tabs] conj k) (select-tab focus k))
                  :else l)
      :close (if (and i (not (pins k)) (> (count (tabs l)) 1))
               (restore (update-in l [:columns i] remove-tab k)) l)
      :pin (if i (update l :pins toggle k) l)
      :bottom (if (and i (room k)) (update l :bottom toggle k) l)
      :context (if (and i (room k)) (update l :contexts toggle k) l)
      :duplicate (if-let [copy (and i (room k)
                                    (some (fn [j] (let [c (assoc k 2 j)]
                                                    (when-not (index-of columns c) c))) (range 1 10000)))]
                   (if (< n 3)
                     (restore (-> l (update :columns conj (stack copy)) (assoc :focus n)))
                     (-> l (update-in [:columns (mod (inc i) n) :tabs] conj copy)
                         (select-tab (mod (inc i) n) copy))) l)
      :alongside (cond
                   (not (known k)) l
                   (and i (= k active) (room k)) (step l [:duplicate k])
                   (and i (not= i focus)) (select-tab l i k)
                   (= k active) l
                   (< n 3) (restore (cond-> (-> l (update :columns conj (stack k)) (assoc :focus n))
                                      i (update-in [:columns i] remove-tab k)))
                   i (step l [:move k (mod (inc focus) n)])
                   :else (step (assoc l :focus (mod (inc focus) n)) [:open k]))
      :split (let [column (get columns focus)
                   other (first (remove #{active} (:tabs column)))]
               (cond (>= n 3) l
                     other (restore (-> l (update-in [:columns focus] remove-tab other)
                                        (update :columns conj (stack other))))
                     (room active) (step l [:duplicate active])
                     :else l))
      :join (restore (assoc l :columns [(assoc (nth columns focus) :tabs (vec (tabs l)))] :focus 0))
      :swap (if (> n 1)
              (assoc l :columns (assoc columns 0 (second columns) 1 (first columns))
                     :focus (get {0 1 1 0} focus focus)) l)
      :exchange
      (let [j (index-of columns target)]
        (if (and i j (not= k target))
          (let [exchange {k target target k}
                swap-key #(get exchange % %)
                cols (mapv #(-> % (update :tabs (fn [ks] (mapv swap-key ks)))
                                (update :selected (if (= i j) identity swap-key))) columns)]
            (select-tab (assoc l :columns cols) (index-of cols active) active))
          l))
      :move (if (and i (nat-int? target) (< target n) (not= target i))
              (restore (-> l (update-in [:columns i] remove-tab k)
                           (update-in [:columns target :tabs] conj k)
                           (select-tab target k))) l)
      :height (if (and i (integer? target))
                (assoc-in l [:columns i :height] (min 65 (max 20 target))) l)
      :width (if (and (nat-int? k) (< k (count cuts)) (integer? target))
               (assoc-in l [:cuts k] (min (- (get cuts (inc k) 100) 20)
                                          (max (+ (get cuts (dec k) 0) 20) target))) l)
      :theme (update l :theme themes)
      l)))

(defn route [tab]
  (if (room tab)
    (str (name (kind tab)) (when-not (= "team" (room tab)) (str "." (room tab)))
         (when-let [[_ id generation] (document tab)] (str "." id "." generation))
         (when (pos? (nth tab 2)) (str "~" (nth tab 2)))
         (when-let [{:keys [thread anchor execution path revision block fragment]} (resource tab)]
           (cond thread (str "!" thread)
                 anchor (str "!message:" anchor)
                 execution (str "!execution:" execution)
                 :else (str "!" revision (cond block (str "^" block) fragment (str "@" fragment)) "!" path))))
    (name tab)))
(defn link [tab]
  (str "?workspace=" #?(:cljs (js/encodeURIComponent (route tab))
                       :clj (str/replace (java.net.URLEncoder/encode (route tab) "UTF-8") "%7E" "~"))))
(defn href [layout] (link (focused layout)))
(defn from-url [layout workspace]
  (if-let [k (some #(when (= (name %) workspace) %) perspectives)]
    (step layout [:open k])
    (let [[root item path] (when (string? workspace) (str/split workspace #"!" 3))]
      (if-let [[_ dest id source gen copy]
               (and root (re-matches #"(room|memory)(?:\.([a-z0-9-]{1,64}))?(?:\.([a-z0-9-]{1,64})\.([1-9][0-9]{0,8}))?(?:~([1-9][0-9]{0,3}))?" root))]
        (step layout [:open (cond-> [(keyword dest) (or id "team") (if copy (parse-long copy) 0)]
                              source (conj source (parse-long gen))
                              item (conj (cond
                                           path (let [[cut fragment] (str/split item #"@" 2)
                                                      [revision block] (str/split cut #"\^" 2)]
                                                  (cond-> {:path path}
                                                    (seq revision) (assoc :revision revision)
                                                    fragment (assoc :fragment fragment)
                                                    block (assoc :block block)))
                                           (str/starts-with? item "message:") {:anchor (subs item 8)}
                                           (str/starts-with? item "execution:") {:execution (subs item 10)}
                                           :else {:thread item})))])
        layout))))
