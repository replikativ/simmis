(ns is.simm.desktop.workspace.layout
  "Ordered stacks own geometry and selection. Tabs name pane instances.
   Shared paths include the attachment generation, never an access token."
  (:require [clojure.string :as str]))

(def titles {:search "Search" :history "Timelines" :accounting "Accounting" :room "Room" :memory "Memory"
                         :settings "Settings" :organization "People" :system "System" :feed "Feed" :inbox "Inbox" :issues "Issues" :proposals "Proposals"
                         :proposal "Proposal"})

(def perspectives [:feed :inbox :issues :proposals :history :accounting])
(def home :inbox)
(def ^:private fixed-tabs (conj perspectives :search :settings :organization :system))
(defn pane [kind room] [kind room 0])
(defn kind [tab] (if (vector? tab) (first tab) tab))
(defn room [tab] (when (and (vector? tab) (not= :proposal (kind tab))) (second tab)))
(defn proposal-tab [memory id] [:proposal memory 0 id])
(defn proposal
  "The Memory and proposal that a tab shows."
  [tab]
  (when (= :proposal (kind tab)) {:memory (nth tab 1) :proposal (nth tab 3)}))
(defn resource [tab] (when (and (vector? tab) (map? (peek tab))) (peek tab)))
(defn base [tab] (if (resource tab) (pop tab) tab))
(defn thread [tab] (:thread (resource tab)))
(defn document [tab]
  (when (and (vector? tab) (= 5 (count (base tab)))) [(room tab) (nth tab 3) (nth tab 4)]))
(defn draft
  "The proposal that a tab of a Memory shows the files with: its ID, or \"new\" for
   a draft that begins with the first save."
  [tab]
  (when (= :memory (kind tab)) (:proposal (resource tab))))
(defn address
  "The tab for something in the same room or Memory. In a draft it stays there,
   unless the resource says otherwise."
  [tab resource]
  (let [in (when-not (or (contains? resource :proposal) (:settings resource)) (draft tab))
        resource (cond-> resource in (assoc :proposal in) (nil? (:proposal resource in)) (dissoc :proposal))]
    (cond-> (assoc (base tab) 2 0) (seq resource) (conj resource))))
(defn listing "The tab with all files, in the same draft." [tab]
  (if (draft tab) (address tab {}) (base tab)))
(defn settings-tab [tab] (address tab {:settings true}))
(defn memory-settings? [tab] (and (= :memory (kind tab)) (:settings (resource tab))))
(defn attachment [room {:keys [id generation native?]}]
  (if native? (pane :memory room) [:memory room 0 id generation]))
