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

## What checks find

If a proposal changes Clojure code, Simmis follows values through all of it and
shows what is new: text from a request that names a file, a database or a command,
output in `swap!`, a lazy sequence that is read after its file was closed, private
definitions that nothing uses, and [more](https://github.com/replikativ/lesart).
Each finding names the place, and where the value came from.

The file `lesart.edn` in the Memory can leave checks out and add some of its own. The
one in `main` counts, so that a proposal cannot turn off the check that would find it.

This takes a few seconds, or a minute for 10,000 lines that nobody has looked at
yet. More than about 100,000 lines are too much. Nothing found is no proof either.

clj-kondo also reports new errors and warnings, including wrong argument counts
across files and calls to the Office API. It skips trees over 500 Clojure files
or 2 MB of source. Each analyzer reports separately. A skipped check leaves
the other results visible.

Agents can lint selected files together in `clojure_eval` without running the code.

```clojure
(require '[simmis.memory :as mem])
(mem/lint {"src/shop.clj" (slurp "src/shop.clj")
           "test/shop_test.clj" (slurp "test/shop_test.clj")})
```

## Required tests

For project code, keep the expected behavior and edge cases in a short specification
such as `SPEC.md`. Name the test for each important rule. When fixing a mistake,
add an example that fails before the fix. Run new tests yourself before proposing them.

Suppose `src/shop.clj` defines `shop/total`. Put this in `test/shop_test.clj`.

```clojure
(ns shop-test
  (:require [clojure.test :refer [deftest is]]
            [shop :as shop]))

(deftest empty-order
  (is (= 0 (shop/total []))))
```

To require this test, put the following in `simmis-checks.edn` at the root of the Memory.

```clojure
{:sci [shop-test]}
```

Once both files are on `main`, proposals must pass the suite. The server reads
the settings and registered tests from `main` and loads source from the prospective
merge under `src/`. It looks for `.clj` then `.cljc`, turning dots into directories
and hyphens into underscores. Changes to the required tests take effect on the
next proposal. Review those changes carefully. To retire a requirement, remove
the corresponding name or delete the settings file. Fix broken settings directly
in the Memory if they prevent every proposal from passing.

Each run uses a fresh SCI sandbox with Clojure and `clojure.test`. It has no
room tools, Office functions, network or mounted files. It needs no simVisor.
Keep the suite small. There are at most 32 namespaces, 4 KiB of settings, three
seconds and 192 MiB of cumulative allocations for evaluation. This includes
loading source and allocations that have already been reclaimed. SCI samples
allocations periodically. Use small fixtures that exercise one rule at a time. Missing namespaces,
errors, an empty suite or a namespace without passing assertions block acceptance.
The report shows up to 4096 characters. Avoid printing sensitive data.
These checks help catch mistakes. The tests and the code they exercise share
an interpreter, so a pass cannot establish that unfamiliar code is trustworthy.

## Combining checks and requesting repairs

For more control, replace the short form in `simmis-checks.edn` with named checks.
Use SCI, Lesart and clj-kondo at most once each. This example requires the tests and zero new
clj-kondo errors. Lesart findings are advisory.

```clojure
{:checks {:invoice {:runner :sci :namespaces [shop-test] :required true}
          :lint {:runner :clj-kondo :required :errors}
          :flow {:runner :lesart :required false}}
 :repair {:automatic true :max-attempts 1}}
```

Use `:required false` for advice alone. With `:required true`, any new Lesart
finding blocks acceptance. If a required check cannot finish, acceptance waits.
clj-kondo honors inline ignores and has no hard deadline. Keep it advisory
for large projects. The latest 12 submission and acceptance summaries per
version show when the checks ran and which main revision they used.

**Request changes** gives the agent the first blocking result for the current
version, including time or allocation exhaustion. Output is untrusted.
No additional Run starts by default. With automatic repair enabled on main,
the room owner can opt in when requesting changes or supply `repair` of 1 or 2
on a plain text `ask-model` request. Each retry spends room credit under the
usual rules. The lower limit wins. Only a single submitted proposal with
ordinary required failures qualifies. A timeout, runner error, invalid settings,
a changed tip or unavailable credit stops retries. Use manual review after
a restart. Acceptance remains a separate decision.

## Python and Node.js checks

First [enable programs](room-agents.md#let-agents-run-python-or-nodejs) in the room
the Memory came with. That room supplies permissions and pays for machine resources
even when someone proposes from another room. A Memory without an open home room
cannot run machine checks.

Add entries to the same `:checks` map in `simmis-checks.edn` on `main`. For example,
this requires Python tests and reports the Node.js results for advice.

```clojure
{:checks {:invoice {:runner :machine :command ["python" "-m" "unittest" "discover"]
                    :timeout-ms 30000 :required true}
          :frontend {:runner :machine :command ["npm" "test"] :required false}}}
```

The first argument chooses the program. Use one Python command (`python`, `python3`
or `pytest`) and one Node.js command (`node` or `npm`) at most. To run your own
test driver, use a command such as `["python" "tools/check.py"]`. Each argument is
literal. No shell expands it. The command comes from main, but scripts, tests and
package definitions come from the proposed merge. Review changes to those too.

Each command starts in `/project` on its own disposable machine. It sees the visible
files of the candidate, with no network, agent session or installed workspace
dependencies. Use libraries available in the server image or include them in the
project. Even `pytest` needs the module to be present. Writes are discarded.
The checkout limit is 5,000 files and 64 MiB. Each command has up to 64 arguments
including its name. The timeout defaults to 30 seconds and accepts 100 to 60,000 ms.

A push or proposal runs the checks. A review shows cached results or **Pending**
after main changes. Accepting always checks the current merge again. Exit zero
passes. An unavailable machine blocks a required check and leaves an advisory
check marked unavailable. A timeout or a reported resource limit stops automatic
repair. Up to 4,096 characters of failure output can appear in the review and
agent feedback. Keep sensitive data out of it.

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

That is about `main`. For the files that it is working on, with what it has changed and
not proposed yet, an agent has `code`, which also runs the checks:

```clojure
(code/affected {:tests? true})   ; the tests to run for what it changed
(code/check)                     ; what its changes brought
(code/ask :callers "shop.price/total")
```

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
* Branches. The index is of `main`. A proposal is compared to it. Only the checks read all
  of its code.
