# Inspect a collaborative experiment

Run `./scripts/experiment-replay.sh` with JDK 22, Clojure CLI and Python 3.
Open the printed file locally. No browser login, server, remote model or live
application profile is required. The run uses temporary storage and publishes
a self-contained report only after its assertions pass. Each successful run
replaces `target/experiment.html`. Save a copy to retain a particular run.

The report contains the **operator's** view of a synthetic case. It includes
records a withdrawn reader cannot fetch. Never distribute it as a participant
view or point the rehearsal at real client data.

## Read the experiment

- **Room** starts at the proposal. Step back to see the original Memory page.
  Compare pending and approved text. Check the balance during approval and retry.
  At withdrawal, compare the operator's evidence with Ben's remaining workspace.
  The final step preserves a rejected alternative and the reason for rejection.
- **Evidence** shows the selected cut, including message IDs, journal positions,
  proposal basis, debit reference and decision ID when available. The page
  revision is the journal position of the latest accepted edit. A proposal
  occupies a position but leaves the page unchanged.
- **Traffic** is a separate sizing exercise. Switch between one and twenty
  panes. The bars use a separate scale per history size. Each pair of panes
  shares a window. Requests count distinct logical reads before batching.
  Numbers are uncompressed JSON bytes from synthetic rows. Pages approximate
  range reuse. They do not measure the Datahike CLJS engine, latency, actual
  network traffic, server CPU or cache eviction.

## Boundaries

The [runner](../runtime/test/is/simm/lab/replay.clj) exercises real Dvergr
messages, a deterministic SCI participant, a context fork and discard, a
Datahike journal under a workflow ticket, and a synthetic run wallet.
The charge is a host-issued test debit. No commercial model or real currency
is involved. The child inherits conversation history and records an alternate
message. It has no outgoing integration. The host retains rejection evidence.
This fixture does not fork the entire organization or its control ledger.

The [host](../runtime/test/is/simm/lab/host.clj) serializes one local writer.
Two scripted identities have separate host-issued session handles. MCP is
dispatched in process through Dvergr JSON-RPC. The first approval succeeds
and the caller deliberately ignores its reply. After session replacement,
the direct command adapter retrieves the original receipt. A changed basis
under the same ID conflicts. This is a contract test, without an external
identity provider, network disconnect, live tabs or exposed MCP listener.
The page is a journal projection. Full Geschichte editing and authorized media
remain open. The office lobby is a second access scope with a fixed title.

This inspection surface is an offline test artifact. The eventual desktop
must provide equivalent explanations from authorized incremental projections.
Keep operator history and current participant views distinct. Only an explicit
command can change a business outcome. Scrubbing the replay is always local.