(defn file-link
  "Where the wiki link `target` of a chat message leads. A relative path is a
   file of the room's own Memory, /memories/<id>/<path> one of another attached
   Memory, as agents name them. The extension of a note can be left out. A file
   in one of `reviews`, the message's open proposals, leads to that proposal."
  [{:keys [id memories]} reviews target]
  (let [[path] (str/split target #"#" 2)
        [_ memory inner] (re-matches #"/memories/([a-z0-9-]{1,64})/(.+)" path)
        mount (some #(when (if memory (= memory (:id %)) (:native? %)) %) memories)
        path (if memory inner path)
        path (cond-> path (not (or (str/blank? path) (re-find #"\.[A-Za-z][A-Za-z0-9]{0,7}$" path))) (str ".md"))]
    (when (and mount (not (str/blank? path)) (not (str/starts-with? path "/")))
      (if-let [review (some #(when (and (#{:draft :open} (:status %)) (= (:id mount) (:memory %)) (some #{path} (:paths %)))
                               (address (attachment id mount) {:proposal (:id %) :path path})) reviews)]
        {:room id :review review}
        {:room id :memory (:id mount) :generation (:generation mount) :path path}))))
(defn- id? [id] (and (string? id) (re-matches #"[a-z0-9-]{1,64}" id)))
(defn- uuid-text? [x] (and (string? x) (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}" x)))
(defn- draft? [x] (or (= "new" x) (uuid-text? x)))
(defn- valid-target? [tab]
  (let [{:keys [thread anchor execution path revision block fragment proposal] :as t} (resource tab)]
    (or (nil? t) (and (not= :proposal (kind tab)) (= t {:settings true}))
        (and (= :memory (kind tab)) (= t {:revision revision}) (uuid-text? revision))
        (and (= :memory (kind tab)) (= t {:proposal proposal}) (draft? proposal))
        (case (kind tab)
          :room (and (= 1 (count t)) (every? #{:thread :anchor :execution} (keys t))
                     (uuid-text? (or thread anchor execution)))
          :memory (and (every? #{:path :revision :block :fragment :proposal} (keys t))
                       (string? path) (<= 1 (count path) 512)
                       ;; A proposal has versions, which its own page compares.
                       (or (nil? proposal) (and (draft? proposal) (nil? revision)))
                       (or (nil? revision) (uuid-text? revision))
                       (or (nil? block) (uuid-text? block))
                       (or (nil? fragment)
                           (and (nil? block) (string? fragment) (re-matches #"[^!\r\n]{1,512}" fragment))))
          false))))
(defn- known [tab]
  (or (some #{tab} fixed-tabs)
      (and (= :proposal (kind tab)) (vector? tab) (valid-target? tab) (= 4 (count (base tab))) (= 0 (nth tab 2))
           (uuid-text? (nth tab 1)) (uuid-text? (nth tab 3)))
      (and (vector? tab) (valid-target? tab) (#{3 5} (count (base tab))) (#{:room :memory} (kind tab))
           (id? (room tab)) (nat-int? (nth tab 2)) (<= (nth tab 2) 9999)
           (or (= 3 (count (base tab)))
               (and (= :memory (kind tab)) (id? (nth tab 3)) (pos-int? (nth tab 4)))))))

(defn tabs [layout] (mapcat :tabs (:columns layout)))
(defn showing [layout] (mapv :selected (:columns layout)))
(defn focused [layout] (get (showing layout) (:focus layout)))
(defn interests [layout]
  (let [visible (remove memory-settings? (showing layout))
        shared (distinct (keep document (remove #(= "owned" (room %)) visible)))]
    (cond-> {:rooms (->> visible
                         (keep #(when-not (or (thread %) (document %)) (room %)))
                         distinct sort vec)}
      (seq shared) (assoc :documents (vec shared)))))

(def ^:private themes {:system :light :light :dark :dark :system})
(defn- stack [k] {:tabs [k] :selected k :height 36})
(defn initial []
  {:columns [(stack home)] :focus 0 :pins #{} :contexts #{} :bottom #{} :cuts [] :theme :system})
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
    (assoc (initial) :columns (if (seq cols) cols [(stack home)])
           :cuts cuts :focus (or (index-of cols active) 0)
           :pins (keep-open (:pins layout)) :contexts (keep-open (:contexts layout))
           :bottom (keep-open (:bottom layout))
           :theme (if (contains? themes theme) theme :system))))

(defn restore [layout] (normalize layout known))
(defn management-tabs [settings]
  (cond-> #{}
    (:organization settings) (conj :organization)
    (:system settings) (conj :system)))

(defn conversation-memory? [memory]
  (boolean (some #{:conversations} (:capabilities memory))))

(defn conversation-memory [owned tab]
  (when (= "owned" (room tab))
    (let [[_ id generation] (document tab)]
      (some #(when (and (= id (:id %)) (= generation (:generation %)) (conversation-memory? %)) %) owned))))

(defn reconcile
  ([layout directory] (reconcile layout directory []))
  ([layout directory owned] (reconcile layout directory owned nil))
  ([layout directory owned settings]
   (let [tabs (into (conj perspectives :settings :search) (management-tabs settings))
         destinations (into (set (map #(attachment "owned" %) owned)) (mapcat (fn [{:keys [id memories]}]
                                                                                (cons (pane :room id) (map #(attachment id %) memories))) directory))]
     (normalize layout
                #(or (some #{%} tabs)
                     ;; Its page says so if one is gone.
                     (and (= :proposal (kind %)) (known %))
                     (and (room %) (known %) (destinations (assoc (base %) 2 0))
                          (not (and (resource %) (conversation-memory owned %)))))))))

(defn- toggle [s k] ((if (contains? s k) disj conj) s k))
(defn- remove-tab [column k]
  (let [ks (filterv #(not= % k) (:tabs column))]
    (assoc column :tabs ks :selected (if (= k (:selected column)) (first ks) (:selected column)))))
(defn- select-tab [l i k]
  (-> l (assoc :focus i) (assoc-in [:columns i :selected] k)))

(defn can-split? [{:keys [columns]} tab]
  (and (< (count columns) 3)
       (> (count (:tabs (get columns (index-of columns tab)))) 1)))

(defn- place-tab
  "Slots are gaps in the original strip. Remove the source only after
   validating the destination, then normalize empty stacks exactly once."
  [{:keys [columns] :as l} k i target]
  (let [{:keys [column slot]} target
        before (:tabs (get columns column))
        at (or slot (count before))]
    (cond
      (and (#{:left :right} target) (can-split? l k))
      (let [remaining (update-in columns [i] remove-tab k)
            left? (= :left target)]
        (restore (assoc l :focus (if left? 0 (count columns))
                          :columns (if left? (into [(stack k)] remaining) (conj remaining (stack k))))))

      (and before (nat-int? at) (<= at (count before)))
      (let [prefix (subvec before 0 at)
            suffix (subvec before at)
            moved (into (conj (filterv #(not= k %) prefix) k) (remove #{k}) suffix)]
        (if (= column i)
          (assoc-in l [:columns i :tabs] moved)
          (restore (-> l
                       (update-in [:columns i] remove-tab k)
                       (assoc-in [:columns column :tabs] moved)
                       (select-tab column k)))))
      :else l)))

(defn step [{:keys [columns focus pins cuts] :as l} [op k target]]
  (let [i (index-of columns k)
        n (count columns)
        active (focused l)]
    (case op
      :discuss
      ;; Keep the source mounted. Reuse a visible thread stack, retaining
      ;; its other tabs (including their drafts and pins).
      (let [source (index-of columns target)
            side (first (keep-indexed (fn [j {:keys [selected]}]
                                        (when (and (not= source j) (thread selected)) j))
                                      columns))]
        (cond
          (not (and source (known k) (thread k)
                    (or (#{:proposal :issues} (kind target)) (= (room target) (room k))))) l
          (and i (not= source i)) (select-tab l i k)
          side (if i
                 (step l [:move k {:column side}])
                 (step (assoc l :focus side) [:open k]))
          :else (step (assoc l :focus source) [:alongside k])))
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
                   i (step l [:move k {:column (mod (inc focus) n)}])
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
      :move (if i (place-tab l k i target) l)
      :height (if (and i (integer? target))
                (assoc-in l [:columns i :height] (min 65 (max 20 target))) l)
      :width (if (and (nat-int? k) (< k (count cuts)) (integer? target))
               (assoc-in l [:cuts k] (min (- (get cuts (inc k) 100) 20)
                                          (max (+ (get cuts (dec k) 0) 20) target))) l)
      :appearance (if (contains? themes k) (assoc l :theme k) l)
      :theme (update l :theme themes)
      l)))

(defn route [tab]
  (cond
    (= :proposal (kind tab)) (str "proposal." (nth tab 1) "." (nth tab 3))
    (room tab)
    (str (name (kind tab)) "." (room tab)
         (when-let [[_ id generation] (document tab)] (str "." id "." generation))
         (when (pos? (nth tab 2)) (str "~" (nth tab 2)))
         (when-let [{:keys [thread anchor execution path revision block fragment proposal]} (resource tab)]
           (cond (:settings (resource tab)) "!settings"
                 thread (str "!" thread)
                 anchor (str "!message:" anchor)
                 execution (str "!execution:" execution)
                 (and revision (nil? path)) (str "!revision:" revision)
                 (nil? path) (str "!in:" proposal)
                 :else (str "!" (when proposal (str "in:" proposal "/")) revision (cond block (str "^" block) fragment (str "@" fragment)) "!" path))))
    :else (name tab)))
(defn link [tab]
  (str "?workspace=" #?(:cljs (js/encodeURIComponent (route tab))
                       :clj (str/replace (java.net.URLEncoder/encode (route tab) "UTF-8") "%7E" "~"))))
(defn href [layout] (link (focused layout)))
(defn from-url [layout workspace]
  (if-let [k (or (some #(when (= (name %) workspace) %) fixed-tabs)
                 (when-let [[_ memory id] (and (string? workspace) (re-matches #"proposal\.([a-f0-9-]{36})\.([a-f0-9-]{36})" workspace))]
                   (proposal-tab memory id)))]
    (step layout [:open k])
    (let [[root item path] (when (string? workspace) (str/split workspace #"!" 3))
          [_ proposal place] (when item (re-matches #"(?s)in:([a-z0-9-]+)(?:/(.*))?" item))
          item (if proposal (or place "") item)]
      (if-let [[_ dest id source gen copy]
               (and root (re-matches #"(room|memory)\.([a-z0-9-]{1,64})(?:\.([a-z0-9-]{1,64})\.([1-9][0-9]{0,8}))?(?:~([1-9][0-9]{0,3}))?" root))]
        (step layout [:open (cond-> [(keyword dest) id (if copy (parse-long copy) 0)]
                              source (conj source (parse-long gen))
                              item (conj (cond
                                           path (let [[cut fragment] (str/split item #"@" 2)
                                                      [revision block] (str/split cut #"\^" 2)]
                                                  (cond-> {:path path}
                                                    proposal (assoc :proposal proposal)
                                                    (seq revision) (assoc :revision revision)
                                                    fragment (assoc :fragment fragment)
                                                    block (assoc :block block)))
                                           proposal {:proposal proposal}
                                           (str/starts-with? item "revision:") {:revision (subs item 9)}
                                           (= item "settings") {:settings true}
                                           (str/starts-with? item "message:") {:anchor (subs item 8)}
                                           (str/starts-with? item "execution:") {:execution (subs item 10)}
                                           :else {:thread item})))])
        layout))))
