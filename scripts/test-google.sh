#!/usr/bin/env bash
# Run after building the desktop. The surrogate is bound to loopback.
set -euo pipefail
cd "$(dirname "$0")/../desktop"
work=$(mktemp -d)
cleanup() {
  if [[ -n ${server:-} ]]; then
    kill "$server" 2>/dev/null || true
    wait "$server" || true
  fi
  rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

# Use the emulator's lockfile, including wheel hashes. No Python in the desktop.
commit=85eeffe821601b6c715ee190cbd6ccba991ff5ed
curl -fsSL --retry 3 "https://codeload.github.com/girish-m-s/gmail-mock/tar.gz/$commit" -o "$work/mock.tar.gz"
echo "22ebaf6fa61e6249276afe543938425f06ba78a43b6572308977ea32a4c4770d  $work/mock.tar.gz" | sha256sum -c -
tar -xzf "$work/mock.tar.gz" -C "$work" --strip-components=1
uv sync --project "$work" --frozen --no-dev --no-install-project --python 3.13
npm ci --prefix test/workspace --ignore-scripts --prefer-offline --no-audit --no-fund
unset PUBSUB_EMULATOR_HOST
coproc GMAIL {
  PYTHONPATH="$work/src" exec "$work/.venv/bin/python" -m gmail_mock --http-port 0 \
    --seed test/gmail.json --log-level warning 2>&1
}
server=$GMAIL_PID
read -r -t 30 ready <&"${GMAIL[0]}"
[[ $ready =~ http://127\.0\.0\.1:([0-9]+)$ ]] || { echo "$ready" >&2; exit 1; }
port=${BASH_REMATCH[1]}
export DVERGR_HOME="$work/home" CLJ_CONFIG="$work/clj"
clojure -J-Xmx3g -J-XX:ActiveProcessorCount=4 -J-XX:TieredStopAtLevel=1 \
  -M:server:mail:test -m is.simm.desktop.google-test "$port"
