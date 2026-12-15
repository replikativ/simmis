#!/usr/bin/env bash
# Local fictional profile. The server holds one exclusive lease through shutdown.
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
root="${XDG_STATE_HOME:-$HOME/.local/state}/simmis/resident-desktop"
mkdir -p "$root"
root=$(realpath "$root")
chmod 700 "$root"
exec 9>"$root/instance.lock"
flock -n 9 || { echo "This desktop profile is already running." >&2; exit 1; }
if [[ ! -f "$root/account.edn" ]]; then
  actor=$(cat /proc/sys/kernel/random/uuid)
  password=$(openssl rand -hex 16)
  tmp=$(mktemp "$root/.account.XXXXXXXX")
  trap 'rm -f -- "$tmp"' EXIT
  printf '{:actor "%s" :email "intake@example.invalid" :name "Intake reviewer" :password "%s"}\n' \
    "$actor" "$password" >"$tmp"
  unset password
  mv "$tmp" "$root/account.edn"
  trap - EXIT
fi
export DVERGR_HOME="$root/home"
unset DVERGR_CONFIG
if [[ ${1:-} != --built ]]; then
  ./scripts/build-resident-desktop.sh
fi
test -s desktop/target/js/app.js && test -s public/main.css || { echo "Build the desktop first." >&2; exit 1; }
echo "Local fictional account in $root/account.edn"
cd desktop
exec clojure -J-Xmx3g -J-XX:ActiveProcessorCount=4 -M:server -m is.simm.desktop.server "$root" "${SIMMIS_DESKTOP_PORT:-47295}"
