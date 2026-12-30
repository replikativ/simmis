(ns is.simm.desktop.ui.command-status
  "Shared command feedback for the active room and settings panes."
  (:require [org.replikativ.spindel.dom.elements :as el]))

(defn issue-label [issue]
  (case issue
    :file-exists "File already exists. Attach the saved revision or choose another name."
    :invalid-file "Check the file name and contents."
    :file-limit "Files can be up to 2 GiB, Word and Excel 4 MiB, and text you edit here 256 KiB."
    :space "The disk of the server is nearly full. An admin has to make room first."
    :attributes "The .gitattributes of this Memory is not text that can be extended, so a large file cannot be added."
    :erased "This file was erased for good, so it cannot be saved again."
    :attachment-limit "File saved. Shorten the message before attaching it."
    :last-admin "There has to be at least one admin."
    :joined "This person has already joined. Only they can change their password."
    :not-joined "This person has not joined yet. They need to set a password first."
    :room-limit "You already own as many rooms as one person can."
    :silent "Nothing was said in this file, or it could not be understood."
    :no-credit "No credit left this month, or your other agents are holding it. Ask an admin for a higher allowance."
    :room-spent "This room has used its monthly limit for agents. Its owner can raise it in Room settings."
    :invalid-account "Account names start with Assets, Liabilities, Equity, Income or Expenses, such as Expenses:Travel."
    :invalid-amount "Check the amounts. They need a value other than zero and no more decimals than the currency has."
    :invalid-currency "Use a three-letter currency code such as USD."
    :invalid-date "A reversal cannot be dated before its entry."
    :unbalanced "The amounts have to add up to zero."
    :reversed "This entry is already reversed."
    :name-taken "That name is already taken, or it would change what a link in another note points to."
    :managed "Business records, collections and types have fixed names. They can't be moved, and records can't be deleted here."
    :referenced "Other pages depend on this one through their properties. Change those pages first."
    :links "A link in one of these notes has a form that can't be updated. Change it to a plain link first."
    :unchanged "The file already has this content."
    :changed-since "Some of these files were changed since. Restore them one by one from their history."
    :answering "An assistant is still working on this message. Stop it or wait for its answer first."
    :hidden "This Memory has hidden files, which Git would pass on. Show them again first."
    :private "Private rooms and their Memories cannot be shared."
    :owner "The owner cannot leave. Make someone else the owner first."
    :no-access "Only someone who can already read this can take it over."
    :stale "This changed meanwhile. Look at the latest version first."
    :decided "Someone has already decided this."
    :draft "This is still a draft. Propose it first."
    :steps "An action in it does not fit the Memory any more. The page of the proposal says which."
    :drafted "This draft already changes the same lines. Open the draft to change them there."
    :busy "An assistant or a program is still running here. Try again when it has finished."
    (str "Action refused · " (name issue))))

(defn indicator [{:keys [label description target section]} dispatch!]
  (when label
    (el/button {:class "operation-attention" :title description
                :on-click #(do (dispatch! [:layout :open target])
                               (dispatch! [:editor target {:jump [section (random-uuid)]}]))}
      label)))

(defn view [{:keys [waiting working? recovered issue problem upload undo]} dispatch!]
  (when (or (and waiting (not working?)) recovered issue upload undo)
    (el/div {:class "command-status"}
      (when upload (el/span {:role "status"} (str "Uploading · " upload)))
      (when (and undo (not waiting))
        (el/span {:role "status" :class "undo-change"}
          (el/span {} (:label undo))
          (when (:command undo)
            (el/button {:class "btn desk-action" :on-click #(dispatch! [:arrange (:command undo)])} "Undo"))
          (el/button {:aria-label "Dismiss" :on-click #(dispatch! [:forget-undo])} "×")))
      (when (and waiting (not working?))
        (el/button {:class "btn desk-action" :on-click #(dispatch! [:act :retry])}
          (if (#{:recover :receipt :file-receipt} (:op waiting))
            "Check interrupted command"
            (str "Retry " (name (:op waiting))))))
      (when recovered
        (el/p {:role "status"} (if (= :recorded recovered)
                                 "The interrupted command was recorded."
                                 "No receipt found. Review the latest state before submitting.")))
      (when issue
        (el/p {:role "alert"} (if waiting "Outcome unknown. Retry to check the original receipt."
                                (or problem (issue-label issue))))))))
