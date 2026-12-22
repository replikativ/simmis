# Memory identity and publication

Part of the [Simmis contract](simmis-spec.md). This document distinguishes
the rules for all writers (A), the first published index (B), and later
editing and integration work. The unit of authority is one admitted Memory
at a particular generation. A UUID, file path or database value grants no access.

## A · Contract

1. Geschichte owns exact source bytes. A path names a location at a commit.
   The same path in two Memories, branches or revisions can mean different
   things. An identical blob at two paths can have two distinct outlines.
   Source offsets are half-open UTF-16 coordinates including any prefix.
   Reading never rewrites a file, creates durable IDs or evaluates code.
2. The Markdown tree, navigable outline and semantic groups are distinct.
   A heading scopes subsequent content until the next equal or higher heading.
   A list item owns its nested items. Explicit groups bound their own scope.
   Parent and ordinal describe placement. A child has one parent. Temporary
   identities support navigation within a snapshot only.
3. A canonical UUID in YAML `simmis-id` identifies a page. Ordinary `id`
   remains user data. A top-level `<!-- simmis:block UUID -->` and matching
   `<!-- /simmis:block -->` enclose a durable group, possibly with nested
   groups. A paragraph may instead end in a space and `^UUID`.
   Page and block identities share one namespace per Memory.
   Code samples and quoted markers never claim identity. Under version 1
   `simmis.blocks`, metadata names explicit groups in that document.
   Declarations are inert. Only the trusted schema writer validates and
   publishes business facts. An alias used to display a link has no role in
   property binding.
4. A path link depends on its spelling. Resolve exact root paths and the
   extensionless Markdown form. Keep each occurrence, source, label, fragment
   and unresolved target. An explicit UUID reference can follow the identity
   across moves. Never infer identity from similar text or a matching title.
   Missing or ambiguous targets must not silently acquire a different owner.
5. A move preserves IDs and metadata. A copy must mint new IDs and remap
   internal references or be rejected. A split must explicitly choose the
   successor of the old ID. Deletion removes current locations and leaves
   incoming references unresolved. Historical references resolve at their
   original cut. A move command must submit source, destination and metadata as one
   expected-head publication. Path-only links continue to name the page.
   UUID links resolve from the index even if their hint names the old page.
   A sequence of single-file saves is not a move transaction.
6. A command is authorized before admission and replay. Its publication
   checks the expected head and commits source, derived facts and receipt
   together. A rejected write, duplicate claim, orphaned declaration or
   interrupted preparation cannot advance the visible index. A retry returns
   the original receipt. Readers select one immutable snapshot throughout.

## B · Implementation boundary

The desktop owns a linear main branch per Memory. Index the changed Markdown
file only. Store the Geschichte revision alongside the publication in Datahike
so historical lookups can use the corresponding transaction time. No complete
graph copy per commit. Keep syntax recoverable from source. Location, parent,
reference and declaration lookups must work without opening unrelated blobs.
Test duplicate claims, provisional copies, malformed groups, exact offsets,
historical reads, command replay, concurrent edits, reopen and managed writes.
Existing flat file browsing and Geschichte preparation costs are separate
from graph queries. Never use the current graph as a historical fallback.

### Reading the projection

