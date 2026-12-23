# Files, notebooks and typed records

Open a Memory in the sidebar to browse its files. Use **All files** for
creation and schemas. Markdown files are limited to 32 KiB.

Use a Memory-relative path such as `[[Research/Method|method notes]]`.
To reference a group independently of its location, use **Make block**
and preserve its identity when moving it through Simmis. The rendered
view hides paired block markers. Preserve them in external edits.
Ordinary Markdown and wiki links are portable. Obsidian won't enforce
the Simmis schema or perform a Simmis move. There is no automatic GitHub
vault sync. See [link queries and revisions](linking.md).

## Share files

Use **All files → Upload file** to save a revision in a writable Memory.
Open a file and choose **Download file** to get that exact revision.
Text files can be up to 32 KiB. Supported binary files include Excel and
Word documents, PDFs, images and ZIP archives up to 1 MiB.

Drop files onto **All files** or a folder in the listing. Hover or focus
a row to download it. Multiple uploads save one revision at a time and
stop at the first refusal. Earlier saves remain available.

Drop local files on the composer to save them in the default or selected
Memory after confirmation. Drag an existing file from the sidebar or
another pane to reference its revision in a room that shares that Memory.

In chat, use the paperclip to select an existing file or **Upload and attach**
to save a new one. Uploads are immediately visible to readers of the selected
Memory, even if you discard the draft. Chat never replaces an existing file.
Sending shares a reference to the saved revision. Opening or downloading it
requires access to the Memory.

Through MCP use `simmis_save-file` with `base64` instead of `text`, and
`simmis_files` with `download: true` for the bytes.

## Review Office files

For `.xlsx`, `.docx`, `.pptx`, `.ods`, `.odt` and `.odp` the preview shows up to 100 entries, with long text shortened.
For example, upload `Budget.xlsx` into a room's project Memory. Ask an
agent to change the numeric value in `Budget!B1` from 0.19 to 0.21. The
agent works in its fork. **Proposals** shows the old and new values and
which indexed formulas refer to changed cells. Check the changed package
parts too. Approval adopts the entire binary, including content outside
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
  (fs/write-bytes path (office/set-number (fs/read-all-bytes path)
                                         "Budget" "B1" 0.21))
  :ready-for-review)
```

### Try a scenario without saving

```clojure
(let [raw (fs/read-all-bytes "/memories/team/Budget.xlsx")]
  (office/analyze raw {:ranges ["Budget!B1:B5"]
                       :inputs {"Budget!B1" 0.21}}))
