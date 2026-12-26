(ns is.simm.view.page
  "A page is what people open. It can have several files beside each other: the
   page itself, the rules of a world and its 3D scene. A scene without a page
   is shown as one."
  (:require [clojure.string :as str]))

(def ^:private endings [[:page ".view.clj"] [:rules ".world.clj"] [:scene ".scene.js"]])

(defn kind [path]
  (when path (some (fn [[k ending]] (when (str/ends-with? path ending) k)) endings)))

(defn- stem [path] (subs path 0 (- (count path) (count (some (fn [[k ending]] (when (= k (kind path)) ending)) endings)))))
(defn- folder [path] (str/replace path #"[^/]*$" ""))

(defn title
  "What a page is called: `(def title \"…\")` in its text, or words from its file name."
  [path text]
  (or (when (and text (= :page (kind path))) (second (re-find #"(?m)^\(def\s+title\s+\"([^\"\\\r\n]{1,100})\"" text)))
      (str/capitalize (str/trim (str/replace (last (str/split (stem path) #"/")) #"[-_]+" " ")))))

(defn files
  "`{:kind :path}` of the files that belong together with `path`, as far as they
   are among `paths`: those with the same name, and what the text of a page names."
  [path text paths]
  (let [there? (set paths)
        named (when (= :page (kind path)) (map #(str (folder path) (second %)) (re-seq #"\"([^\"\s]+\.(?:world\.clj|scene\.js))\"" (or text ""))))
        found (filter there? (distinct (concat (map #(str (stem path) (second %)) endings) named)))]
    (vec (for [[k] endings p found :when (= k (kind p))] {:kind k :path p}))))

(defn front "The file to open for people, among `files`." [files]
  (some (fn [k] (some #(when (= k (:kind %)) (:path %)) files)) [:page :scene]))
