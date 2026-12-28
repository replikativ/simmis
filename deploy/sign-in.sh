#!/bin/sh
# Let agents use a subscription: docker compose run --rm simmis deploy/sign-in.sh claude
# It shows an address to open in a browser. The login stays in the volume.
set -eu
case "${1:-}" in
  # Simmis asks its models through this program. Run it again for a newer version.
  claude) npm install --silent --global --prefix /data/tools --cache /tmp/npm @anthropic-ai/claude-code
          claude auth login ;;
  # Simmis needs only the login of this one
  codex) npm exec --silent --yes --cache /tmp/npm @openai/codex -- -c 'cli_auth_credentials_store="file"' login --device-auth ;;
  *) echo "usage: sign-in.sh claude|codex" >&2; exit 2 ;;
esac
