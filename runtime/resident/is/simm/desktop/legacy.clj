(ns is.simm.desktop.legacy
  "What files of older programs say: the macros of Office files, and text that
   is not in UTF-8. Only reads. Nothing here or elsewhere in Simmis runs a macro."
  (:require [clojure.string :as str]
            [is.simm.desktop.package :as package])
  (:import [java.io ByteArrayInputStream InputStream]
           [java.nio ByteBuffer ByteOrder]
           [java.nio.charset CharacterCodingException Charset]
           [org.apache.poi.poifs.filesystem DirectoryEntry DocumentInputStream FileMagic POIFSFileSystem]
           [org.apache.poi.util RLEDecompressingInputStream]))

(def max-code "Of all macros of a file, unpacked." (* 4 1024 1024))
(def ^:private max-depth 16)

(defn- fail! [reason message] (throw (ex-info message {:reason reason})))

(defn- unpacked
  "What `packed` holds from `offset` on. A few bytes can stand for thousands, so `limit` counts what comes out."
  ^bytes [^bytes packed offset limit]
  (when-not (<= 0 offset (alength packed)) (fail! :invalid "Unreadable macros"))
  (with-open [in (RLEDecompressingInputStream. (ByteArrayInputStream. packed offset (- (alength packed) offset)))]
    (let [out (.readNBytes ^InputStream in (int (inc limit)))]
      (when (> (alength out) limit) (fail! :limit "These macros are too long to read"))
      out)))

(defn- entries [^DirectoryEntry directory] (iterator-seq (.getEntries directory)))
(defn- directories [^DirectoryEntry root]
  (letfn [(below [^DirectoryEntry d depth]
            (cons d (when (< depth max-depth) (mapcat #(below % (inc depth)) (filter #(instance? DirectoryEntry %) (entries d))))))]
    (below root 0)))

(defn- stream ^bytes [^DirectoryEntry directory ^String name]
  (when-not (.hasEntryCaseInsensitive directory name) (fail! :invalid "Unreadable macros"))
  (with-open [in (DocumentInputStream. (.getEntryCaseInsensitive directory name))] (.readAllBytes in)))

(defn- modules
  "The modules that the directory of a project lists, see [MS-OVBA] 2.3.4.2:
   records of an id, a size and that many bytes."
  [^bytes directory]
  (let [in (.order (ByteBuffer/wrap directory) ByteOrder/LITTLE_ENDIAN)]
    (loop [charset (Charset/forName "windows-1252") found []]
      (if (< (.remaining in) 6)
        {:charset charset :modules found}
        (let [id (bit-and 0xffff (.getShort in)) size (.getInt in)
              ;; The record of the version gives a size that is too small by two.
              size (if (= id 0x0009) (+ size 2) size)
              _ (when-not (<= 0 size (.remaining in)) (fail! :invalid "Unreadable macros"))
              data (byte-array size) _ (.get in data)
              number #(let [b (.order (ByteBuffer/wrap data) ByteOrder/LITTLE_ENDIAN)] (case (int size) 2 (bit-and 0xffff (.getShort b)) 4 (.getInt b) (fail! :invalid "Unreadable macros")))
              put (fn [k v] (when (empty? found) (fail! :invalid "Unreadable macros")) (assoc-in found [(dec (count found)) k] v))]
          (case (int id)
            0x0003 (recur (try (Charset/forName (str "windows-" (number))) (catch IllegalArgumentException _ charset)) found)
            0x0019 (recur charset (conj found {:name (String. data ^Charset charset)}))
            0x0047 (recur charset (put :name (String. data "UTF-16LE")))
            0x001a (recur charset (put :stream (String. data ^Charset charset)))
            0x0032 (recur charset (put :stream (String. data "UTF-16LE")))
            0x0031 (recur charset (put :offset (number)))
            (recur charset found)))))))

(defn- project-macros
  "Reads until `max-code`: a project can name one long module many times."
  [^bytes project]
  (with-open [file (POIFSFileSystem. (ByteArrayInputStream. project))]
    (first
     (reduce (fn [[found left] [^DirectoryEntry vba charset {:keys [name offset] stream-name :stream}]]
               (let [code (unpacked (stream vba stream-name) offset left)
                     text (->> (str/split-lines (String. code ^Charset charset))
                               ;; What the editor of Office does not show either.
                               (remove #(str/starts-with? % "Attribute VB_")) (str/join "\n") str/trim)]
                 [(cond-> found (seq text) (conj {:name name :text text})) (- left (alength code))]))
             [[] max-code]
             (for [^DirectoryEntry vba (directories (.getRoot file))
                   :when (and (.hasEntryCaseInsensitive vba "dir") (.hasEntryCaseInsensitive vba "_VBA_PROJECT"))
                   :let [{:keys [charset modules]} (modules (unpacked (stream vba "dir") 0 max-code))]
                   module modules
                   :when (and (:stream module) (:offset module))]
               [vba charset module])))))

(defn macros
  "The macros of an Office file, old or new, as [{:name :text}]. Empty if it has none."
  [raw]
  (when-not (bytes? raw) (fail! :invalid "Expected the bytes of a file"))
  (let [found (try (condp = (FileMagic/valueOf ^bytes raw)
                     FileMagic/OLE2 (project-macros raw)
                     FileMagic/OOXML (into [] (mapcat (fn [[path part]] (when (re-find #"(?i)(^|/)vbaProject\.bin$" path) (project-macros part)))) (package/read-parts raw))
                     (fail! :invalid "This is no Office file"))
                   (catch clojure.lang.ExceptionInfo e (throw e))
                   (catch Exception _ (fail! :invalid "Unreadable macros")))]
    (when (< max-code (reduce + (map (comp count :text) found))) (fail! :limit "These macros are too long to read"))
    found))

(defn- decoded [^bytes raw skip charset]
  (try (let [text (str (.decode (.newDecoder (Charset/forName charset)) (ByteBuffer/wrap raw skip (- (alength raw) skip))))]
         ;; Only what an editor would show: random bytes always have other characters.
         (when-not (re-find #"[\u0000-\u0008\u000b\u000e-\u001f\u007f-\u009f]" text) text))
       (catch CharacterCodingException _ nil)))

(defn text
  "The text of bytes that are not UTF-8, as {:text :encoding}, or nil if they look like
   no text. UTF-16 says so itself. Windows-1252, for Western Europe, is a guess
   if there are such letters."
  [^bytes raw]
  (when (and (bytes? raw) (pos? (alength raw)))
    (let [[a b] (map #(bit-and 0xff %) (take 2 raw))]
      (some (fn [[encoding skip charset]] (when-let [text (decoded raw skip charset)] {:text text :encoding encoding}))
            (case [a b] [0xff 0xfe] [["UTF-16" 2 "UTF-16LE"]] [0xfe 0xff] [["UTF-16" 2 "UTF-16BE"]] [["Windows-1252" 0 "windows-1252"]])))))
