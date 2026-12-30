#!/usr/bin/env bash
# Isolate the browser rehearsal from every user profile, including the demo.
set -euo pipefail
cd "$(dirname "$0")/.."
profile=$(mktemp -d)
export XDG_STATE_HOME="$profile"
unset SIMMIS_SMTP_FILE SIMMIS_SLACK SIMMIS_TELEGRAM_KEY_FILE SIMMIS_GMAIL_OAUTH_FILE SIMMIS_REVIEW_SOCKET SIMMIS_MAIL_SOURCES SIMMIS_ROOM_CALENDARS SIMMIS_GOOGLE_ACCOUNTS_FILE SIMMIS_FILE_IMPORTS SIMMIS_CREDENTIAL_KEY_FILE SIMMIS_GIT_REMOTES SIMMIS_DEV_AUTOLOGIN SIMMIS_LUNA SIMMIS_MODELS SIMMIS_AGENT_MODELS
unset SIMMIS_START_CREDIT SIMMIS_START_ALLOWANCE SIMMIS_URL SIMMIS_ADMIN_EMAIL SIMMIS_ADMIN_NAME
# Recorded studies and site templates belong to the launching demo profile.
unset SIMMIS_ROOM_TEMPLATE SIMMIS_STUDIO_COMPARISON "${!SIMMIS_SHOP_@}"
# A stale forwarded X display can stall animation frames even in headless Chromium.
unset DISPLAY SIMMIS_TRANSCRIPTS_DIR SIMMIS_RECORDINGS_DIR DVERGR_WHISPER_SCRIPT SIMMIS_JITSI_URL SIMMIS_JITSI_APP_ID SIMMIS_JITSI_JWT_SECRET SIMMIS_CALL_SPEECH_SECRET
# No speech program, whatever this computer has, unless a test brings its own.
export DVERGR_WHISPER_SCRIPT=
if [[ ${2:-} == --composer ]]; then
  export DVERGR_WHISPER_SCRIPT="$profile/speech.py"
  echo 'print("Please check the second line of the invoice.")' >"$DVERGR_WHISPER_SCRIPT"
  export SIMMIS_TRANSCRIPTS_DIR="$profile/finished"
  export SIMMIS_RECORDINGS_DIR="$profile/recordings"
  mkdir -p "$SIMMIS_TRANSCRIPTS_DIR" "$SIMMIS_RECORDINGS_DIR"
  export SIMMIS_JITSI_URL=https://meet.example.invalid
  export SIMMIS_JITSI_JWT_SECRET="$(openssl rand -hex 32)"
  export SIMMIS_CALL_SPEECH_SECRET="$(openssl rand -hex 32)"
fi
export CHROME_BIN="${CHROME_BIN:-$(command -v google-chrome || command -v chromium || true)}"
server=
stop() {
  if [[ -n $server ]]; then
    kill "$server" 2>/dev/null || true
    wait "$server" || [[ $? == 143 ]]
    server=
    grep -qx 'Simmis desktop closed' "$profile/host.log" || {
      echo "Desktop failed to close cleanly." >&2
      tail -n 15 "$profile/host.log" >&2
      return 1
    }
  fi
}
cleanup() {
  stop || true
  rm -rf -- "$profile"
}
trap cleanup EXIT
[[ -n $CHROME_BIN ]] || { echo "Set CHROME_BIN to a Chrome or Chromium executable." >&2; exit 1; }
trap 'exit 130' INT TERM
start() {
  SIMMIS_DESKTOP_PORT=0 ./scripts/desktop.sh --built >"$profile/host.log" 2>&1 &
  server=$!
  for ((n=0; n<420; n++)); do
    if ! kill -0 "$server" 2>/dev/null; then break; fi
    port=$(sed -n 's|^Simmis desktop ready at http://127.0.0.1:\([0-9]*\)/$|\1|p' "$profile/host.log")
    if [[ -n $port ]]; then
      export SIMMIS_DESKTOP_PORT="$port"
      return
    fi
    sleep 1
  done
  tail -n 15 "$profile/host.log" >&2
  exit 1
}
if [[ ${1:-} != --built ]]; then
  ./scripts/build.sh release
