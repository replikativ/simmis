(ns is.simm.desktop.world-tools
  "Experiment. How a room agent tries the world that it writes.

   The tool reads the files of the Run as its file tools do, drafts included,
   so it needs no right of its own. It runs the rules without an audience and
   lets the host's `camera` draw the scene. What the picture shows can be asked
   of the model that the Run uses, which the Run pays like any other call."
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

(defonce ^{:doc "A function of `{:code :frames :from :at}` that returns `{:png bytes :problems [text]}`, or nil."}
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
      (let [{:keys [png problems]} (take-picture {:code code :frames frames :from from :at at})]
        {:png png :scene (cond-> {:problems (vec problems)}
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

(defn- attempt! [input ctx]
  (let [{:keys [path seconds question]} input
        inputs (parsed (:inputs input) inputs-shape)
        from (point (:from input) "from must be three numbers in JSON, such as [20, 15, 30]")
        at (point (:at input) "at must be three numbers in JSON, such as [0, 0, 0]")
        [_ base] (when (string? path) (re-matches #"(.+)\.(?:world\.clj|scene\.js)" path))]
    (if (nil? path)
      {:type :success :content @guide}
      (do
        (check base "path must end in .world.clj or .scene.js")
        (check (or (nil? seconds) (and (number? seconds) (<= 1 seconds 600))) "seconds must be from 1 to 600")
        (check (or (nil? inputs) (and (vector? inputs) (<= (count inputs) 100)
                                      (every? #(and (number? (:at %)) (<= 0 (:at %)) (map? (:value %))) inputs)))
               inputs-shape)
        (let [rules (text-of ctx (str base ".world.clj")) code (text-of ctx (str base ".scene.js"))
              _ (check rules (str "There is no file " base ".world.clj"))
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
   :description (str "Try a simulation or game that you write as two files of a Memory: NAME.world.clj with its rules in Clojure and "
                     "NAME.scene.js beside it with its 3D scene in three.js. People open the scene as a live, shared world. "
                     "Call it without path first to read how to write them. With path it runs your draft for some simulated seconds "
                     "without anybody watching, draws the last moment and returns errors with their line, key figures over time, "
                     "timing and what the scene reported. With question it also looks at the picture for you, which costs a model call. "
                     "Returns EDN.")
   ;; Asking about the picture spends money, which a host may refuse.
   :effect (fn [{:keys [question] :as input}]
             (if (str/blank? (or question (get input "question"))) :reads
                 {:effect :model/call :resource {:model "vision"}}))
   :parameters {:type "object"
                :properties {:path {:type "string" :description "The .world.clj or .scene.js file, as for read_file."}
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

(defn register! [] (tools/register! tool))
