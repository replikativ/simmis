(ns is.simm.desktop.camera
  "Experiment. Draws a scene without anybody watching, for the agent who writes it.

   The code of a scene is not trusted, and a browser on the server stands inside
   its network. So it runs in bubblewrap, for one picture: without a network,
   with none of our files, and with a memory limit where systemd can hold it to
   one. The browser gets every page from us over the same two pipes that steer
   it. Its own sandbox cannot start in there and is off."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [jsonista.core :as json])
  (:import [java.io BufferedInputStream ByteArrayOutputStream File IOException OutputStream]
           [java.util Base64]
           [java.util.concurrent Callable ExecutionException Executors Semaphore TimeUnit]))

(def ^:private origin "Exists only between us and the browser." "https://scene.invalid")
(def ^:private patience-ms 45000)
(def ^:private size {:width 1024 :height 640})

(defn- works? [& command]
  (try (zero? (:exit (apply shell/sh command))) (catch IOException _ false)))

(defn- boxed [^File binary]
  (let [dir (.getParent binary)]
    ["bwrap" "--unshare-all" "--die-with-parent" "--new-session" "--cap-drop" "ALL" "--clearenv" "--setenv" "HOME" "/tmp"
     "--ro-bind" "/usr" "/usr" "--symlink" "usr/bin" "/bin" "--symlink" "usr/lib" "/lib" "--symlink" "usr/lib64" "/lib64"
     "--ro-bind-try" "/etc/fonts" "/etc/fonts" "--ro-bind-try" "/etc/ld.so.cache" "/etc/ld.so.cache"
     "--proc" "/proc" "--dev" "/dev" "--tmpfs" "/tmp" "--ro-bind" dir dir]))

(def ^:private browser
  "Chrome, Chromium or their headless shell, or nil. Nothing without bubblewrap.
   What Ubuntu has as `chromium-browser` only starts a snap, which is not in there."
  (delay (when (works? "bwrap" "--unshare-all" "--ro-bind" "/" "/" "true")
           (some #(let [f (.getCanonicalFile (io/file %))]
                    (when (and (.canExecute f) (apply works? "timeout" "-k" "1" "10" (concat (boxed f) [(str f) "--version"]))) f))
                 (if-let [chosen (not-empty (System/getenv "SIMMIS_BROWSER"))]
                   [chosen]
                   ["/usr/bin/google-chrome" "/usr/bin/chromium" "/usr/bin/chromium-browser"])))))

(defn available? [] (some? @browser))

(def ^:private limited
  (delay (when (works? "systemd-run" "--user" "--scope" "--quiet" "true")
           ["systemd-run" "--user" "--scope" "--quiet" "--collect" "-p" "MemoryMax=1500M" "-p" "MemorySwapMax=0"
            "-p" "TasksMax=400" "-p" "CPUQuota=300%"])))

(defn- command [^File binary]
  (concat @limited
          (boxed binary)
          [;; The browser listens on descriptor 3 and answers on 4.
           "sh" "-c" "exec \"$0\" \"$@\" 3<&0 4>&1 </dev/null >/dev/null 2>/dev/null" (str binary)
           "--headless" "--no-sandbox" "--remote-debugging-pipe" "--user-data-dir=/tmp/profile" "--no-first-run"
           "--use-angle=swiftshader" "--enable-unsafe-swiftshader" "--hide-scrollbars" "--mute-audio"
           ;; Everything in one process tree that is thrown away, so one session sees it all.
           "--disable-features=IsolateSandboxedIframes" "about:blank"]))

