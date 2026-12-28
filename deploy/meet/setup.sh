#!/bin/sh
# Make the secrets for calls: ./setup.sh https://meet.example.com 203.0.113.7 [transcription]
# The address is the public one of this computer. Writes .env, and simmis.env with what belongs into the .env of Simmis.
set -eu
cd "$(dirname "$0")"
case "${1:-}" in https://?*) ;; *) sed -n 2,3p "$0" >&2; exit 2 ;; esac
[ -n "${2:-}" ] || { sed -n 2,3p "$0" >&2; exit 2; }
[ ! -e .env ] || { echo "There is an .env already. Change it by hand, or remove it for new secrets." >&2; exit 1; }
umask 077
secret() { openssl rand -hex 32; }
invitations=$(secret)
cat >.env <<END
MEET_URL=${1%/}
MEET_IP=$2
COMPOSE_PROFILES=${3:-}
MEET_INVITATION_SECRET=$invitations
MEET_JICOFO_PASSWORD=$(secret)
MEET_JVB_PASSWORD=$(secret)
MEET_JIGASI_PASSWORD=$(secret)
MEET_TRANSCRIBER_PASSWORD=$(secret)
END
cat >simmis.env <<END
SIMMIS_JITSI_URL=${1%/}
SIMMIS_JITSI_APP_ID=simmis
SIMMIS_JITSI_JWT_SECRET=$invitations
END
# The transcriber and the speech program write there with users of their own. Other people of this computer have no way in.
chmod 700 .
mkdir -p transcripts models
chmod 1777 transcripts models
echo "Wrote .env and simmis.env. Next: docker compose up -d"
