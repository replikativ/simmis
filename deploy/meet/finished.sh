#!/bin/sh
# The recorder calls this with the directory of a recording that is complete. Simmis has another user, and deletes
# the directory once the video is in the room's Memory.
set -eu
chmod -R a+rwX "$1"
touch "$1/finished"
