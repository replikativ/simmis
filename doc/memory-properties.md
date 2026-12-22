# Typed wiki pages in the resident desktop

A Memory is the scope of a project vocabulary. A type is a versioned
`Types/<key>.md` file. A property is identified by the type path and its
field key. Labels are for display. A page can carry one type and keep its
Markdown body. The type's table includes those pages and standalone
`Records/<uuid>.md` records together.

## Try it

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

## Authoring and querying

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

For Clojure use `is.simm.desktop.operations/invoke!` with `:files` or
`:save-file`. The same operations are available as [MCP tools](desktop-port.md#collaboration-operations).
Supply the Memory and generation, plus room for an attachment, on every call.

* Read a note with `as-type` set to the type path to preview the fields
  before writing. Read `document.form` for the schema revision and body.
* Read the type path to get `document.table.rows`. Supply `property` and
  `equals` together for exact matching. Use strings such as `"false"` and
  `"0"` for the comparison. Cells contain vectors even for single values.
  Pass `document.table.next` as `after-path` for the next page. Pin
  `revision` for consistent pagination across concurrent writes.
* Read a target path to get `document.incoming`. A link stays inside its
  admitted Memory. Opening a reference repeats authorization.
* Save through the usual command with the observed head as `basis`.
  Adding optional fields preserves editability. Incompatible changes keep
  older values readable under their pinned definition and block implicit
  migration. A record cannot silently lose or switch its type.

## Storage and limits

The Geschichte commit, command receipt and immutable Datahike property
facts publish together. Facts carry the source path, content identifier,
type, field, position and typed scalar. The selected revision's tree
determines which facts participate. A field contract guards against reading
a stored value under a changed definition. Project data cannot install
arbitrary Datahike attributes or run code. Paths remain the reference
identity, so a future rename operation needs an explicit link policy.

Results are limited to 100 table rows or incoming references. The host
still materializes the tree and queries candidates before pagination.
The index covers content saved by this writer. Existing older records need
a save to enter it. General joins, block properties, multiple types on the
same page, migration tooling, named views and computed properties remain
open. The older categorical model in `src/is/simm/model/schema.clj` is a
reference for these decisions. This format does not import its UUIDs,
property bindings or stored attributes.
