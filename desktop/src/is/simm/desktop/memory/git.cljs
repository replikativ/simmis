(ns is.simm.desktop.memory.git
  "Git previews from a configured upstream or a GitHub project."
  (:require [clojure.string :as str]
            [is.simm.desktop.review.comparison :as comparison]
            [org.replikativ.spindel.dom.elements :as el]))

(defn- failure [reason]
  (case reason
    :rewritten "The GitHub branch no longer contains the last imported commit. Check its history before continuing."
    :behind "The remote has other commits. Preview a pull first."
    :conflict "The histories could not be merged cleanly. Resolve the differences in Git first."
    :managed "The changes redefine a type or remove a record. Do that in Simmis."
    :record "The changes include a record that does not fit its type."
    :referenced "The changes remove a page that a record still uses."
    :limit "This exceeds the review limits. For a larger import, try pushing a branch from a local clone."
    :special "The changes include a symbolic link or submodule. Only ordinary files are possible."
    :missing "No commit found. Check the branch and source."
    :invalid "The changes include an unsupported file, path or history."
    (:stale :remote-changed) "The Memory or branch changed. Preview again."
    :denied "Access changed. Reopen Memory settings."
    "Could not complete the exchange. Check the repository and server credentials."))

(defn- github-form [submit! waiting {:keys [url ref credentials]}]
  (el/form {:class "github-import"
            :on-submit (fn [event]
                         (.preventDefault event)
                         (let [form (js/FormData. (.-currentTarget event))
                               selected (.get form "account")
                               account (some #(when (= selected (:revision %)) %) credentials)
                               branch (str/trim (.get form "branch"))]
                           (when (and (not waiting) (or (not (seq selected)) account))
                             (submit! (cond-> {:mode "github" :repository (str/trim (.get form "repository"))}
                                        account (assoc :credential (:id account) :credential-version selected)
                                        (= "keep" (.get form "after")) (assoc :keep true)
                                        (seq branch) (assoc :branch branch))))))}
    (el/p {} "Keep the branch connected to preview updates manually. Nothing is pushed to GitHub.")
    (when credentials
      (if (seq credentials)
        (el/label {} "GitHub access"
          (el/select {:name "account"}
            (el/option {:value ""} "Public · no credentials")
            (mapv (fn [{:keys [revision name]}]
                    (el/option {:key revision :value revision} (str "Personal · " name))) credentials)))
        (el/p {} "For private repositories, add a GitHub connection in Personal settings.")))
    (el/label {} "GitHub repository URL"
      (el/input {:name "repository" :type "url" :placeholder "https://github.com/owner/project"
                 :ref (fn [^js node] (when (and node url) (set! (.-defaultValue node) url)))
                 :required true :maxlength 200 :autocomplete "off"}))
    (el/label {} "Branch (optional)"
      (el/input {:name "branch" :placeholder "Default branch" :maxlength 501
                 :ref (fn [^js node] (when (and node ref (not= ref "HEAD")) (set! (.-defaultValue node) (subs ref 11))))}))
    (el/label {} "After import"
      (el/select {:name "after"}
        (el/option {:value "once"} "Import once")
        (el/option {:value "keep"} "Keep connected")))
    (el/button {:type "submit" :disabled (boolean waiting)} "Preview import")))

(defn panel [{:keys [git git-editor waiting]} dispatch! pane {:keys [id room generation]}]
  (when git
    (let [{:keys [url ref status direction changes review detail reason tip old push? github? keep connection last-tip account]} git
          submit! (fn [fields]
                    (dispatch! [:act (cond-> (assoc fields :op :git-sync :memory id :generation generation)
                                       room (assoc :room room)
                                       review (assoc :review review)) pane]))
          button (fn [label mode]
                   (el/button {:class "thread-action" :disabled (boolean waiting)
                               :on-click #(submit! {:mode mode})} label))
          push (= direction :push)
          edit! #(dispatch! [:editor pane (merge git-editor %)])]
      (el/div {:class "git-sync"}
        (el/h3 {} (cond connection "Connected to GitHub" github? "Import from GitHub" :else "Git synchronization"))
        (when url
          (el/p {} (str url " · " (if (= ref "HEAD") "Default branch" (subs ref 11)))))
        (when account (el/p {} (str "Personal connection · " account)))
        (when last-tip
          (el/p {} (str "Read-only · Last imported " (subs last-tip 0 10) " · Check for updates manually.")))
        (case status
          :working (el/p {:role "status"} "Checking repository…")
          :review
          (el/div {}
            (el/p {} (str (cond push "Push to Git" github? "Import into Memory" :else "Pull into Memory") " · " (subs tip 0 10)
                          " · " (count changes) " changed files"))
            (el/p {} (if push
                       "This publishes the full reachable history, including older versions and deleted files."
                       "Everyone who can read this Memory will be able to read the imported history, including deleted files."))
            (when (and push (= old (apply str (repeat 40 "0"))))
              (el/p {} "This will create the remote branch."))
            (when keep
              (el/p {} "This saves the branch for later pulls. Each update needs your approval."))
            (when (and (or github? connection) (some #(= "simmis-checks.edn" (:path %)) changes))
              (el/p {:role "alert"} "Review simmis-checks.edn before importing. It sets the checks for future proposals."))
            (el/div {:class "git-files"}
              (mapv (fn [{:keys [path change size]}]
                      (el/button {:key path :class "thread-action"
                                  :aria-pressed (str (= path (:git-path git-editor)))
                                  :on-click #(edit! {:git-path path :git-mode nil})}
                        (str (case change :modified "± " :removed "− " "+ ") path
                             (when size (str " · " size " bytes"))))) changes))
            (when-let [path (:git-path git-editor)]
              (when (some #(= path (:path %)) changes)
                (cond
                  (:loading? git) (el/p {} "Loading comparison…")
                  detail
                  (comparison/view detail {:mode (:git-mode git-editor) :choose! #(edit! {:git-mode %})})
                  :else (el/p {} "Binary change · source preview unavailable."))))
            (el/div {:class "patch-controls"}
              (button "Discard preview" "discard")
              (button (cond push "Publish history to Git"
                            keep "Import and keep connected"
                            connection "Apply pull"
                            :else "Import Git history") "apply")))
          (el/div {}
            (when-not (= :idle status)
              (el/p {:role "status"}
                (case status
                  :disconnected "Personal access is unavailable. Disconnect to remove this link and keep the imported history."
                  :current "Already up to date in this direction."
                  :adopted "Imported into Memory."
                  :pushed "Published to Git."
                  :rejected "The remote rejected the update."
                  :unconfirmed "No confirmation from Git. Preview again to check the branch before retrying."
                  (if (and (or github? connection) (= reason :unavailable))
                    (if account "Check the GitHub connection, repository permissions and branch."
                      "Could not read this public repository. Check the URL and branch.")
                    (failure reason)))))
            (if github?
              (if (= :adopted status)
                (el/p {} "To work on this project in a room, open Room settings and choose Attach Memory.")
                (github-form submit! waiting git))
              (el/div {:class "patch-controls"}
                (when-not (= :disconnected status) (button "Preview pull" "pull"))
                (when connection
                  (el/button {:class "thread-action" :disabled (boolean waiting)
                              :on-click #(when (js/confirm "Disconnect from GitHub? Files and history will stay in this Memory.")
                                           (submit! {:mode "disconnect" :connection connection}))}
                    "Disconnect"))
                (when push? (button "Preview push" "push"))))))))))