fi
if [[ ${2:-} == --google ]]; then ./scripts/test-google.sh; exit; fi
# Without a pass of its own, this runs the units and the main one.
if [[ -z ${2:-} || ${2:-} == --units ]]; then
  (cd desktop && clojure -M:server:test -m is.simm.desktop.test-runner)
  # CI sets CLJ_CONFIG to libraries compiled for :server. The standalone
  # importer has a different classpath and must load its own dependencies.
  (cd desktop && CLJ_CONFIG="$profile/mail" clojure -M:mail:test -m is.simm.desktop.mail-import-test)
  (cd desktop && DVERGR_HOME="$profile/server-test" clojure -J-Dsimmis.test.room-mail=true -M:server:test:diagnostics \
    -e "(require 'is.simm.desktop.diagnostics-test)
        (when-not (clojure.test/successful? (clojure.test/run-tests 'is.simm.desktop.diagnostics-test))
          (System/exit 1))" \
    -m is.simm.desktop.server-test)
  (cd desktop && node test/word.cjs && node test/scene-motion.cjs)
fi
if [[ ${2:-} == --units ]]; then exit; fi
if [[ ${2:-} == --wiki ]]; then
  export SIMMIS_GIT_REMOTES="$profile/git.edn"
  # The Memory of the Team room in desktop/test/company.cjs. Its id follows from the room's.
  echo '{"3454dc9e-ab69-5e28-b78c-8d212d4d3d83" {:url "https://example.invalid/notes.git" :branch "notes"}}' >"$SIMMIS_GIT_REMOTES"
fi
if [[ ${2:-} == --wiki || ${2:-} == --composer || ${2:-} == --credit || ${2:-} == --scene ]]; then
  start
  node desktop/test/browser.cjs "$2"
  stop
elif [[ ${2:-} == --company ]]; then
  # Let the work tests leave their company here, and open it.
  (cd desktop && DVERGR_HOME="$profile/work" clojure -Sdeps '{:aliases {:work {:extra-paths ["../runtime/test"]}}}' -M:server:test:work \
    -m is.simm.desktop.left "$XDG_STATE_HOME/simmis/desktop" >"$profile/work.log" 2>&1) || {
    grep -nE -A6 '^(FAIL|ERROR) in|^Execution error|^Syntax error' "$profile/work.log" >&2 || tail -n 30 "$profile/work.log" >&2
    exit 1
  }
  start
  node desktop/test/work.cjs
  stop
elif [[ ${2:-} == --git ]]; then
  export SIMMIS_CREDENTIAL_KEY_FILE="$profile/test-key"
  openssl rand 32 >"$SIMMIS_CREDENTIAL_KEY_FILE"
  start
  node desktop/test/git.cjs
  stop
elif [[ ${2:-} == --autologin ]]; then
  export SIMMIS_DEV_AUTOLOGIN=1
  start
  node desktop/test/autologin.cjs
  stop
else
  start
  if [[ ${2:-} == --scenarios ]]; then
    rehearsal=(node examples/test/scenarios.cjs)
  else
    rehearsal=(node desktop/test/browser.cjs)
  fi
  SIMMIS_SCENARIO_TEST="$XDG_STATE_HOME" "${rehearsal[@]}"
  stop
  # Restore a cold copy under a different root. Leave the original path
  # absent so an absolute store path cannot silently pass this test.
  export XDG_STATE_HOME="$profile/restore"
  mkdir "$XDG_STATE_HOME"
  mv "$profile/simmis" "$profile/backup"
  cp -a "$profile/backup" "$XDG_STATE_HOME/simmis"
  start
  SIMMIS_SCENARIO_TEST="$XDG_STATE_HOME" "${rehearsal[@]}" --restore
  stop
fi
