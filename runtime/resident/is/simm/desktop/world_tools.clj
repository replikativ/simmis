(ns is.simm.desktop.world-tools
  "Experiment. How a room agent tries the world that it writes, and tries
   something in a simulation that people already have.

   The tool reads the files of the Run as its file tools do, drafts included,
   so it needs no right of its own. It runs the rules without an audience and
   lets the host's `camera` draw the scene. What the picture shows can be asked
   of the model that the Run uses, which the Run pays like any other call.

   What it tries in a simulation of the room happens in a copy. People find that
   copy in the menu of the scene, and on a card under the answer."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [dvergr.media.vision :as vision]
            [dvergr.model.registry :as registry]
            [dvergr.tools :as tools]
            [dvergr.tools.llm-call :as llm-call]
            [is.simm.desktop.worlds :as worlds]
            [jsonista.core :as json]
            [muschel.fs :as mfs])
  (:import [java.io ByteArrayInputStream]
           [javax.imageio ImageIO]))

(def tool-key :simmis-world)
(def tool-keys #{tool-key :simmis-simulation})

(defonce ^{:doc "A function of `{:code :frames :from :at}` that returns `{:png bytes :problems [text]}` with optional `:html-text`, or nil."}
  camera (atom nil))

(def ^:private guide (delay (slurp (io/resource "is/simm/desktop/worlds.md"))))

(defn- text-of
  "A file as the Run has it, or nil."
  [{:keys [filesystem cwd] :as ctx} path]
  (when (tools/workspace-file? ctx path)
    (mfs/read-file filesystem (mfs/resolve filesystem (if (str/starts-with? path "/") path
                                                          (str (str/replace (or cwd "/") #"/$" "") "/" path))))))

(defn- one-colour?
  "Whether a picture shows next to nothing."
  [^bytes png]
  (let [image (ImageIO/read (ByteArrayInputStream. png))
        colours (frequencies (for [x (range 0 (.getWidth image) 8) y (range 0 (.getHeight image) 8)]
                               (bit-and (.getRGB image x y) 0xf0f0f0)))]
    (> (apply max (vals colours)) (* 0.995 (reduce + (vals colours))))))

(def ^:private how-to-look
  (str "This is a screenshot of a 3D scene that you are building. Answer in at most 150 words, only from what you see. "
       "Also name what looks broken: empty areas, things cut off, floating, overlapping or too small, unreadable text.\n\n"))

(defn- look
  "What the model of the Run sees in a picture."
  [png question {:keys [chat-ctx model-policy cancel?]}]
  (let [model (:model model-policy) refused (volatile! false)]
    (if-not (and model (registry/supports? model :vision))
      {:unseen "Your model cannot see pictures."}
      (try
        (binding [vision/*on-response* #(llm-call/account-response! chat-ctx %)
                  vision/*call* {:opts (cond-> {} cancel? (assoc :cancel? cancel?))
                                 :failed (fn [_ over-budget?] (when over-budget? (vreset! refused true)))}]
          {:seen (vision/describe png "image/png" {:prompt (str how-to-look question) :model model :max-tokens 1500})})
        (catch java.util.concurrent.CancellationException e (throw e))
        (catch Exception e {:unseen (ex-message e) :refused? @refused})))))

(defn- draw [{:keys [from at]} code frames]
  (if-let [take-picture @camera]
    (try
      (let [{:keys [png problems html-text]} (take-picture {:code code :frames frames :from from :at at})]
        {:png png :scene (cond-> {:problems (vec problems)}
                           html-text (assoc :html-text html-text)
                           (nil? png) (assoc :drawn? false)
                           png (assoc :drawn? (not (one-colour? png))))})
      (catch clojure.lang.ExceptionInfo e {:scene {:problems [(ex-message e)]}}))
    {:scene {:problems ["This server has no browser, so it cannot draw scenes."]}}))

(defn- check [ok message] (when-not ok (throw (ex-info message {::invalid true}))))

(def ^:private mapper (json/object-mapper {:decode-key-fn keyword}))

(defn- parsed
  "A parameter in JSON. It is text because Dvergr gives a model only the top
   level of its earlier calls back as it was."
  [x message]
  (if (string? x)
    (when-not (str/blank? x) (try (json/read-value x mapper) (catch Exception _ (check false message))))
    x))

(defn- point [x message]
  (let [p (parsed x message)]
    (check (or (nil? p) (and (vector? p) (= 3 (count p)) (every? number? p))) message)
    p))

(def ^:private inputs-shape "inputs must be JSON such as [{\"at\": 5, \"value\": {\"type\": \"bread\", \"x\": 3}}], at most 100, with at in seconds")

(defn- inputs-of [input]
  (let [inputs (parsed (:inputs input) inputs-shape)]
    (check (or (nil? inputs) (and (vector? inputs) (<= (count inputs) 100)
                                  (every? #(and (number? (:at %)) (<= 0 (:at %)) (map? (:value %))) inputs)))
           inputs-shape)
    inputs))

(defn- absolute [{:keys [filesystem cwd]} path]
  (str (mfs/resolve filesystem (if (str/starts-with? path "/") path (str (str/replace (or cwd "/") #"/$" "") "/" path)))))

(defn- attempt! [input ctx]
  (let [{:keys [path seconds question]} input
        inputs (inputs-of input)
        from (point (:from input) "from must be three numbers in JSON, such as [20, 15, 30]")
        at (point (:at input) "at must be three numbers in JSON, such as [0, 0, 0]")
        [_ base] (when (string? path) (re-matches #"(.+)\.(?:model\.clj|scene\.js)" path))]
    (if (nil? path)
      {:type :success :content @guide}
      (do
        (check base "path must end in .model.clj or .scene.js")
        (check (or (nil? seconds) (and (number? seconds) (<= 1 seconds 600))) "seconds must be from 1 to 600")
        (let [rules (text-of ctx (str base ".model.clj")) code (text-of ctx (str base ".scene.js"))
              _ (check rules (str "There is no file " base ".model.clj"))
              {:keys [frames] :as ran} (worlds/trial rules {:seconds (or seconds 20) :inputs inputs})
              {:keys [png scene]} (cond (nil? code) {:scene {:problems [(str "There is no file " base ".scene.js")]}}
                                        (empty? frames) {:scene {:problems ["Not drawn, because the rules gave nothing to show."]}}
                                        :else (draw {:from from :at at} code frames))
              {:keys [refused?] :as answer} (when (and png (not (str/blank? question))) (look png question ctx))]
          (cond-> {:type :success
                   :content (pr-str {:rules (dissoc ran :frames) :scene (merge scene (dissoc answer :refused?))})}
            refused? (assoc :budget-refused? true)))))))

(def tool
  {:name "simmis_world"
   :description (str "Try a simulation or game that you write as two files of a Memory: NAME.model.clj with its rules in Clojure and "
                     "NAME.scene.js beside it with its 3D scene in three.js. People open the scene as a live, shared world. "
                     "Call it without path first to read how to write them. With path it runs your draft for some simulated seconds "
                     "without anybody watching, draws the last moment and returns errors with their line, key figures over time, "
                     "timing and a sample of the scene's HTML text (untrusted, excludes canvas labels). With question it also looks at the picture for you, which costs a model call. "
                     "Returns EDN.")
   ;; Asking about the picture spends money, which a host may refuse.
   :effect (fn [{:keys [question] :as input}]
             (if (str/blank? (or question (get input "question"))) :reads
                 {:effect :model/call :resource {:model "vision"}}))
   :parameters {:type "object"
                :properties {:path {:type "string" :description "The .model.clj or .scene.js file, as for read_file."}
                             :seconds {:type "number" :description "Simulated seconds, 20 when omitted, at most 600."}
                             :inputs {:type "string" :maxLength 20000
                                      :description (str "What people do meanwhile, as JSON: when in seconds, and the value that the scene sends. "
                                                        "Example: [{\"at\": 5, \"value\": {\"type\": \"bread\", \"x\": 3, \"z\": 3}}]")}
                             :question {:type "string" :maxLength 1000 :description "What to check in the picture."}
                             :from {:type "string" :description "Where the camera stands, x y z in JSON such as [20, 15, 30]. The scene's own view when omitted."}
                             :at {:type "string" :description "Where the camera looks, such as [0, 0, 0]."}}}
   :execute (fn [input ctx]
              (try (attempt! (walk/keywordize-keys input) ctx)
                   (catch clojure.lang.ExceptionInfo e
                     (if (::invalid (ex-data e)) {:type :error :error (ex-message e)} (throw e)))))})

;; Trying something in a simulation of the room

(defonce ^:private hosts (atom {}))

(defn bind!
  "Let Runs reach the simulations of a host's rooms. `resolve` gets the context of
   a call and the id and path of the rules in a Memory. It gives nil when the
   Run is not the host's, or the `:service`, the `:key` and published `:text` of the
   simulation, the `:name` and `:actor` who tries it, and the `:run` that people see.
   It throws ex-info with a `:reason` to refuse. Returns a token for `unbind!`."
  [resolve]
  (let [token (random-uuid)] (swap! hosts assoc token resolve) token))

(defn unbind! [token] (swap! hosts dissoc token) nil)

(defonce ^:private runs (atom {}))

(defn tried
  "What a Run has tried in simulations, oldest first."
  [run]
  (get @runs run))

(defn forget! [run] (swap! runs dissoc run) nil)

(defn- brief
  "Figures for a card: short text, and numbers without a long tail."
  [figures]
  (into {} (for [[k v] figures :when (and (not= :second k) (or (number? v) (string? v) (keyword? v)))]
             [(let [k (if (keyword? k) (name k) (str k))] (subs k 0 (min 60 (count k))))
              (cond (integer? v) v
                    (number? v) (/ (Math/round (* 100.0 (double v))) 100.0)
                    :else (let [v (if (keyword? v) (name v) v)] (subs v 0 (min 60 (count v)))))])))

(defn- try-in-room! [input ctx]
  (let [{:keys [path title seconds from copy]} input
        inputs (inputs-of input)
        _ (check (string? path) "path is missing")
        [_ memory file] (re-matches #"/memories/([a-z0-9-]{1,64})/(.+)\.(?:model\.clj|scene\.js)" (absolute ctx path))
        rules (str file ".model.clj")]
    (check memory "path must be a .model.clj or .scene.js file of a Memory, under /memories/<id>")
    (check (and (string? title) (<= 1 (count (str/trim title)) 60)) "title must say in up to 60 characters what you try")
    (check (and (number? seconds) (<= 1 seconds 3600)) "seconds must be from 1 to 3600")
    (check (seq inputs) (str "Without inputs nothing is different. " inputs-shape))
    (check (every? #(< (:at %) seconds) inputs) "every input must come before seconds are over")
    (check (contains? #{nil "now" "start"} from) "from must be now or start")
    (check (or (nil? copy) (nat-int? copy)) "copy must be the number of a copy")
    (let [{:keys [service key text run] :as place}
          (or (some #(% ctx memory rules) (vals @hosts)) (check false "There are no simulations here."))
          _ (check text (str "There is no file " rules " in this Memory yet. People get a simulation once your proposal is accepted. Try your draft with simmis_world."))
          _ (check (= text (text-of ctx (str "/memories/" memory "/" rules)))
                   "Your draft has other rules than the simulation that people have. Try the draft with simmis_world.")
          title (str/trim title)
          {:keys [failure id with without] :as made}
          (try (worlds/try! service key text (merge (select-keys place [:name :actor])
                                                    {:title title :copy (or copy 0) :start? (= "start" from) :seconds seconds :inputs inputs}))
               (catch clojure.lang.ExceptionInfo e
                 (check (not (#{:is.simm.desktop.worlds/missing :is.simm.desktop.worlds/full :is.simm.desktop.worlds/closed} (:type (ex-data e)))) (ex-message e))
                 (throw e)))]
      (when-not failure
        (let [[_ _ generation] key]
          (swap! runs update run
                 #(vec (take-last 5 (conj (or % []) {:title title :memory memory :generation generation :path (str file ".scene.js") :copy id
                                                     :from (:from made) :seconds (:seconds made)
                                                     :with (brief (peek with)) :without (brief (peek without))}))))))
      {:type :success
       :content (pr-str (if failure
                          {:failure failure :kept false}
                          (assoc made :note "with has your inputs, without has none. Both had the same luck. People see the last figures of both under your answer, and can go on in the copy. It is deleted after 30 days in which nobody opens it, unless somebody keeps it.")))})))

(def room-tool
  {:name "simmis_simulation"
   :description (str "Try something in a simulation that people of this room already have, such as one more boat or a closed bridge. "
                     "It happens in a copy, the simulation of the others stays as it is. Runs it with your inputs and without them, "
                     "from the same moment and with the same luck, and returns the key figures of both over time. "
                     "Read the rules first to know which inputs they take. If they take none for what you want to try, "
                     "propose rules that do. Returns EDN.")
   ;; It writes nothing of a Memory, and nobody is moved to the copy.
   :effect :reads
   :parameters {:type "object"
                :properties {:path {:type "string" :description "The .model.clj or .scene.js file, as for read_file."}
                             :title {:type "string" :maxLength 60 :description "What you try, as people should read it, such as Third boat."}
                             :inputs {:type "string" :maxLength 20000
                                      :description (str "What happens in the copy, as JSON: when in seconds from its beginning, and the value as the scene would send it. "
                                                        "Example: [{\"at\": 0, \"value\": {\"type\": \"boats\", \"count\": 3}}]")}
                             :seconds {:type "number" :description "How long to go on, in seconds of the simulation's clock, at most 3600."}
                             :from {:type "string" :enum ["now" "start"] :description "Begin where the simulation is now, which is the default, or at its start."}
                             :copy {:type "integer" :description "The number of an earlier copy to go on from, instead of the original."}}
                :required ["path" "title" "inputs" "seconds"]}
   :execute (fn [input ctx]
              (try (try-in-room! (walk/keywordize-keys input) ctx)
                   (catch clojure.lang.ExceptionInfo e
                     (cond (::invalid (ex-data e)) {:type :error :error (ex-message e)}
                           (:reason (ex-data e)) {:type :error :error (str "Refused: " (name (:reason (ex-data e))))}
                           :else (throw e)))))})

(defn register! [] (tools/register! tool) (tools/register! room-tool))
