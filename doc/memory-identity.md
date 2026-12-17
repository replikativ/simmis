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
   groups. Page and block identities share one namespace per Memory.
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
   original cut. A future move command must submit source, destination,
   changed path references and metadata as one expected-head publication.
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
Memory. Exactly one selector is required. The optional revision is a
Geschichte commit UUID. For example, from a trusted host with an admitted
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

A canonical `#^UUID` fragment in a wiki reference selects an explicit group
or page in the same Memory. The path is only a hint for that spelling.
The desktop keeps these links inert pending block navigation. Normal links
still follow paths. The index does not implement automatic renames, basename
search or short Obsidian anchors. This development format requires fresh
stores. There is no import or automatic backfill from older profiles.

## Subsequent work for discussion

* C — continuous editing, nested selection, durable block creation, metadata
  forms and atomic structural gestures, including moves and copies.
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
Keep the [rollout exercises](rollout.md), [programmable rooms](programming-a-team.md)
and [recursive workflows](recursive-work-roadmap.md) as acceptance cases.
