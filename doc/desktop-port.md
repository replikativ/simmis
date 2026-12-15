# Run the Simmis resident desktop

This is the first Spindel v2 desktop slice. It runs the intake room directly
in the application JVM and renders **Intake** and **History**. See the
[migration map](desktop-migration.md) for the remaining original features.

**Use fictional enquiries only.** One local reviewer, a simulated suggestion
handler and 500 synthetic units are provisioned for a fresh profile. Approval
records a decision. It makes no legal determination, sends no message and
calls no external model.

## Launch

Use Linux, JDK 22, Clojure CLI, Node 22 or later, npm, OpenSSL and flock.
From the repository root run

```sh
npm ci
./scripts/intake-desktop.sh
```

The first build and JVM startup can take several minutes. The launcher prints
the path to the private local account and the server prints the ready URL.
Open [the desktop](http://127.0.0.1:47295/?workspace=intake). Use the email
and password from the local account file. Ctrl-C stops the server. Reuse
the bundle with `./scripts/intake-desktop.sh --built` after an unchanged build.
Set `SIMMIS_DESKTOP_PORT` to use a different loopback port.

The profile is `${XDG_STATE_HOME:-$HOME/.local/state}/simmis/resident-desktop`.
Keep this directory private and at a stable path. It is independent of the
older desktop and workbench. No old accounts, budgets or data are imported.

## Rehearse

1. Choose **New enquiry**. Enter a fictional name and reason for consultation,
   leave contact blank and choose **Check enquiry**.
2. Enter `alex@example.invalid` and choose **Check changes**. Review the
   suggestion and approve or decline it.
3. Open **History** and inspect the sequence of events. Use **Split columns**
   to see both perspectives, pin History and reload. A history entry opens
   the corresponding enquiry.
4. In a second signed-in tab edit the same enquiry. When another revision
   arrives, the first tab preserves dirty fields until you choose the latest
   revision. Unsaved drafts are in memory. **Retry submission** reuses the
   pending command if a response was interrupted.

## Application boundary

The [launcher](../scripts/intake-desktop.sh) holds an exclusive profile lock.
The [host](../runtime/resident/is/simm/desktop/intake.clj) restores journal
owners before accepting requests. A stable grant receipt prevents a new mint
on each boot. The host selects the stub and transfers only the remaining
balance. A paused desk needs supervised recovery. See [delivery and
recovery](intake-room.md#continuous-intake-and-restart).

The local [server](../desktop/src/is/simm/desktop/server.clj) derives the actor
from the local session. It accepts same-origin EDN requests on loopback.
Sessions expire after eight hours or a host restart. The browser keeps the
session and unresolved synthetic command in tab storage. Layout preferences
are saved per actor. A pending command can survive sign-out in that tab
and can be reconciled on the same account. Do not use a shared browser.

Spindel observes committed changes. The server captures the notification
cursor before reading the room. A long poll wakes on change or after 20 seconds
to reconcile service health. The journal position determines which changed
enquiries to send. A gap or reconnect causes a fresh read. The browser can
retry a command explicitly. Merely viewing a queue cannot start work or debit
a grant. History is enquiry history, separate from experiment ancestry.

## Test

Run `npm ci` at the repository root. Install browser test dependencies with `npm ci --prefix desktop`. Set `CHROME_BIN` to the executable
if Chrome or Chromium is outside the PATH. Run
`./scripts/test-resident-desktop.sh` to build the production bundle. Use
`--built` to exercise existing assets instead. The rehearsal
creates a fresh temporary profile, signs in twice, exercises live updates,
loses an approval reply after commit, reloads, retries, restarts the host and
checks persistence. The regular demo profile is untouched.

For pure state, layout and notification tests only, run
`clojure -M:test -m is.simm.desktop.test-runner` from `desktop/`.
