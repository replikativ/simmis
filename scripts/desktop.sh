#!/usr/bin/env bash
# Run one organization on this computer. The server holds its data exclusively.
set -euo pipefail
mail_classpath=""
if [[ -n ${SIMMIS_MAIL_SOURCES:-}${SIMMIS_GMAIL_OAUTH_FILE:-} ]]; then mail_classpath=:mail; fi
cd "$(dirname "$0")/.."
umask 077
root="${XDG_STATE_HOME:-$HOME/.local/state}/simmis/desktop"
mkdir -p "$root"
root=$(realpath "$root")
chmod 700 "$root"
exec 9>"$root/instance.lock"
flock -n 9 || { echo "This desktop profile is already running." >&2; exit 1; }
# Local Telegram setup needs no operator token. Keep its key apart from the profile.
if [[ -z ${SIMMIS_CREDENTIAL_KEY_FILE:-}${SIMMIS_TELEGRAM_KEY_FILE:-} ]]; then
  keys="${XDG_CONFIG_HOME:-$HOME/.config}/simmis"
  mkdir -p "$keys"
  export SIMMIS_TELEGRAM_KEY_FILE="$keys/telegram.key"
  if [[ ! -e $SIMMIS_TELEGRAM_KEY_FILE ]]; then
    (set -o noclobber; openssl rand 32 > "$SIMMIS_TELEGRAM_KEY_FILE")
  fi
fi
# The first start creates this admin. Everyone else is invited from the desktop.
if [[ ! -f "$root/account.edn" ]]; then
  email=${SIMMIS_ADMIN_EMAIL:-admin@example.invalid} name=${SIMMIS_ADMIN_NAME:-Admin}
  [[ $email$name != *[\"\\]* ]] || { echo "Quotes are not allowed in the admin's name or email." >&2; exit 1; }
  tmp=$(mktemp "$root/.account.XXXXXXXX")
  printf '{:email "%s" :name "%s" :password "%s"}\n' "$email" "$name" "$(openssl rand -hex 16)" >"$tmp"
  mv "$tmp" "$root/account.edn"
fi
# What a new organization starts with, for models you enable, in US dollars.
# Admins change it under People. The rehearsal model is free.
export SIMMIS_START_CREDIT="${SIMMIS_START_CREDIT-100}"
export SIMMIS_START_ALLOWANCE="${SIMMIS_START_ALLOWANCE-10}"
# Speech becomes text on this computer when faster-whisper is installed. Set
# DVERGR_WHISPER_SCRIPT to another program, or to nothing to turn it off.
if [[ -z ${DVERGR_WHISPER_SCRIPT+set} ]] && "${DVERGR_WHISPER_PYTHON:-python3}" -c 'import importlib.util, sys; sys.exit(not importlib.util.find_spec("faster_whisper"))' 2>/dev/null; then
  export DVERGR_WHISPER_SCRIPT="$PWD/scripts/transcribe.py"
fi
export DVERGR_HOME="$root/home"
export DVERGR_CONFIG="$PWD/desktop/dvergr.edn"
if [[ ${1:-} == --repl ]]; then
  test -s desktop/target/watch/js/app.js && test -s desktop/base.css || {
    echo "Start scripts/build.sh watch first." >&2
    exit 1
  }
  cd desktop
  exec clojure -J-Xmx${SIMMIS_HEAP:-3g} -M:server:test:dev${SIMMIS_MACHINES:+:machines}${mail_classpath}${SIMMIS_DIAGNOSTICS_DIR:+:diagnostics} -m is.simm.desktop.dev "$root" "${SIMMIS_DESKTOP_PORT:-47295}"
fi
if [[ ${1:-} != --built ]]; then
  ./scripts/build.sh
fi
test -s desktop/target/js/app.js && test -s desktop/base.css || { echo "Build the desktop first." >&2; exit 1; }
echo "Sign in with the account in $root/account.edn"
cd desktop
exec clojure -J-Xmx${SIMMIS_HEAP:-3g} -J-XX:ActiveProcessorCount=${SIMMIS_PROCESSORS:-4} -M:server${SIMMIS_MACHINES:+:machines}${mail_classpath}${SIMMIS_DIAGNOSTICS_DIR:+:diagnostics} -m is.simm.desktop.server "$root" "${SIMMIS_DESKTOP_PORT:-47295}"
