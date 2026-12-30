(ns is.simm.desktop.camera-test
  "Needs bubblewrap and Chrome, or SIMMIS_BROWSER. Without them there is nothing to
   test, which only fails where SIMMIS_NEEDS_CAMERA is set."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [is.simm.desktop.camera :as camera]
            [is.simm.desktop.server :as server]
            [is.simm.desktop.world-tools :as world-tools]
            [is.simm.desktop.worlds :as worlds])
  (:import [java.io ByteArrayInputStream]
           [javax.imageio ImageIO]))

(def ^:private guide (:content ((:execute world-tools/tool) {} {})))
(def ^:private pond (second (re-find #"(?s)```js\n(.*?)```" guide)))
(def ^:private rules (second (re-find #"(?s)```clojure\n(.*?)```" guide)))
(def ^:private frames (delay (:frames (worlds/trial rules {:seconds 2}))))

(defn- take! [code & [more]] (camera/picture @#'server/scene-file (merge {:code code :frames @frames} more)))
(defn- scene [& lines] (str/join "\n" (concat ["import {stage} from 'simmis/scene';" "export default function a(world) {" "  const {scene, each} = stage();"] lines ["}"])))
(defn- yellow [{:keys [png]}]
  (let [image (ImageIO/read (ByteArrayInputStream. png))]
    (count (for [x (range 0 (.getWidth image) 4) y (range 0 (.getHeight image) 4)
                 :let [c (.getRGB image x y) r (bit-and (bit-shift-right c 16) 255) b (bit-and c 255)]
                 :when (> r (+ b 90))] 1))))

(deftest the-browser-owner-outlives-caller-interruption
  (let [started (promise) closed (promise) stopped (promise)
        caller (Thread/startVirtualThread
                (fn []
                  (try
                    (#'camera/with-browser-owner
                     (fn []
                       (deliver started (Thread/currentThread))
                       (try (Thread/sleep 30000)
                            (finally (deliver closed true)))))
                    (catch InterruptedException _ (deliver stopped (realized? closed))))))]
    (try
      (let [owner (deref started 5000 nil)]
        (is (some? owner))
        (when owner (is (not (.isVirtual ^Thread owner)))))
      (finally (.interrupt caller)))
    (is (= true (deref stopped 5000 :timeout)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"test failure"
                          (#'camera/with-browser-owner #(throw (ex-info "test failure" {})))))))

(deftest a-scene-is-drawn
  (when (camera/available?)
    (let [{:keys [problems] :as far} (take! pond)]
      (is (empty? problems))
      (is (nil? (:html-text far)))
      (is (pos? (yellow far)) "ducks")
      (is (> (yellow (take! pond {:from [0 60 1] :at [0 0 0]})) 0) "from above"))))

(deftest a-scene-gets-only-its-declared-assets-before-the-first-frame
  (when (camera/available?)
    (let [code (str "// @asset bus.glb\nexport default async function(world) {"
                    " const a = await world.file('bus.glb');"
                    " const bytes = new Uint8Array(await a.arrayBuffer());"
                    " let missing = false; try {await world.file('missing.glb')} catch(e) {missing = true}"
                    " world.onFrame(f => document.body.textContent ="
                    " [f.tick, a.type, bytes.join('-'), missing].join(' ')); }")
          r (with-redefs [world-tools/camera (atom (partial camera/picture @#'server/scene-file))]
              (world-tools/draw-frames code @frames
                                       {:assets {"bus.glb" (byte-array [0 -1 -128])
                                                 "missing.glb" (byte-array [3])}}))]
      (is (= [1024 640] [(:width r) (:height r)]))
      (is (bytes? (:png r)))
      (is (empty? (get-in r [:scene :problems])))
      (is (= "20 model/gltf-binary 0-255-128 true" (get-in r [:scene :html-text]))))))

(deftest exercising-controls-in-one-camera-session
  (when (camera/available?)
    (let [code "export default function(world) {
                  document.body.innerHTML = '<input id=q><button>Try</button><output></output>';
                  for (let i=0;i<20;i++) console.log(i, 'x'.repeat(300));
                  const q = document.querySelector('#q');
                  q.onkeydown = e => console.log('key', e.key);
                  document.querySelector('button').onclick = () => {
                    document.querySelector('output').textContent = q.value;
                    world.send({name:q.value});
                  };
                }"
          actions [{:fill "#q" :value "Main"} {:press "Enter"} {:click "button"} {:wait-ms 10}]
          draw (fn [frame actions]
                 (with-redefs [world-tools/camera (atom (partial camera/picture @#'server/scene-file))]
                   (world-tools/draw-frames code [frame] {:actions actions})))
          result (draw (peek @frames) actions)
          {:keys [console sent problems html-text]} (:scene result)]
      (is (bytes? (:png result)))
      (is (empty? problems))
      (is (= actions (:actions result)))
      (is (= 16 (count console)))
      (is (every? #(<= (count %) 256) console))
      (is (some #(str/includes? % "key Enter") console))
      (is (str/includes? html-text "Main"))
      (is (= ["{\"name\":\"Main\"}"] sent))
      (let [blocked (:scene (draw "{\"state\":{},\"tick\":2,\"live\":false}"
                                  [{:click "button"} {:click ".missing"} {:click "button"}]))]
        (is (= [] (:sent blocked)))
        (is (some #(str/includes? % "Viewing history") (:problems blocked)))
        (is (some #(str/includes? % "Action 2") (:problems blocked)))))))

(deftest a-camera-can-draw-a-region-of-one-sheet
  (when (camera/available?)
    (let [sheet (java.awt.image.BufferedImage. 16 32 java.awt.image.BufferedImage/TYPE_INT_RGB)
          out (java.io.ByteArrayOutputStream.)
          _ (doseq [y (range 32) x (range 16)]
              (.setRGB sheet x y (if (< y 16) 0xffff00 0x0000ff)))
          _ (ImageIO/write sheet "png" out)
          media {:assets {:items [["tiles.png" "image/png" (.encodeToString (java.util.Base64/getEncoder) (.toByteArray out))]]}}
          draw (fn [y]
                 (take!
                  (str "import {stage,texture,atlas} from 'simmis/scene';"
                       "export default async function(world){"
                       " const {scene,THREE}=stage({size:4,sky:'#000000',from:[0,0,1]});"
                       " const sheet=atlas(await texture(world,'tiles.png'));"
                       " const map=sheet.region(0," y ",16,16);"
                       " scene.add(new THREE.Mesh(new THREE.PlaneGeometry(3,3),new THREE.MeshBasicMaterial({map})));}")
                  media))
          top (draw 0) bottom (draw 16)]
      (is (empty? (:problems top)))
      (is (empty? (:problems bottom)))
      (is (> (yellow top) 1000))
      (is (zero? (yellow bottom))))))

(deftest a-camera-sample-settles-buffered-motion
  (when (camera/available?)
    (let [code (str "import {follow} from 'simmis/scene';\n"
                    "export default function(world) {\n"
                    "  const sample = follow(world, {bufferTicks: 5});\n"
                    "  addEventListener('simmis:look', () => {\n"
                    "    const {before, now} = sample();\n"
                    "    document.body.append(before.tick + ' to ' + now.tick);\n"
                    "  });\n}")
          ;; Even a slow browser would need five seconds to drain this buffer.
          frames ["{\"tick\":7,\"hz\":1}" "{\"tick\":8,\"hz\":1}"]]
      (is (= "8 to 8" (:html-text (take! code {:frames frames})))))))

(deftest html-text-comes-from-the-last-frame
  (when (camera/available?)
    (let [label (scene "  const button = document.createElement('button'); document.body.append(button);"
                       "  world.onFrame(f => { button.textContent = 'Tick ' + f.tick; });")
          sample (scene "  document.body.append('x'.repeat(2000));")]
      (is (= "Tick 20" (:html-text (take! label))))
      (is (= (str (apply str (repeat 1023 "x")) "…") (:html-text (take! sample))))))
  (let [prefix (apply str (repeat 1022 "a"))]
    (is (= (str prefix "…") (#'camera/sample (str prefix "🌲🌲") 1024)))))

(deftest a-broken-scene-says-where
  (when (camera/available?)
    (let [problem (comp first :problems take!)]
      (is (re-find #"Unexpected token.*line 4" (problem (scene "  const x = ;"))))
      (is (re-find #"reading 'bar'.*line 4" (problem (scene "  scene.foo.bar();"))))
      (is (re-find #"reading 'bar'.*line 5" (problem (scene "  each(() => {" "    scene.foo.bar(); });"))))
      (is (re-find #"no default function" (problem "export const a = 1;"))))))

(deftest a-scene-reaches-nothing
  (when (camera/available?)
    (let [{:keys [problems]} (take! (scene "  for (const url of ['http://127.0.0.1:1/', 'https://scene.invalid/js/app.js', 'file:///etc/passwd'])"
                                           "    fetch(url).then(() => console.error('REACHED ' + url), () => {});"))]
      (is (seq problems))
      (is (not-any? #(str/starts-with? % "REACHED") problems)))))

(deftest a-picture-that-is-gone-is-told
  (when (camera/available?)
    (let [{:keys [png problems]} (take! (scene "  const url = URL.createObjectURL(new Blob(['x']));" "  URL.revokeObjectURL(url);"
                                               "  new Image().src = url;"))]
      (is (some? png))
      (is (some #(re-find #"load.*resource" %) problems)))))

(deftest several-angles-of-one-frame
  (when (camera/available?)
    (let [code (str "import {stage} from 'simmis/scene';"
                    "export default function(){const {scene,THREE:{Mesh,BoxGeometry,MeshBasicMaterial}}=stage({size:4});"
                    "const paints=[0xff0000,0x00ff00,0x0000ff,0xffff00,0xff00ff,0x00ffff];"
                    "scene.add(new Mesh(new BoxGeometry(2,2,2),paints.map(color=>new MeshBasicMaterial({color,toneMapped:false}))));}")
          views [[5 0 0] [-5 0 0] [0 5 0] [0 -5 0] [0 0 5] [0 0 -5]]
          {:keys [png problems]} (take! code {:views views :at [0 0 0]})
          image (ImageIO/read (ByteArrayInputStream. png))]
      (is (empty? problems))
      (is (= [0xff0000 0x00ff00 0x0000ff 0xffff00 0xff00ff 0x00ffff]
             (for [y [160 480] x [170 512 853]]
               (bit-and 0xffffff (.getRGB image x y))))))))

(deftest there-is-a-camera-where-one-is-needed
  (when (System/getenv "SIMMIS_NEEDS_CAMERA") (is (camera/available?))))

(defn -main []
  (let [{:keys [fail error]} (clojure.test/run-tests 'is.simm.desktop.camera-test)]
    (shutdown-agents)
    (System/exit (if (zero? (+ fail error)) 0 1))))
