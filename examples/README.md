# Simmis examples

This is an optional Clojure project. It consumes the [runtime](../runtime/).
The desktop starts without these rooms. Its normal classpath contains none
of the example programs, workbooks, case data or integration tests.

## Try a fictional organization

[Start a local desktop](../README.md#start-locally) with a fresh profile.
From the repository root, in a second terminal using the same
`XDG_STATE_HOME` and `SIMMIS_DESKTOP_PORT`, run one command with Node 22+.

```sh
node examples/scenarios.cjs juniper
node examples/scenarios.cjs immigration
node examples/scenarios.cjs research
```

Use `all` for all three. The installer uses the local MCP bridge and defaults
to the initial admin account. Set `SIMMIS_EXAMPLE_ACCOUNT` to an account
file accepted by [the bridge](../scripts/desktop-mcp.py) to use another person.
Each person gets their own private rooms. Only invite others who should see
the files, chat and history.

| Room | Try it |
|---|---|
| Juniper House | Run Stock.md. Compare the two-tray result with Forecast.xlsx and Supplier.md. Review the proposed order. |
| Maple Law · Intake | Compare the proposed contact with Intake.md. Accept it, then follow the backlink from Intake.md to the customer record. |
| Research · Wiki evaluation | Compare Cases.md with the table in Protocol.md. Both editors score two out of three. Review the proposed scoring change. |

The installer uses ordinary account permissions to write files, post a
message and submit one proposal per room. It never approves changes, turns
on providers or runs notebook cells. Repeating a command resumes missing
steps using receipts and preserves later edits. For a clean slate, start
a new profile. The example scores are illustrative. See the
[evaluation guide](../doc/experiments.md) for measured experiments.

## What else is here

| Folder | Content |
|---|---|
| [worlds](worlds/) | A town as a [shared simulation](../doc/worlds.md) |
| [evals](evals/) | Cases for [comparing how agents maintain a wiki](../doc/experiments.md) |
| [shop](src/is/simm/shop/) | Agents that forecast demand for a shop and repair their forecast |
| [examples](src/is/simm/examples/) | A team in simulated rooms, for programs in Clojure |

The last two bring a host of their own and don't show how people work in Simmis.

## Run the tests

From the repository root run `./scripts/room-contracts.sh evaluations programs`
for the Clojure suites. The examples project loads its own test code and
shared runtime test helpers only with `:test`.

After building the desktop, run `./scripts/test-desktop.sh --built --scenarios`.
It uses a disposable organization and an invited account, checks that the
admin cannot open its private rooms, evaluates the notebooks, approves the
contact and restores the profile under a different path.
