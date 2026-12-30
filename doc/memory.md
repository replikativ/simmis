# Files, notebooks and typed records

Open a Memory in the sidebar to browse its files. Use **All files** for
creation and schemas.

Use a Memory-relative path such as `[[Research/Method|method notes]]`.
To link to a part of a page wherever it is, open **Block actions** beside
it and choose **Make block**. This works for a paragraph, a section, a list and,
under **Part of the list**, for a single item. **Copy block reference** then gives
the link, and **Move block** takes the part to another page, with the links to it.
A paragraph or list item gets ` ^` and an identity at its end, as in Obsidian.
Anything else gets two comments around it. Notes do not show them. Keep them when
you edit the file elsewhere.
Ordinary Markdown and wiki links are portable. Obsidian won't enforce
the Simmis schema or perform a Simmis move. See [link queries and revisions](linking.md) and [Git synchronization](#git-synchronization).

## Git synchronization

To work on a Memory with Git on your own computer, [clone it](git.md). This
section is about exchanging a Memory with a repository elsewhere.

For a [GitHub import](git.md#import-a-repository), the owner
of an empty Memory without a configured remote can preview a repository at
`https://github.com/owner/project`. The server contacts GitHub only when the
owner requests a preview or approves it. Public access sends no credentials.
Both public and personal connections are read-only. The same review limits as for a configured remote apply.

With MCP, use `simmis_git-sync` with mode `github`, the URL in `repository` and an
optional `branch`. The default is a one-time import. To **Keep connected**, set
`keep` to true when requesting the preview. Only approval saves the URL, resolved
branch and imported commit in the Memory. Use mode `pull` for subsequent previews
and the review flow below for each approval. There is no background polling.

For a connected Memory, `simmis_git-status` returns the last approved Git commit
in `last-tip`. To disconnect, pass the current `connection` value to mode
`disconnect`. Each approved pull changes this value. Disconnecting forgets the
connection and any pending preview, keeping the files and history. If the host
has since configured a remote for this Memory, it becomes available then.

### Personal GitHub connections

The operator enables this by setting `SIMMIS_CREDENTIAL_KEY_FILE` to a file
containing exactly 32 random bytes. Provision it once, readable only by the
server account. Keep it separate from the profile, source tree, room mounts
and database backups. Back it up securely and use the same key after restarts.
A missing setting hides personal connections. A malformed file stops startup.
Losing the key means users must replace their tokens.

Only use this on a host you trust. The server can decrypt tokens. The
organization database keeps them encrypted with AES-GCM, bound to the
organization, person, account epoch, connection and revision. Each replacement
invalidates previous reviews. A saved branch can use the replacement on the
next preview. A transfer ends the previous owner's access through that Memory,
even if ownership later returns. Removing the connection or suspending the
person disables every linked pull. **Disconnect** removes a broken link.
These actions leave imported history available to Memory readers. Revoke the
token at GitHub as well to end its use outside Simmis. Historical database
copies can retain encrypted records.

Use Personal settings to add, replace or remove a token. Never paste one into
chat, a repository URL or an MCP request. An MCP client acts as its person
and can use that person's connections. To select one for mode `github`, read
`credentials` from `simmis_git-status` on the empty Memory. Pass its `id` as
`credential` and `revision` as `credential-version` in the preview request.
Approval with `keep` saves a reference for this Memory and branch. Agents in
a room can read imported files under the usual rules. They cannot use the
owner's GitHub connection.

### Configure an upstream

Use **Memory settings** on the original Memory. Its owner can
exchange one branch with a GitHub repository or another compatible Git
server over HTTPS. For an existing Obsidian vault, create an empty standalone
Memory and pull first. A room seeded with its own files already has a history.
Use an empty remote branch for its first push. Unrelated histories and merge
conflicts need to be reconciled outside Simmis.

1. Give the server operator the Memory ID displayed in settings.
2. Choose **Preview pull** or **Preview push**. Select a file to compare text.
   Binary changes show paths and sizes. The list compares the final trees.
   **All reachable history travels with the branch**, including deleted files
   and intermediate revisions. Only connect repositories whose history can
   be shared with everyone at the destination.
3. Discard the preview, adopt the incoming history, or publish to Git.
   If the Memory or remote tip changes, preview again. Pushes must fast-forward
   the remote branch. If Git does not confirm a push, check the branch with
   another preview before retrying.

The server reads a local EDN file named by `SIMMIS_GIT_REMOTES` at startup.
Keys are Memory IDs. Replace the example ID with the one from settings.

```clojure
{"3454dc9e-ab69-5e28-b78c-8d212d4d3d83"
 {:url "https://github.com/example/notes.git"
  :branch "main"
  :authorization-env "SIMMIS_GIT_AUTH_NOTES"
  :push? false}}
```

For a public repository omit `:authorization-env`. For private access, set
the named server environment variable to the complete HTTP Authorization
value supported by the host. Keep credentials out of the URL, Memory and
configuration file. Push requires explicit `:push? true` and write access
at the host. A writable attachment alone cannot configure or run sync, and the Memory of a
private assistants room cannot be connected.

Opening settings makes no Git requests. Reviews are temporary and disappear
on server restart. An adopted pull persists the history, wiki links, search
index and receipt together. The same flow is available via `simmis_git-sync`
and `simmis_git-status`. Use mode `pull` or `push` for a preview, then send
its `review` token with `apply` or `discard` and a fresh command ID.

A sync review covers at most 500 changed files and 2 MiB of changed text
including both versions. Pull stages a temporary file database and streams
the selected history. It allows up to 20,000 objects, a 512 MiB pack by
default (see [Git limits](git.md)), and five minutes for the fetch. A
configured push from Simmis to a remote still uses a bounded in-memory
request and accepts a pack of at most 16 MiB and 20,000 objects.
An unchanged connected GitHub branch needs only a check
of its commit ID. Otherwise pull fetches the selected history on preview and
approval. The normal file limits below apply to incoming files. Pull rejects
symlinks, submodules and changes to managed records, types and schemas.
Check vault attachments and plugin files against these limits before import.

## Share files

Use **All files → Upload file** to save a revision in a writable Memory.
Open a file and choose **Download file** to get that exact revision.
A Memory accepts any kind of file, including source code. A file can be up to
2 GiB, Office documents up to 4 MiB. Text of up to 256 KiB in UTF-8 can be
shown, edited, compared and searched. Text in UTF-16 or Windows-1252, as
older Windows programs write it, is only shown. Everything else is kept as it is, to
download. PDFs, pictures, video and sound open in the browser, as
far as it knows their format. A note shows a picture of its Memory with
`![caption](picture.png)` or `![[picture.png]]`. Pictures from the web are not
loaded. File names cannot contain
`\` or `:`.

Files over 16 MiB are [kept beside the history](#large-files).

**New file** starts a note, text or code file, a Word document or an Excel
workbook. An Office file is saved at once under a plain name that you can change.

Drop files or whole folders onto **All files** or a folder in the listing.
Subfolders are kept and hidden files left out. Multiple uploads save one
revision at a time. Refused files are skipped and listed at the end.

Hover a file or folder to rename, move or delete it, or drag it to another
folder. Each change is one revision and offers **Undo**. Links to a file
that moved are updated. To bring back an earlier version or a deleted file,
open it from **Revision history** and choose **Restore this version**. Deleting
removes a file from the current listing, not from the history. Business
records, collections and types keep their names, and what other pages
depend on through their properties can't be moved or deleted alone.

The owner of a Memory, or of the room it belongs to, can also **Delete and
hide** files. Nobody can open any of their versions then, under this name or an
earlier one: not from the history, a comparison, a proposal, search or a link,
and not through an assistant. Files with the same content elsewhere stay and are
named. A new file may have the same name. **Hidden files** above the listing
says who hid what, and **Show again** takes it back. Hiding a folder includes the
files it had earlier.

Hiding does not erase. The server, its backups, existing Git clones and text
that people or assistants quoted still have the content, so it does not answer
a request to erase personal data. A Git clone contains every version, so clones,
fetches, Git LFS transfers, the exchange with a Git remote and assistants' Git
commands are refused while a Memory has hidden files. Pushing a proposal
without a Git LFS transfer still works. An assistant
that is already at work keeps the files it began with until it ends.

Select several files or folders with Ctrl or Cmd, or a range of files with
Shift, to move, download or delete them together. Escape clears the
selection and Delete deletes it.

Drag files or folders from one Memory's listing to another's, side by side,
to copy them there. The originals stay.

Hover or focus a row to download it. In Chrome, Edge and other Chromium
browsers on Windows and macOS you can also drag a file out to your desktop
or a folder.

Drop local files on the composer to save them in the default or selected
Memory after confirmation. Drag an existing file from the sidebar or
another pane to reference its revision in a room that shares that Memory.

Paste a screenshot into a message to save it under `Pictures/` in the Memory of
the room and attach it. It is saved at once, before you send. Attached pictures
show in the chat, also with `![[path]]`. An assistant can look at them if its
model can: it asks the same model, which is charged to the room.

In chat, use the paperclip to select an existing file or **Upload and attach**
to save a new one. Uploads are immediately visible to readers of the selected
Memory, even if you discard the draft. Chat never replaces an existing file.
Sending shares a reference to the saved revision. Opening or downloading it
requires access to the Memory.

Through MCP use `simmis_save-file` with `base64` instead of `text`, and
`simmis_files` with `download: true` for the bytes.

### Large files

A file that is uploaded with more than 16 MiB is kept beside the history. The
Memory has a pointer to it in the form of [Git LFS](https://git-lfs.com), and
`.gitattributes` says so to Git. Such a file is listed, opened, moved, copied,
hidden and restored like any other. The browser sends it from the disk piece by
piece, and shows how far it is. If others save something else in the meantime, a
new file goes on top of that. The server keeps 2 GiB of its disk free.

Video and sound play from the server in parts, so that one can start at once and
jump ahead. Every part is checked: whoever can no longer read the Memory gets no
more of it. Programs and agents see the size and get no content, and a large file
is not searched, compared or turned into text.

The files are in `memory-<id>-lfs`, next to the store of the Memory. A backup needs
both. Removing a file from the Memory leaves it there for the earlier versions. A
clone gets it only with Git LFS installed. [Synchronization with another
repository](#git-synchronization) carries only the pointers.

### Erase a large file for good

Whoever owns the Memory, or the room that it came with, can open a large file and
choose **Erase for good**. An admin then sees the request under **People**, with who
asks, the name and size of the file and the name of the Memory, and decides. The
admin cannot open the file. Until then the request can be withdrawn.

Approving removes the bytes from the server, for every version and for other files of
the Memory with the same content. The history stays as it is: the file is still
listed, and says when it was erased. The same file cannot be uploaded there again. If the
server stops in the middle, it finishes when it starts again. Backups, clones, downloads and
what people or assistants wrote about the file are not reached.

Smaller files are part of the history and can only be [hidden](#share-files) for now.

## Edit workbooks

Open an `.xlsx` file to see it as a grid, or choose **New file** and
**Excel workbook** in the file listing. In a writable Memory type into a cell, or start with `=` for a
formula and click cells to refer to them. Everything recalculates as you type,
in your browser. Copy and paste works with Excel in both directions, and the
corner of the selection fills down or to the right.

The toolbar has fonts, colours, borders, alignment, merged cells and number
formats. **Cells** and the menu on the row and column headings insert, delete,
hide and size rows and columns, and formulas follow. **Data** sorts, filters
and freezes. The chart button draws columns, bars, lines or a pie from the
selection. Ctrl+F finds and replaces. The menu on a sheet's tab renames, moves
and deletes it.

**Save** publishes a revision, until then the changes stay in this window. If
the Memory advanced meanwhile, **Continue on latest** applies your changes to
the newer revision and counts the cells that changed in both.

Saving writes only what changed, and the results that depend on it, into the
original file. The rest stays as it was. Notes, links, choice lists,
conditional formatting and pictures are shown but cannot be edited. Pivot
tables stay in the file and are not shown. Workbooks with macros (`.xlsm`) open like others. **Macros** above the
cells shows their code, and a proposal shows what changes in it. Simmis never runs them, and they stay in the file when you edit cells. A formula shows one
value and does not spill. When a result differs from the one Excel stored, the
grid says so.

### Ask what if

The curve button opens **What if?** next to the cells. Select a number you
typed, add it as uncertain and enter its lowest and highest value. Select a
result and watch it. **Run** calculates the workbook 5,000 times in your
browser and shows how the result spreads, how often it falls below zero and
which uncertain numbers it depends on most.

Each run draws one value per uncertain cell for the whole plan, most often
near the value in the plan and independent of the other cells. The outcome is
only as good as the ranges. They are kept in an ordinary sheet named
`Simulation`, so they are saved, reviewed and opened in Excel with the rest.
**Keep in the sheet** writes the spread there too.

Agents use `office/simulate`, which leaves the file alone, and
`office/with-simulation`, which returns it with that sheet.

### Edit from an agent

Agents make the same changes with `simmis.office/edit`, which takes the
commands the editor uses. The editor is a separate script, `sheet.js`, loaded
when the first workbook opens.

### Read scripts and macros from Windows

An agent can read them and write the same in Clojure, which runs in its sandbox:

```clojure
(office/macros (fs/read-all-bytes "/memories/team/Orders.xlsm"))
;; [{:name "Module1" :text "Sub Report() …"}], also of .docm, .pptm, .xls, .doc and .ppt
(office/text (fs/read-all-bytes "/memories/team/report.vbs"))
;; {:text "…" :encoding "UTF-16"}, or nil if this looks like no text
```

Files in UTF-8 are read as usual, with `slurp`. Windows-1252 is a guess, since such files do not say what they are in.

## Review Office files

For `.docx`, `.pptx`, `.ods`, `.odt` and `.odp` the preview shows up to 100 entries, with long text shortened.
For example, upload `Budget.xlsx` into a room's project Memory. Ask an
agent to change the numeric value in `Budget!B1` from 0.19 to 0.21. The
agent works in its fork. **Proposals** shows the old and new values and
which indexed formulas refer to changed cells. Check the changed package
parts too. Accepting takes the entire binary, including content outside
the semantic comparison. Review files from trusted sources only.

In the agent REPL, query the published snapshot and write to the mounted
file in the Run. Replace the example Memory ID with the attached ID.

```clojure
(require '[simmis.memory :as mem] '[datahike.api :as d]
         '[babashka.fs :as fs] '[simmis.office :as office])

(let [db (:db (mem/open "team"))]
  (d/q '[:find ?name ?value ?dependent
         :where [?file :code.file/path "Budget.xlsx"]
                [?file :code.file/forms ?cell]
                [?cell :code.form/name ?name]
                [?cell :code.form/text ?value]
                [?cell :code.form/defines ?key]
                [?file :code.file/forms ?other]
                [?other :code.form/uses ?key]
                [?other :code.form/name ?dependent]] db))

(let [path "/memories/team/Budget.xlsx"]
  (fs/write-bytes path (office/edit (fs/read-all-bytes path)
                                   [{:sheet "Budget" :cell "B1" :number 0.21}]))
  :ready-for-review)
```

An edit names a sheet, a cell and one of `:number`, `:text`, `:logical`,
`:formula "=B1*2"` or `:clear true`, and optionally `:format "0.0%"`.
`{:sheet "Plan" :add true}` adds a sheet. `(office/create ["Budget"])` starts a
new workbook and `office/grid` describes one with its cells and formats.
Through MCP pass `edits` to `simmis_save-file`.

### Try a scenario without saving

```clojure
(let [wb (office/workbook (fs/read-all-bytes "/memories/team/Budget.xlsx"))]
  (for [rate [0.19 0.21 0.23]]
    (office/analyze wb {:ranges ["Budget!B5"]
                        :inputs {"Budget!B1" rate}})))
```

`office/workbook` loads an immutable XLSX snapshot. SCI forks share the
snapshot. Each scenario recalculates independently in the room JVM and
leaves the file unchanged. Reopen after a file edit. For a single query,
pass the XLSX bytes directly to `office/analyze`. Omit `:inputs` to read
the original values. Use `office/edit` to change the file.

Ask for up to 256 cells in 32 ranges and vary up to 64 numeric inputs.
The report includes direct references, dependents and the first 100
changed values. Check for errors and unsupported formulas. Volatile
formulas and external references can differ from Excel. Only calculate
trusted workbooks. File and result limits do not bound formula execution
time or the memory used by recalculation.

### Work with documents and slides

Open a writable DOCX and choose **Edit document**. Click the page to type,
format a selection or undo an edit. **Save revision** publishes to Memory
using the revision you opened. Drafts stay in this window until saved.
If another writer advanced Memory, **Download draft** before closing and
reconcile with the latest version. The previous revision remains in history.

In a Word proposal, **Compare pages** loads the original and submitted
layouts on demand. Neither preview changes the proposal. Check the
semantic comparison and the actual file before approving it. The editor
uses EigenPal core with local font fallbacks. Pagination can differ from
Word. Existing revisions can be preserved but there is no Track Changes
UI. Avoid editing signed originals. Check complex fields, numbering and
annotations in Word before relying on the result.

For a targeted change in writable documents and
presentations, **Corrections** lets you select and replace individual text
runs. The list covers up to 300 short runs and 32 KiB of text. Text that
spans styles can occupy several runs.

```clojure
(let [path "/memories/team/Brief.docx"
      raw (fs/read-all-bytes path)
      run (first (filter #(= "Old plan" (:text %)) (office/runs raw)))
      edited (office/correct raw run "Revised plan")]
  (fs/write-bytes path edited)
  (office/inspect path edited 0))
```

Use `office/inspect` on all six formats. It lists parts and returns up to
100 indexed entries starting at the given offset. `office/replace-text`
requires one exact match. For structural edits, `(office/xml raw part)`
reads an XML part as a tree with `:tag`, `:attrs` and `:content`.
`(office/with-xml raw part tree)` returns updated bytes. Untouched parts
keep their original contents. Edited XML can lose comments and processing
instructions. For ODS numeric cells, update typed values and display text
together. Inspect and reopen the result before submitting it.

The index and file revision publish together. Changes that nobody accepted never
appear in this query. The reader rejects incomplete indexes, more than
5,000 entries or over 1,048,576 characters of indexed names and text.
The preview and review describe indexed content. They do not assess
embedded objects or external connections.

## Edit and run a notebook

Open a Markdown file in the own Memory of a room you own. Click directly
in a Clojure cell or a paragraph to edit it. Click another region to continue
with the same text, including the prose below a cell. One editor is active at a
time. Switching regions starts a new native undo history. The line above the
note says whether everything is saved. Ctrl+S or **Save** commits the whole
file and leaves you where you were. **Discard changes** returns to the saved
text. Markdown syntax shows on the active line.

Click a resolved wiki link to open its target. Use Back to return to your
text. Inside the active editor, Alt-click the link to place the caret or
use the arrow keys to edit its spelling. **Markdown** also lets you edit
links in the full source.

In space-indented bullet lists use Tab and Shift+Tab to move an item
with its children, Enter to continue and ordinary undo to reverse an edit.
On a blank or plain line Tab indents and Shift+Tab removes indentation.
Press Escape followed by Tab to move focus out of the editor.
**Markdown** switches to the entire file with line numbers, including the
title and fences. **Back to note** returns to the rendered note. With
unsaved text the server parses it for display without committing
it. You can continue editing inline. If a block delimiter is incomplete,
correct it in source before switching back. Type `[[` for suggestions from the first 100 paths.
Use tree search for other paths.

If the note changes elsewhere, it updates in place unless you have unsaved
text. Then your text stays, and you choose **Load the new version** or
**Keep mine**, which replaces the other version when you save. Unsaved text is
local to its tab and session.

For a synthetic example, save the following as `Reports/Intake.md`.

~~~~markdown
# Review queue

These are fabricated counts for a staffing exercise.

```clojure
(def queue [["Ready for review" 7] ["Missing contact" 3] ["No summary" 2]])
(simmis.report/bars ["Queue" "Cases"] queue)
(reduce + (map second queue))
```
~~~~

Click directly in an ordinary Clojure cell. Press Ctrl+Enter (Cmd+Enter on
macOS) or click **Run cell** to evaluate it without closing the editor. Empty
or nested fences can open the whole file for editing instead.

* **Run cell · private draft** sends the displayed code to the personal room
  REPL. Its private execution receipt retains the code. Running does not save
  the file. For text over 32,768 characters, save first.
* **Run cell · line …** runs the unit admitted at the saved revision.
  **Show executed code** reveals the exact input behind a result. Editing
  the input marks the earlier output as a previous result.

A Clojure file, and any other text file that is not Markdown, is one editor
that is always open. Ctrl+Enter or **Run** evaluates what it shows, saved or
not. With a selection Ctrl+Enter evaluates only that. Ctrl+S saves. The result
stays at the bottom of the file. If the file changes elsewhere meanwhile,
the same choice appears.

Saving never evaluates code. Expect a bar chart and 12. To reuse the
value, open **Document context → Personal REPL** and evaluate
`(simmis.report/table ["Queue" "Cases"] queue)`.

To show several readings together, evaluate this in the same personal REPL.

```clojure
(simmis.ui/show
  [[:card "Review" [["Cases" (str (reduce + (map second queue)))]]]
   [:table ["Queue" "Cases"] queue]])
```

The [same report components](presentation.md) work in a simulation. A saved
notebook result stays private. A report returned by a model is visible to
everyone watching that simulation.

## Give pages types

A type says what a page is about, and which properties it has. Open any
Markdown page and choose **Add a type**. Pick a type, or make one under
**New type** and add its properties under **Customize**. A page can have
several types, and a type can build on others. The page keeps its name, its
text and whatever else its header says.

The header of the page holds the types and values, so they can also be edited
as text, by an agent, or in a clone of the Memory. However a page is changed,
Simmis checks its header against the types and refuses what does not fit. A
page that others refer to can be renamed and moved, but not deleted, and it
keeps the type they need. **Edit properties** without any type makes it a plain
page again.

**All files → Types** lists pages by type. Types and their properties are in
`Schema/managed.edn`.

A property holds text, a whole or decimal number, a date, yes or no, a choice,
a link to a page of some type, or any file of the Memory, such as a scanned
receipt. The file has to exist. While a page names it, it cannot be deleted,
and if it moves, the page follows.

## Actions

An action is something people can do with typed pages, such as lending a tool. It
is a file whose name ends in `.action.clj`, for example `Actions/lend.action.clj`:

```clojure
(def action
  {:title  "Lend a tool"
   :button "Lend"
   :on     :tool                       ; offered on every page with this type
   :inputs [[:tool :tool] [:to :member] [:until :date]]
   :says   "Lend {tool} to {to} until {until}"
   :said   "Lent {tool} to {to} until {until}"})

(defn problem [{:keys [today rows]} {:keys [tool until]}]
  (cond (some (complement :returned) (rows :loan {:tool tool})) "It is already on loan."
        (neg? (compare until today)) "The return date has passed."))

(defn changes [{:keys [today]} {:keys [tool to until]}]
  [[:create :loan {:tool tool :to to :from today :until until}]])
```

Everybody who can edit the Memory finds a button **Lend** on the page of each tool.
The page itself is already filled in. When it is done, Simmis shows the sentence with
**Undo**. The history of the Memory keeps the sentence, the action and its inputs.
Undo refuses if somebody changed the same files since.

| Part | Meaning |
|---|---|
| `:on` | A type, or a list of types |
| `:inputs` | Names with a type, a kind (`:text :integer :decimal :date :boolean :file`) or a list of choices. Add `:optional` if it can be left out. |
| `problem` | Optional. Returns why it cannot be done, or `nil`. |
| `changes` | Returns `[:create type properties]` and `[:set page properties]`. `nil` empties a property. |

Both functions get what they may read: `today`, `(row page)` and `(rows type)` or
`(rows type {property value})`. Properties have their short names. If two types of a
page use the same one, write `:customer/status`.

The functions only compute. They reach no files, network or chance, and have one
second. Simmis checks what they return against the types and saves all of it or
nothing. If an action does not work, its file says why.

### Actions in chat

Write "@mira Ana takes the drill until the 5th" in a room that has this Memory. The
agent looks for a fitting action, fills in its inputs and asks for it. Nothing has
happened yet. Under its answer the room sees the sentence and the buttons:

- **Lend** does it, and the card then says who did it and offers **Undo**. This needs
  the right to edit the Memory.
- **Not now** declines it.
- **Don't ask again…** does it and allows this action in this room from now on. Only
  the owner of the room sees it. Agents there then do it for everybody who may ask
  them. The history names the agent as the author.

The sentence comes from the action, not from the agent. If the result would be
different when you press the button, nothing happens and the card shows the new sentence.

You are asked again when the file of the action changes, or when the room gets another
owner. To end it earlier, open the settings of the room and select **Ask again** under
**Done without asking**.

A program that you connect over [MCP](mcp.md) acts for you and runs actions directly,
with `simmis_run-action`. [examples/actions](../examples/actions) has lending and returning.

## Model customers and matters

A record is a page that is nothing but typed. Its file is
`Entities/<uuid>.md`, so it needs no name of its own.

Use fictional data in a private writable Memory. Open **All files** and
expand **Schemas → Set up CRM**. Reopen the catalog through **Types**.

1. Select **Person**, expand **Customize Person** and add the text property
   "Preferred language". Add a type such as "Subscriber" that builds on it to
   see the same property on its form. New properties are optional. A property
   holds text, a whole or decimal number, a date, yes or no, one of several
   choices or a link to another page. Enter the name of a choice property again
   to add choices to it.
2. Select **Customer**, click **New record**, then add **Partner**.
   Fill in the name once and set Customer status to Active. Add a wiki link
   in the notes. Save, follow the link and check the backlink.
3. Under **Types**, choose **Customer**, filter Customer status
   by the exact value Active and save a view named Active clients. Open
   `Collections/Active clients.edn` to repeat that selection on current data.
   Saved columns are fixed at creation. Open history for a past result.
4. Create a **Matter**, search for a client by name or record ID and select
   the result. Add a Document or Deadline referencing that matter. The demo
   sends no reminders and makes no legal decision.

**View source** on a saved record shows the exact Markdown at that revision.
**Back to note** returns to the form view. Edit through **Edit record**.
The file starts with YAML. Its readable properties include `party.name` and
`customer.status`. Decimals are quoted there, as in `"12.50"`, so that no
digit is lost. The `simmis` mapping binds those names to stable type and
field IDs. A reference is a record UUID. Ordinary text that looks like a UUID
stays text.

For a manual rehearsal, create a fictional Customer with a name, email and
status. Expand **Chat preview**, select Status and save. In the room use
**Attach file**, choose the saved Markdown page under Entities and post.
**Preview record** shows the selected properties inline. **Open revision**
opens the complete record at the same revision. Change the current status
and reopen that message to compare. Field selection is presentation only.
Everyone with read access to the cited Memory can still open its full record.
