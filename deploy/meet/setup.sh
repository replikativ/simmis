#!/bin/sh
# Make the secrets for calls: ./setup.sh https://meet.example.com 203.0.113.7 [transcription,recording [https://simmis.example.com]]
# The first address is that of the calls, then the public one of this computer, last the one of the Simmis that shows live what is said. Writes .env, and simmis.env with what belongs into the .env of Simmis.
set -eu
cd "$(dirname "$0")"
case "${1:-}" in https://?*) ;; *) sed -n 2,3p "$0" >&2; exit 2 ;; esac
[ -n "${2:-}" ] || { sed -n 2,3p "$0" >&2; exit 2; }
case "${4:-https://none}" in https://?*) ;; *) sed -n 2,3p "$0" >&2; exit 2 ;; esac
[ ! -e .env ] || { echo "There is an .env already. Change it by hand, or remove it for new secrets." >&2; exit 1; }
with() { case ",${profiles}," in *",$1,"*) echo "${2:-1}" ;; esac; }
profiles=${3:-}
umask 077
secret() { openssl rand -hex 32; }
invitations=$(secret)
cat >.env <<END
MEET_URL=${1%/}
MEET_IP=$2
COMPOSE_PROFILES=$profiles
MEET_TRANSCRIPTION=$(with transcription)
MEET_RECORDING=$(with recording)
MEET_INVITATION_SECRET=$invitations
MEET_JICOFO_PASSWORD=$(secret)
MEET_JVB_PASSWORD=$(secret)
MEET_JIGASI_PASSWORD=$(secret)
MEET_TRANSCRIBER_PASSWORD=$(secret)
MEET_JIBRI_PASSWORD=$(secret)
MEET_RECORDER_PASSWORD=$(secret)
END
cat >simmis.env <<END
SIMMIS_JITSI_URL=${1%/}
SIMMIS_JITSI_APP_ID=simmis
SIMMIS_JITSI_JWT_SECRET=$invitations
SIMMIS_TRANSCRIPTS_DIR=$(with transcription /transcripts)
SIMMIS_RECORDINGS_DIR=$(with recording /recordings)
SIMMIS_SPEECH_URL=$(with transcription ws://speech:8000)
END
# The transcriber cannot send a header, so its secret is in the address
cat >transcriber.properties <<END
org.jitsi.jigasi.transcription.SAVE_JSON=true
org.jitsi.jigasi.transcription.SAVE_TXT=false
END
if [ -n "${4:-}" ]; then
  speech=$(secret)
  echo "org.jitsi.jigasi.transcription.SEND_JSON_REMOTE_URLS=${4%/}/calls/speech/$speech" >>transcriber.properties
  echo "SIMMIS_CALL_SPEECH_SECRET=$speech" >>simmis.env
fi
# Read by the user of the transcriber
chmod 644 transcriber.properties
# The transcriber, the speech program and the recorder write there with users of their own. Other people of this computer have no way in.
chmod 700 .
mkdir -p transcripts models recordings
chmod 1777 transcripts models
# Simmis deletes what it took from there
chmod 777 recordings
echo "Wrote .env and simmis.env. Next: docker compose up -d"
