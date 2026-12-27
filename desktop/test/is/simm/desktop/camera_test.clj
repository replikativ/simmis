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
(def ^:private frames (delay (:frames (worlds/trial (second (re-find #"(?s)```clojure\n(.*?)```" guide)) {:seconds 2}))))

(defn- take! [code & [more]] (camera/picture @#'server/scene-file (merge {:code code :frames @frames} more)))
(defn- scene [& lines] (str/join "\n" (concat ["import {stage} from 'simmis/scene';" "export default function a(world) {" "  const {scene, each} = stage();"] lines ["}"])))
(defn- yellow [{:keys [png]}]
  (let [image (ImageIO/read (ByteArrayInputStream. png))]
    (count (for [x (range 0 (.getWidth image) 4) y (range 0 (.getHeight image) 4)
                 :let [c (.getRGB image x y) r (bit-and (bit-shift-right c 16) 255) b (bit-and c 255)]
                 :when (> r (+ b 90))] 1))))

(deftest a-scene-is-drawn
  (when (camera/available?)
    (let [{:keys [problems] :as far} (take! pond)]
      (is (empty? problems))
      (is (pos? (yellow far)) "ducks")
      (is (> (yellow (take! pond {:from [0 60 1] :at [0 0 0]})) 0) "from above"))))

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

(deftest there-is-a-camera-where-one-is-needed
  (when (System/getenv "SIMMIS_NEEDS_CAMERA") (is (camera/available?))))

(defn -main []
  (let [{:keys [fail error]} (clojure.test/run-tests 'is.simm.desktop.camera-test)]
    (shutdown-agents)
    (System/exit (if (zero? (+ fail error)) 0 1))))