```

Only this explicit XLSX calculation starts Rechentafel. Omit `:inputs` for
the original values. Ask for up to 256 cells in 32 ranges. The result
includes direct references, dependents and the first 100 changed values.
The worker has a 256 MiB heap and a 30 second deadline. It performs no
save. Check for errors or unsupported formulas. Results can differ from
Excel, especially for volatile formulas or external references. Use
`office/set-number` to change an existing numeric input for review.

### Work with documents and slides

Open a Word file for a sandboxed rendering. In writable documents and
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

The index and file revision publish together. Unadopted changes never
appear in this query. The reader rejects incomplete indexes, more than
5,000 entries or over 1,048,576 characters of indexed names and text.
The preview and review describe indexed content. They do not assess
embedded objects or external connections.

## Edit and run a notebook

Open a Markdown file in a room's own Memory as the reviewer. Click directly
in a Clojure cell or a paragraph to edit it. Click another region to continue
in the same draft, including the prose below a cell. One editor is active at a
time. Switching regions starts a new native undo history. Save commits the
whole file. **Inline** reveals Markdown syntax on the active line.

Click a resolved wiki link to open its target. Use Back to return to your
draft. Inside the active editor, Alt-click the link to place the caret or
use the arrow keys to edit its spelling. **Markdown** also lets you edit
links in the full source.

In space-indented bullet lists use Tab and Shift+Tab to move an item
with its children, Enter to continue and ordinary undo to reverse an edit.
On a blank or plain line Tab indents and Shift+Tab removes indentation.
Press Escape followed by Tab to move focus out of the editor.
**Markdown** switches to the entire draft with line numbers, including the
title and fences. **Back to note** returns to the rendered note. With
unsaved text the server parses the draft for display without committing
it. You can continue editing inline. If a block delimiter is incomplete,
correct it in source before switching back. Use **Edit file** to start directly in that mode. Type `[[` for suggestions from the first 100 paths.
Use tree search for other paths. **Save file** commits to Geschichte.
**Autosave** is opt-in for an existing file and waits for its preceding
receipt. A changed head stops autosave. Review the other version before
continuing. **Continue on latest** is available only if the saved text of
this file has stayed identical. A draft is local to its tab and session.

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
  the file. If enabled, autosave continues independently. For drafts over
  4,000 characters, save first.
* **Run cell · line …** runs the unit admitted at the saved revision.
  **Show executed code** reveals the exact input behind a result. Editing
  the input marks the earlier output as a previous result.

Saving never evaluates code. Expect a bar chart and 12. To reuse the
value, open **Document context → Personal REPL** and evaluate
`(simmis.report/table ["Queue" "Cases"] queue)`.

## Add fields to existing notes

A Memory is the scope of a project vocabulary. A type is a versioned
`Types/<key>.md` file. A property is identified by the type path and its
field key. Labels are for display. A page can carry one type and keep its
Markdown body. The type's table includes those pages and standalone
`Records/<uuid>.md` records together.

### Try it

1. Open the title of a writable Memory. Choose **New type**. Enter
   **Project** with the key `project`. The initial property is **Name**.
2. Open **+ Add property** on the type tab. Add **Due date** with key
   `due` and kind **Date**. Add **Related notes** with key `related`,
   kind **Page or record** and **Allow multiple values**. Leave the
   target type empty to accept any page in this Memory.
3. Open a Markdown note, select `Types/project.md` under **Page type**,
   supply a name and select another existing note as a related page.
   Choose **Apply properties**. The text below the properties stays intact.
4. Open the target note's **Document context** and follow the incoming
   property. Return to the type tab to filter the table by a property, open
   a related note or create a standalone record using the same fields.

### Authoring and querying

The type source is one fenced JSON object. This example defines a reusable
relationship to another Project.

```json
{"title":"Project","fields":[
  {"id":"name","label":"Name","type":"text","required":true},
  {"id":"depends-on","label":"Dependencies","type":"ref",
   "target":"Types/project.md","many":true},
  {"id":"done","label":"Complete","type":"boolean"}
]}
```

A page begins with a `simmis` fence containing a JSON object with
`schema`, `schema-revision` and `values`. The body follows its closing
fence. Standalone records use the same object in a JSON fence without a
body. Preserve the exact values and source of unrelated fields on edit.
Use JSON booleans, safe integers, ISO dates, text, enumerated choices or
exact Memory-relative file paths. A many-valued field takes an ordered
array of up to 64 distinct values. A reference can require a target type.
Only the host validates definitions, references, source edits and revisions.

Use [MCP](mcp.md) to open a type through `simmis_files` and query rows
with `property` and `equals`. Read a page with `as-type` to preview an
assignment before saving.

## Model customers and matters

Use the managed schema for records with multiple roles and stable IDs.
`Schema/managed.edn` holds the schema. Each saved record has a Markdown
file under `Entities/<uuid>.md`.

Use fictional data in a private writable Memory. Open **All files** and
expand **Schemas → Set up CRM**. Reopen the catalog through **Contacts & matters**.

1. Select **Person**, expand **Customize Person** and add the text property
   `preferred-language`. Add a derived role such as `subscriber` to see the
   same property on its form. New properties are optional.
2. Select **Customer**, click **New record**, then add **Partner**.
   Fill in the name once and set Customer status to Active. Add a wiki link
   in the notes. Save, follow the link and check the backlink.
3. Under **Contacts & matters**, choose **Customer**, filter Customer status
   by the exact value Active and save a view named Active clients. Open
   `Collections/Active clients.edn` to repeat that selection on current data.
   Saved columns are fixed at creation. Open history for a past result.
4. Create a **Matter**, search for a client by name or record ID and select
   the result. Add a Document or Deadline referencing that matter. A due
   value is text. The demo sends no reminders and makes no legal decision.

**View source** on a saved record shows the exact Markdown at that revision.
**Back to note** returns to the form view. Edit through **Edit record**.
The file starts with YAML. Its readable properties include `party.name` and
`customer.status`. The `simmis` mapping binds those names to stable type and
field IDs. A reference is a record UUID. Ordinary text that looks like a UUID
stays text.

For a manual rehearsal, create a fictional Customer with a name, email and
status. Expand **Chat preview**, select Status and save. In the room use
**Attach file**, choose the saved Markdown page under Entities and post.
**Preview record** shows the selected properties inline. **Open revision**
opens the complete record at the same revision. Change the current status
and reopen that message to compare. Field selection is presentation only.
Everyone with read access to the cited Memory can still open its full record.

## Review changes with GitHub

For a small vault, use [github-memory.py](../scripts/github-memory.py)
on the machine running the local desktop. It uses Git over HTTPS with
your normal Git credentials. It fetches the branch and its history into
a private bare repository under `$XDG_STATE_HOME/simmis/github` (default
`~/.local/state/simmis/github`). That cache includes files excluded from
the Memory. Use trusted repositories and keep the cache private.

For example, replace `owner/vault` with a test repository. Look up the
current Memory ID and generation with [simmis_rooms](mcp.md). Use the same
state directory and port as the desktop. This example uses the demo
reviewer and writes under `GitHub/Notes/` in Research studio.

```sh
./scripts/github-memory.py pull owner/vault --branch main --folder Notes \
  --room studio --memory studio --generation 2 --reviewer
```

1. Review the listed changes. Repeat the command with the printed
   `--approve` value. The first pull requires an empty folder or files
   already identical to their Git counterparts. The desktop checks write
   authority and commits the changes and indexes together. History shows
   the Git revision supplied by the connector.
2. Edit the files in Memory. Adopt any agent proposals you want to publish.
3. Change `pull` to `push`, review the outgoing changes and approve the
   exact plan. Git needs a configured author identity and write access.
   Publication creates one commit on the reviewed tip. If the branch
   advances, pull again. If the same file changed differently on both
   sides, reconcile it manually before retrying.

Only ordinary non-hidden Markdown, TXT, CSV, TSV, PDF, PNG, JPEG, GIF,
WebP and the six Office formats above participate. Other Git paths stay
in place. The connector handles up to 128 selected files per side and
128 changes per plan. Incoming base64 payloads together must fit in
1,398,104 characters. Normal file limits apply. Binary previews show
sizes and hashes. Check the actual files before approving them.

The common Git revision lives on this machine. Keep one dedicated folder
per branch. Simmis does not mirror the Git history, rewrite vault links,
run a background sync or give a room agent permission to push.
