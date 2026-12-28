#!/usr/bin/env bash
# Compile the libraries once. Clojure otherwise does it at every start, for more than a minute.
# For computers that start Simmis often with the same dependencies, such as CI. Run it again when they change.
# usage: compile-libraries.sh FOLDER server|runtime
# `server` is for what runs in desktop with :server, `runtime` for the tests in runtime. Their versions differ.
# Then start them with CLJ_CONFIG=FOLDER.
set -euo pipefail
case "${2:-}" in
  server) module=desktop aliases=-M:server compile="(compile 'is.simm.desktop.server)" ;;
  runtime) module=runtime aliases=-M:test compile="(compile 'is.simm.desktop.suite) (run! compile ((resolve 'is.simm.desktop.suite/namespaces)))" ;;
  *) sed -n '2,6s/^# //p' "$0" >&2; exit 2 ;;
esac
mkdir -p "$1"
folder=$(realpath "$1")
cd "$(dirname "$0")/../$module"
rm -rf "$folder/deps.edn" "$folder/libraries"
mkdir -p "$folder/libraries/classes"
echo '{:paths ["classes"]}' >"$folder/libraries/deps.edn"
settings="{:deps {simmis/libraries {:local/root \"$folder/libraries\"}}}"
SIMMIS_CLASSES="$folder/libraries/classes" clojure -J-Xss4m -Sdeps "$settings" "$aliases" -e "
  (binding [*compile-path* (System/getenv \"SIMMIS_CLASSES\")] $compile)
  (shutdown-agents)
  (System/exit 0)"
# What is in this repository keeps changing, and is read from its sources.
find "$folder/libraries/classes/is/simm" -mindepth 1 -maxdepth 1 ! -name partial_cps -exec rm -r {} +
rm -rf "$folder/libraries/classes/simmis"
echo "$settings" >"$folder/deps.edn"