(def ^:private stage
  "The part of the desktop that a scene talks to."
  "<!doctype html><meta charset=utf-8><style>html,body{margin:0;height:100%;overflow:hidden}iframe{border:0;width:100%;height:100%}</style>
<script type=application/json id=job>JOB</script><iframe sandbox=allow-scripts></iframe><script>
const {code, frames, look, assets, actions} = JSON.parse(document.getElementById('job').textContent);
const frame = document.querySelector('iframe'), {port1: port, port2} = new MessageChannel(), wait = ms => new Promise(r => setTimeout(r, ms));
let began, answered, failed = false;
const begin = new Promise(r => began = r);
port.onmessage = ({data}) => {
  if (data.type === 'failed') { failed = true; report(data.message); began(); }
  if (data.type === 'input' && actions) {
    try { sceneInput(JSON.stringify(data.value)); }
    catch { report('Cannot encode scene input as JSON'); }
  }
  if (data.type === 'started') began();
  if (data.type === 'pong') answered(data.text);
};
const settle = (readText = false) => new Promise(r => { answered = r; port.postMessage({type: 'ping', readText}); });
frame.onload = async () => {
  frame.contentWindow.postMessage({type: 'simmis:scene', camera: true, code, assets, me: {id: 'agent', name: 'Agent'}}, '*', [port2]);
  await begin;
  for (const f of frames) { port.postMessage({type: 'frame', frame: f}); await wait(100); await settle(); }
  port.postMessage({type: 'look', ...look});
  await settle(); await wait(200);
  for (const [i, action] of (actions || []).entries()) {
    if (failed) break;
    if ('wait-ms' in action) await wait(action['wait-ms']);
    else port.postMessage({type: 'act', action, index: i + 1});
    await settle();
  }
  if (actions) await wait(100);
  const text = await settle(true);
  sceneReady(typeof text === 'string' ? text : '');
};
frame.src = '/scene.html';
</script>")

(defn- job-page ^bytes [{:keys [code frames from at views assets actions]}]
  (let [job (json/write-value-as-string {:code code :frames "FRAMES" :look {:from from :at at :views views} :assets (:items assets) :actions actions})
        ;; The frames are JSON already.
        job (str/replace-first job "\"FRAMES\"" (str "[" (str/join "," frames) "]"))]
    (.getBytes (str/replace-first stage "JOB" (str/replace job "<" "\\u003c")) "UTF-8")))

(def ^:private mapper (json/object-mapper {:decode-key-fn keyword}))

(defn- read-messages!
  "Messages end with a zero byte. Returns when the browser is gone."
  [in handle!]
  (let [in (BufferedInputStream. in 65536)]
    (loop [buffer (ByteArrayOutputStream.)]
      (let [b (.read in)]
        (cond (neg? b) nil
              (zero? b) (do (handle! (json/read-value (.toByteArray buffer) mapper)) (recur (ByteArrayOutputStream.)))
              :else (do (.write buffer b) (recur buffer)))))))

(defn- console-text [{:keys [args]}]
  (str/join " " (map #(or (:description %) (some-> (:value %) str)) args)))

(defn- without-origin [text] (str/replace (str text) #"blob:null/[\w-]+|https://scene\.invalid" "scene"))

(defn- where
  "Line and column in the scene's own code, which runs from a blob."
  [{:keys [url lineNumber columnNumber]}]
  (when (and lineNumber (str/starts-with? (str url) "blob:"))
    (str " (line " (inc lineNumber) ", column " (inc columnNumber) ")")))

(defn- once
  "A scene that fails tells us, and so does the browser. Keep the longer text."
  [problems]
  (let [said #(str/replace % #" \(line \d+(?:, column \d+)?\)$" "")]
    (vec (remove (fn [p] (some #(and (not= % p) (str/includes? % (said p)) (> (count %) (count p))) problems)) problems))))

(defn- sample [^String text limit]
  ;; The scene is untrusted. Enforce the limit here too, without cutting a surrogate pair.
  (if (> (count text) limit)
    (let [end (dec limit)]
      (str (subs text 0 (if (Character/isHighSurrogate (.charAt text (dec end))) (dec end) end)) "…"))
    text))

(defn- drive!
  "Steer one browser until the scene is drawn. `load` gives the files of a page."
  [^Process process load job]
  (let [out (.getOutputStream process) ids (atom 0) waiting (atom {})
        problems (atom []) ready (promise) lines (atom []) sent (atom [])
        problem! (fn [text]
                   (let [p (sample (without-origin text) 1024)]
                     (swap! problems #(if (or (some #{p} %) (>= (count %) 12)) % (conj % p)))))
        diagnostics #(cond-> {:problems (once @problems)}
                       (seq @lines) (assoc :console @lines)
                       (:actions job) (assoc :sent @sent))
        send! (fn [session method params]
                (let [id (swap! ids inc) answer (promise)]
                  (swap! waiting assoc id answer)
                  (locking out
                    (.write ^OutputStream out ^bytes (json/write-value-as-bytes (cond-> {:id id :method method :params params} session (assoc :sessionId session))))
                    (.write out 0) (.flush out))
                  answer))
        page (job-page job)
        give (fn [session {:keys [requestId request]}]
               (let [url (:url request) uri (when (str/starts-with? url origin) (subs url (count origin)))
                     {:keys [headers body]} (cond (= uri "/") {:headers {"Content-Type" "text/html"} :body page}
                                                  uri (load uri))]
                 (cond
                   body (send! session "Fetch.fulfillRequest"
                               {:requestId requestId :responseCode 200
                                :responseHeaders (for [[name value] headers] {:name name :value value})
                                :body (.encodeToString (Base64/getEncoder) ^bytes body)})
                   (re-find #"^(?:blob|data):" url) (send! session "Fetch.continueRequest" {:requestId requestId})
                   :else (do (when-not (= uri "/favicon.ico") (problem! (str "Not available to a scene: " url)))
                             (send! session "Fetch.failRequest" {:requestId requestId :errorReason "BlockedByClient"})))))
        handle! (fn [{:keys [id method params sessionId] :as message}]
                  (if id
                    (let [answer (get @waiting id)]
                      (swap! waiting dissoc id)
                      (when answer (deliver answer message)))
                    (case method
                      "Fetch.requestPaused" (give sessionId params)
                      "Runtime.consoleAPICalled"
                      (let [level (:type params)
                            line (without-origin (console-text params))]
                        (when (#{"error" "warning" "assert"} level) (problem! line))
                        (swap! lines #(vec (take-last 16 (conj % (sample (str level " · " line) 256))))))
                      "Runtime.exceptionThrown" (let [{:keys [text exception] :as details} (:exceptionDetails params)]
                                                  (problem! (str (or (first (some-> (:description exception) str/split-lines)) text) (where details))))
                      ;; What `give` refused it told already, with its address.
                      "Log.entryAdded" (let [{:keys [level text]} (:entry params)]
                                         (when (and (= "error" level) (not (str/includes? text "ERR_BLOCKED_BY_CLIENT"))) (problem! text)))
                      "Runtime.bindingCalled"
                      (let [text (:payload params)]
                        (case (:name params)
                          "sceneReady" (deliver ready text)
                          "sceneInput" (when (:actions job)
                                         (if (and (< (count @sent) 16) (<= (count text) 2048))
                                           (swap! sent conj text)
                                           (problem! "Scene input omitted (16 inputs, 2048 characters each)")))
                          (problem! text)))
                      nil)))
        phase (volatile! "starting the browser")
        until (+ (System/currentTimeMillis) (long patience-ms))
        wait! (fn [answer]
                (let [v (deref answer (max 1 (- until (System/currentTimeMillis))) ::late)]
                  (cond (= v ::late) (throw (ex-info "late" {::late true}))
                        (= v ::gone) (throw (ex-info (str "The browser connection closed while " @phase ".") {}))
                        (:error v) (throw (ex-info (str "The browser refused: " (:message (:error v))) {}))
                        :else (:result v v))))
        reader (Thread/startVirtualThread
                #(try (read-messages! (.getInputStream process) handle!)
                      (catch IOException _ nil)
                      (finally (deliver ready ::gone) (run! (fn [p] (deliver p ::gone)) (vals @waiting)))))]
    (try
      (let [target (:targetId (wait! (send! nil "Target.createTarget" {:url "about:blank"})))
            session (:sessionId (wait! (send! nil "Target.attachToTarget" {:targetId target :flatten true})))]
        (doseq [[method params] [["Emulation.setDeviceMetricsOverride" (assoc size :deviceScaleFactor 1 :mobile false)]
                                 ["Fetch.enable" {:patterns [{:urlPattern "*"}]}]
                                 ["Runtime.enable" {}] ["Log.enable" {}] ["Page.enable" {}]
                                 ["Runtime.addBinding" {:name "report"}] ["Runtime.addBinding" {:name "sceneReady"}]
                                 ["Runtime.addBinding" {:name "sceneInput"}]]]
          (wait! (send! session method params)))
        (vreset! phase "drawing the scene")
        (send! session "Page.navigate" {:url (str origin "/")})
        (let [text (wait! ready)]
          (vreset! phase "capturing the picture")
          (let [{:keys [data]} (wait! (send! session "Page.captureScreenshot" {:format "png"}))]
            (cond-> (assoc (diagnostics) :png (.decode (Base64/getDecoder) ^String data))
              (not (str/blank? text)) (assoc :html-text (sample text 1024))))))
      (catch clojure.lang.ExceptionInfo e
        (update (diagnostics) :problems conj
                (if (::late (ex-data e))
                  (str "The scene was not drawn within " (quot patience-ms 1000) " seconds. Does it loop without end, or draw too much?")
                  (ex-message e))))
      (finally (.interrupt ^Thread reader)))))

(def ^:private one-at-a-time (Semaphore. 1 true))

(defn- with-browser-owner [f]
  ;; On Linux bubblewrap --die-with-parent follows the OS thread that
  ;; spawned it. A virtual thread can outlive that carrier. Keep one platform
  ;; thread from launch through destruction, including on caller cancellation.
  (with-open [owner (Executors/newSingleThreadExecutor)]
    (let [work (.submit owner ^Callable (bound-fn [] (f)))]
      (try (.get work)
           (catch ExecutionException e (throw (.getCause e)))
           (catch InterruptedException e
             (.cancel work true)
             (throw e))))))

(defn picture
  "Draw a scene and return `{:png bytes :problems [text]}`, without `:png` when
   it could not be drawn. Optional `:html-text` is a sample from the scene's DOM.
   `job` has the `:code` of the scene, the last `:frames` of
   its world as JSON, and optionally `:from` where to look `:at` what. `load`
   returns the `:headers` and `:body` that the desktop serves at a path, or nil."
  [load job]
  (when-not (available?) (throw (ex-info "This server has no browser, so it cannot draw scenes." {:reason :unavailable})))
  (when-not (.tryAcquire ^Semaphore one-at-a-time 60 TimeUnit/SECONDS)
    (throw (ex-info "The browser is busy. Try again later." {:reason :busy})))
  (try
    (with-browser-owner
      (fn []
        (let [process (.start (doto (ProcessBuilder. ^java.util.List (vec (command @browser)))
                                (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)))]
          (try (drive! process load job)
               (catch IOException _ {:problems ["The browser connection closed during capture."]})
               (finally (.destroyForcibly process))))))
    (catch IOException _ {:problems ["The browser did not start."]})
    (finally (.release ^Semaphore one-at-a-time))))
