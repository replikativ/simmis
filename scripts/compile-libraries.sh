#!/usr/bin/env bash
# Compile the libraries of the server once. Clojure otherwise does it at every start, for more than a minute.
# For computers that start it often with the same dependencies, such as CI. After a change of them, run it again.
# usage: compile-libraries.sh FOLDER, and then name the folder in ~/.clojure/deps.edn:
#   {:deps {simmis/libraries {:local/root "FOLDER"}}}
set -euo pipefail
mkdir -p "$1"
folder=$(realpath "$1")
cd "$(dirname "$0")/../desktop"
rm -rf "$folder/classes"
mkdir "$folder/classes"
echo '{:paths ["classes"]}' >"$folder/deps.edn"
SIMMIS_CLASSES="$folder/classes" clojure -J-Xss4m -Sdeps "{:deps {simmis/libraries {:local/root \"$folder\"}}}" -M:server -e "
  (binding [*compile-path* (System/getenv \"SIMMIS_CLASSES\")] (compile 'is.simm.desktop.server))
  (shutdown-agents)
  (System/exit 0)"
# What is in this repository keeps changing, and is read from its sources.
find "$folder/classes/is/simm" -mindepth 1 -maxdepth 1 ! -name partial_cps -exec rm -r {} +
