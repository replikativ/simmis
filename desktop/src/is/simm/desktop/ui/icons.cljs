(ns is.simm.desktop.ui.icons
  "Shared navigation icons and labelled, keyboard-accessible actions."
  (:require [clojure.string :as str]
            [org.replikativ.spindel.dom.elements :as el]))

(defn icon [kind]
  (el/svg {:width "16" :height "16" :viewBox "0 0 24 24" :aria-hidden "true"
           :fill "none" :stroke "currentColor" :stroke-width "1.7"
           :stroke-linecap "round" :stroke-linejoin "round"}
    (el/element :path
      {:d (case kind
            :file "M14 3H5v18h14V8zM14 3v5h5"
            :note "M14 3H5v18h14V8zM14 3v5h5M8 12h8M8 16h5"
            :pdf "M14 3H5v18h14V8zM14 3v5h5M8 12h8v5H8z"
            :word "M14 3H5v18h14V8zM14 3v5h5M8 12l1.7 5.5L12 13l2.3 4.5L16 12"
            :sheet "M4 4h16v16H4zM4 9.5h16M4 15h16M10 4v16"
            :image "M4 4h16v16H4zM4 17l5-5 4 4 3-3 4 4M15 8h.01"
            :archive "M3 4h18v4H3zM5 8v12h14V8M10 12h4"
            :data "M9 4c-5 0-2 7-6 8 4 1 1 8 6 8M15 4c5 0 2 7 6 8-4 1-1 8-6 8"
            :rename "M4 20h4L20 8l-4-4L4 16zM13 7l4 4"
            :delete "M4 6h16M9 6V3h6v3M6 6l1 15h10l1-15M10 10v7M14 10v7"
            :upload "M4 16v5h16v-5M12 16V3m-5 5 5-5 5 5"
            :download "M4 16v5h16v-5M12 3v13m-5-5 5 5 5-5"
            :attach "M20 11 10 21a6 6 0 0 1-8-8L13 2a4 4 0 0 1 6 6L8 19a2 2 0 0 1-3-3L15 6"
            :search "M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0 M15 15l6 6"
            :accounting "M4 3h16v18H4zM4 9h16M10 9v12M4 15h16"
            :history "M3 10a9 9 0 1 1 1 7 M3 4v6h6 M12 7v5l4 2"
            :proposals "M6 8v8m12 0v-3a5 5 0 0 0-5-5h-2m3-3-3 3 3 3M6 8a2.5 2.5 0 1 0 0-5 2.5 2.5 0 1 0 0 5M6 21a2.5 2.5 0 1 0 0-5 2.5 2.5 0 1 0 0 5M18 21a2.5 2.5 0 1 0 0-5 2.5 2.5 0 1 0 0 5"
            :video "M3 5h12v14H3z M15 10l6-4v12l-6-4"
            :screen "M3 4h18v12H3z M8 20h8 M12 16v4"
            :calendar "M4 5h16v16H4z M4 10h16 M8 3v4 M16 3v4"
            :feed "M4 5a15 15 0 0 1 15 15M4 11a9 9 0 0 1 9 9M4 18a1 1 0 1 0 2 0a1 1 0 1 0-2 0"
            :sent "M21 3 3 10.5l7 3 3 7zM10 13.5 21 3"
            :mail "M3 4h18v16H3z M3 5l9 8 9-8 M3 19l6-8 M21 19l-6-8"
            :inbox "M3 5h18v14H3z M3 6l9 7 9-7"
            :issues "M12 3l10 18H2z M12 10v5 M12 18h.01"
            :link "M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7L12 5M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7L12 19"
            :reply "M10 5 3 12l7 7v-5c5 0 8 1 11 5-1-7-4-10-11-10z"
            :thread "M3 3h14v10H8l-5 4z M10 16v2h6l5 4V8h-1"
            :participants "M15 20v-2a6 5 0 0 0-12 0v2 M9 11a4 4 0 1 0 0-8 4 4 0 1 0 0 8 M16 4a3.5 3.5 0 0 1 0 7 M17 14q4 1 4 5v1"
            :room "M3 4h18v13H9l-5 4v-4H3z M7 9h10 M7 13h6"
            :memory "M5 3h14v18H5z M8 7h8 M8 11h8 M8 15h4"
            :duplicate "M8 8h12v12H8z M4 14V4h10"
            :pin "M8 3h8l-1 8 3 3v1H6v-1l3-3z M12 15v6"
            :close "M6 6l12 12M6 18 18 6"
            :split "M3 4h18v16H3z M12 4v16"
            :join "M3 4h18v16H3z M3 9h18"
            :swap "M3 8h18l-4-4 M21 16H3l4 4"
            :organization "M3 21V6l12-3v18M15 10h6v11H3M7 9h4M7 13h4M7 17h4"
            :system "M3 4h18v6H3zM3 14h18v6H3zM6 7h2M6 17h2"
            :down "M12 4v16m-7-7 7 7 7-7"
            :back "M20 12H4m7-7-7 7 7 7"
            :play "M6 4v16l13-8z"
            :pause "M8 5v14M16 5v14"
            :inspect "M8 6l-6 6 6 6M16 6l6 6-6 6M14 3l-4 18"
            :bold "M7 4h6a4 4 0 0 1 0 8H7zM7 12h7a4 4 0 0 1 0 8H7z"
            :italic "M10 4h8M6 20h8M14 4l-4 16"
            :code "M8 6l-6 6 6 6M16 6l6 6-6 6"
            :list "M9 6h12M9 12h12M9 18h12M4 6h.01M4 12h.01M4 18h.01"
            :add "M4 12h16M12 4v16"
            :default "M12 3l3 6 6 1-4.5 4.5 1 6-5.5-3-5.5 3 1-6L3 10l6-1z"
            :settings "M4 6h5m4 0h7M4 12h10m4 0h2M4 18h2m4 0h10M9 4h4v4H9zM14 10h4v4h-4zM6 16h4v4H6z"
            :theme "M12 3a9 9 0 1 0 0 18 9 9 0 1 0 0-18 M12 3v18")})))

(defn file
  "The kind of a file, told by its name."
  [path]
  (icon (case (some-> (re-find #"\.([^./]+)$" path) second str/lower-case)
          ("md" "markdown" "txt" "log") :note
          "pdf" :pdf
          ("doc" "docx" "odt") :word
          ("xls" "xlsx" "xlsm" "ods" "csv" "tsv") :sheet
          ("png" "jpg" "jpeg" "gif" "webp" "avif" "bmp" "ico" "svg") :image
          ("mp4" "m4v" "mov" "webm" "ogv" "mp3" "m4a" "aac" "ogg" "oga" "opus" "wav" "flac") :play
          "zip" :archive
          ("edn" "json" "yaml" "yml") :data
          ("clj" "cljc" "cljs" "bb" "js" "ts" "py" "sup") :inspect
          :file)))

(defn tool
  ([icon-key label action] (tool icon-key label action false))
  ([icon-key label action disabled?]
   (el/button {:class (str "shell-tool shell-" (name icon-key))
              :aria-label label :title label :disabled (boolean disabled?) :on-click (fn [_] (action))}
    (icon icon-key))))