Use `simmis_knowledge` with the same Memory and generation obtained from
`simmis_rooms`. Supply the room for an attachment, or omit it for an owned
Memory. Supply exactly one of path and identity. The optional revision is a
Geschichte commit UUID. See [temporal selectors](linking.md#reopen-the-evidence-at-a-publication)
for Datahike commit and as-of selection. For example, from a trusted host with an admitted
connection the equivalent reads are

```clojure
(files/knowledge conn {:path "Cases/Overview.md"})
(files/knowledge conn {:identity "32611f82-a953-48b3-9e13-c5f8e487f32e"
                       :revision revision})
```

The result includes the selected root, its outline, outgoing occurrences,
up to 100 incoming occurrences with a truncation flag, the requested
revision and the current head. Offsets locate text in the exact file returned
by `simmis_files` at that revision. The index stores source and nearest
explicit group separately. Type and property UUIDs are indexed. The
declaration string records the inert scope for inspection. Do not execute
or promote declarations from untrusted Markdown to trusted facts.

```markdown
---
simmis-id: 8f75f324-125a-463d-bf26-1346f1062cc5
simmis:
  version: 1
  blocks:
    32611f82-a953-48b3-9e13-c5f8e487f32e:
      values: {stage: review}
---
# Case overview

<!-- simmis:block 32611f82-a953-48b3-9e13-c5f8e487f32e -->

See [[Procedures/Follow-up|next steps]].

<!-- /simmis:block -->
```

Use `[[Cases/Overview.md#^UUID|label]]` to link to an explicit block in
another note. A new binding requires a matching page. A pathless
`[[#^UUID|label]]` starts on the current page. Browser block routes use the
UUID at the selected publication, with the path as a hint. A page-scoped
short anchor like `^sample` does not grant Memory-wide identity. See
[linking](linking.md) for aliases, historical pins, typed queries and
safe move limits. This development format requires fresh stores.

## C · Editing and moving blocks

The server returns exact top-level Markdown section ranges with their stack
of containing group IDs. The desktop renders only those ranges. The first
title moves into the heading. In an inline edit only the selected range is
replaced. An inline save, including autosave, checks the original frontmatter
and identity tree again. Deliberate source edits are a separate operation.
Only closed top-level Clojure fences in the body are executable cells.

Use `simmis_edit-block` or the admitted Clojure operation `:edit-block` with
the same Memory coordinates as a file write, plus `:path`, the observed
`:basis`, and a fresh `:command` UUID. Retry the same command on uncertainty.

* `:kind "promote"` takes `:position` from a section’s `:from` in
  `simmis_files`. It appends a caret UUID to a paragraph. A complete list
  or fence gets paired comment delimiters. Individual nested list items remain ordinary
  Markdown. A heading alone cannot become a group because it scopes other
  content. Read the resulting sections to get the ID.
* `:kind "properties"` takes `:identity` and `:text` containing the managed
  record JSON format with an empty body. Request `simmis_files` with
  `:block-id` for the editor model. The managed vocabulary supplies inherited
  fields, constraints and reference targets. The server checks the values
  before writing declarations, assigning a page UUID if necessary. This
  does not create a trusted business row. The schema writer remains the
  authority for business records. Unknown imported bindings require source
  editing. Edits to reserved YAML may normalize the blocks mapping. The host
  refuses ambiguous rewrites and checks the resulting metadata.
* `:kind "move"` takes `:identity` and `:destination`, an existing ordinary
  Markdown path in the same Memory. Supply `:before` with another group UUID
  to insert before it, otherwise append. Moving a group carries its subtree
  and declarations. The writer checks ownership over both projections and
  publishes the staged files, index, cut and receipt in one transaction.
  The same publication patches supported inbound links. Cross-page moves
  with relative links, local links, short anchors or headings in the moved
  content are conservatively refused. A copied UUID is still rejected.
* `:kind "rename"` takes a new `:destination` path for an ordinary Markdown
  file. It verifies the observed basis and updates supported inbound links.
  An unsupported inbound source or ambiguous short name can prevent
  the entire rename.

## Subsequent work for discussion
* D — navigation, backlink UI and authorized citations between documents,
  runs and messages. Preserve the chat work in [reference review](reference-review.md).
* E — bounded search via server-side Scriptum and authorized query placement
  over Kabel and Spindel Distributed, with [replica tests](browser-replica.md).
* F — Git import, moves across external edits, Obsidian anchors, ambiguity
  reporting, attachments and reviewed writeback.
* G — measure cold and warm reads, update costs, history, rebuild and storage
  at 100k pages with millions of blocks. Include directory listing, schema
  lookup and commit preparation before making scale claims.

This is a bounded dependency of the [desktop agenda](desktop-agenda.md).
Keep the [rollout exercises](rollout.md), [programmable rooms](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/programming-a-team.md)
and [recursive workflows](https://github.com/replikativ/simmis/blob/522c1faf18ca6185ee07525718a64a9bd31121f4/doc/recursive-work-roadmap.md) as acceptance cases.
