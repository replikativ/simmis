#!/usr/bin/env bash
# Local fictional profile. The server holds one exclusive lease through shutdown.
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
root="${XDG_STATE_HOME:-$HOME/.local/state}/simmis/team-desktop"
mkdir -p "$root"
root=$(realpath "$root")
chmod 700 "$root"
exec 9>"$root/instance.lock"
flock -n 9 || { echo "This desktop profile is already running." >&2; exit 1; }
provision() {
  local file=$1 email=$2 label=$3 actor password tmp
  if [[ -f "$root/$file.edn" ]]; then return; fi
  actor=$(cat /proc/sys/kernel/random/uuid)
  password=$(openssl rand -hex 16)
  tmp=$(mktemp "$root/.account.XXXXXXXX")
  trap 'rm -f -- "$tmp"' RETURN
  printf '{:actor "%s" :email "%s" :name "%s" :password "%s"}\n' \
    "$actor" "$email" "$label" "$password" >"$tmp"
  unset password
  mv "$tmp" "$root/$file.edn"
  trap - RETURN
}
provision account intake@example.invalid "Intake reviewer"
provision colleague colleague@example.invalid "Team colleague"
export DVERGR_HOME="$root/home"
unset DVERGR_CONFIG
if [[ ${1:-} == --repl ]]; then
  test -s desktop/target/watch/js/app.js && test -s desktop/base.css || {
    echo "Start scripts/build-resident-desktop.sh watch first." >&2
    exit 1
  }
  cd desktop
  exec clojure -M:server:test:dev -m is.simm.desktop.dev "$root" "${SIMMIS_DESKTOP_PORT:-47295}"
fi
if [[ ${1:-} != --built ]]; then
  ./scripts/build-resident-desktop.sh
fi
test -s desktop/target/js/app.js && test -s desktop/base.css || { echo "Build the desktop first." >&2; exit 1; }
echo "Local fictional account in $root/account.edn"
cd desktop
exec clojure -J-Xmx3g -J-XX:ActiveProcessorCount=4 -M:server -m is.simm.desktop.server "$root" "${SIMMIS_DESKTOP_PORT:-47295}"
