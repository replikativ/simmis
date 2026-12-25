(ns is.simm.desktop.memory.word
  "One native modal owns one foreign editing session. Keystrokes and history
   live inside the frame. Only an explicit host action requests a snapshot."
  (:require [is.simm.desktop.memory.transfer :as transfer]
            [is.simm.desktop.sync.session :as session]))

(defn- element [tag text]
  (doto (.createElement js/document tag) (aset "textContent" text)))

(defn open! [state pane {:keys [revision path] :as request} load! save!]
  (let [dialog (element "dialog" "")
        bar (element "header" "")
        status (element "span" "Opening…")
        frame (element "iframe" "")
        save (element "button" "Save revision")
        copy (element "button" "Download draft")
        close (element "button" "Close")
        channel (js/MessageChannel.)
        port (.-port1 channel)
        pending (atom nil)
        dirty? (atom false)
        key (random-uuid)
        owner (:actor @state)
        authorized? (fn [{:keys [actor enquiries]}]
                      (let [{:keys [directory]} enquiries]
                        (and owner (= actor owner)
                             (some #{"simmis_save-file"} (session/actions enquiries pane))
                             (session/writable? directory pane)
                             (= (dissoc request :path :revision) (session/file-request directory pane)))))
        message! #(set! (.-textContent status) %)
        busy! (fn [op]
                (reset! pending op)
                (set! (.-inert frame) (boolean op))
                (set! (.-disabled save) (boolean (or op (not @dirty?))))
                (set! (.-disabled copy) (boolean op))
                (set! (.-disabled close) (= op :save)))
        warn! (fn [e] (when @dirty? (.preventDefault e) (set! (.-returnValue e) "")))]
    (letfn [(dispose! []
              (remove-watch state key)
              (.removeEventListener js/window "message" ready!)
              (.removeEventListener js/window "beforeunload" warn!)
              (.close port)
              (.close dialog)
              (.remove dialog))
            (cancel! []
              (when (and (not= :save @pending)
                         (or (not @dirty?) (js/confirm "Discard unsaved document edits?")))
                (dispose!)))
            (fail! [text]
              (busy! nil)
              (message! text))
            (ready! [e]
              (when (and (identical? (.-source e) (.-contentWindow frame))
                         (= "simmis:word-ready" (.-data e)))
                (.removeEventListener js/window "message" ready!)
                (load! (fn [buf]
                         (when (.-isConnected dialog)
                           (if buf
                             (.postMessage (.-contentWindow frame) buf "*" #js [buf (.-port2 channel)])
                             (message! "Unable to read this revision.")))))))
            (serialize! [op]
              (when-not @pending
                (busy! op)
                (message! "Preparing document…")
                (.postMessage port "serialize")))
            (receive! [data]
              (cond
                (= "ready" data) (fail! "Editing a local draft")
                (= "dirty" data) (when-not @pending
                                   (reset! dirty? true)
                                   (set! (.-disabled save) false)
                                   (message! "Unsaved edits"))
                (= "failed" data) (fail! "Cannot export these edits.")
                (= "error" data) (do (busy! :failed) (message! "Editor unavailable. Close to return to preview."))
                (and (instance? js/ArrayBuffer data) (#{:save :copy} @pending))
                (let [blob (js/Blob. #js [data])]
                  (if (= @pending :copy)
                    (let [url (.createObjectURL js/URL blob)
                          a (.createElement js/document "a")]
                      (set! (.-href a) url)
                      (set! (.-download a) (last (.split path "/")))
                      (.click a)
                      (js/setTimeout #(.revokeObjectURL js/URL url) 10000)
                      (fail! "Draft downloaded"))
                    (transfer/read-file!
                     (js/File. #js [blob] path)
                     (fn [{:keys [base64]}]
                       (when (.-isConnected dialog)
                         (save! (assoc (dissoc request :revision) :op :save-file :basis revision :base64 base64)
                                (fn [{:keys [receipt error]}]
                                  (if (:revision receipt)
                                    (dispose!)
                                    (fail! (if (= :stale error)
                                             "Memory changed. Download your draft before reopening."
                                             "Save unconfirmed. Check history before retrying.")))))))
                     #(fail! "Cannot save this file. Download the draft instead (4 MiB limit)."))))))]
      (when (authorized? @state)
        (set! (.-className dialog) "word-edit")
        (.setAttribute dialog "aria-label" (str "Edit " path))
        (.setAttribute frame "sandbox" "allow-scripts")
        (.setAttribute frame "title" "Word editor")
        (.setAttribute status "role" "status")
        (set! (.-className save) "word-save")
        (set! (.-title save) "Save to Memory and return to preview")
        (set! (.-title copy) "Keep a local copy without updating Memory")
        (.append bar (element "strong" path) status copy save close)
        (.append dialog bar frame)
        (set! (.-onclick close) cancel!)
        (set! (.-oncancel dialog) (fn [e] (.preventDefault e) (cancel!)))
        (set! (.-onclick save) #(serialize! :save))
        (set! (.-onclick copy) #(serialize! :copy))
        (set! (.-onmessage port) #(receive! (.-data %)))
        (busy! :opening)
        (.addEventListener js/window "message" ready!)
        (.addEventListener js/window "beforeunload" warn!)
        (add-watch state key (fn [_ _ _ next] (when-not (authorized? next) (dispose!))))
        (set! (.-src frame) "/word-editor.html")
        (.append (.-body js/document) dialog)
        (.showModal dialog)))))
