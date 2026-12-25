# What uses this?

Before you change something, it helps to know what relies on it. Simmis reads the
files of a Memory and keeps an index of what they define and refer to. Nothing is
run, and a change is in the index as soon as it is in the Memory.

| Files | What has a name | Example |
|---|---|---|
| Clojure | vars, namespaces, keywords | `shop.price/total`, `:order/id` |
| Python, TypeScript, JavaScript, Go, Java, Rust | functions, classes, methods | `shop.price.Order.total` |
| Markdown | pages, sections, properties | `doc/prices.md`, `doc/prices.md#tax` |
| Excel, Word, PowerPoint, LibreOffice | cells, sections, slides | `budget.xlsx#Costs!B3` |
| PDF | sections or pages | `contract.pdf#4. Payment` |

Names go across formats. A page that has `shop.price.Order.total` in code font or
links to `budget.xlsx` uses it. Files like `go.mod`, `Cargo.toml`, `package.json`
and `tsconfig.json` tell how a project calls its files, and when they change, the
index follows.

## In a review

A [proposal](proposals.md) shows what changes in each file by name, and under
**Used elsewhere** what refers to that in the rest of the Memory.

## Ask an agent

Ask it what breaks if you change something. In `clojure_eval` it has

```clojure
(require '[simmis.memory :as mem])
(mem/impact memory "shop.price.Order.total")      ; what uses it, what uses that, …
(mem/uses memory "shop.price.Order.total")        ; only what refers to it
(mem/definitions memory "shop.price.Order.total")
(mem/history memory "shop.price.Order.total")     ; the commits that changed it
```

An answer has the `:revision` that it is about and `:rows` with `:path`, `:line`,
`:name`, `:text` and a `:citation` to open the file at that revision. Rows of
`impact` have a `:distance`, 1 for what uses the name itself. MCP clients ask the
same with `simmis_code`.

The index is in the database of the Memory, so one query can join code, documents
and history. This finds who last touched functions that a page describes:

```clojure
(require '[datahike.api :as d] '[is.simm.memory-query :as wiki])
(d/q '[:find ?name ?author (max ?time)
       :in $ % ?page
       :where [?file :code.file/path ?page] [?file :code.file/forms ?section]
              [?section :code.form/uses ?name]
              (defined ?name ?path ?form) [?form :code.form/kind :function]
              (changed ?name ?commit)
              [?commit :geschichte.commit/author ?author] [?commit :geschichte.commit/time ?time]]
     (:db (mem/open memory)) wiki/rules "doc/prices.md")
```

## What it does not see

* A use that the source leaves open, such as a method of something whose type is
  not said, or a name that only a macro makes. No uses found is a hint and no
  proof.
* Source files of more than 1 MB, and scanned pages.
* Branches. The index is of `main`. A proposal is compared to it.
