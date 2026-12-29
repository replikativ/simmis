#!/bin/sh
# The part of add-image.sh inside of the container, with the rights of the server: the files of an image come
# on the input, the second argument is what Docker says about it, in base64.
set -eu
name=$1 store=/data/images
case "$name" in ''|-*|*[!a-z0-9-]*) echo "The name of an image has small letters, digits and -" >&2; exit 2 ;; esac
[ ${#name} -le 40 ] || { echo "The name of an image has at most 40 letters" >&2; exit 2; }
mkdir -p $store/.files
new=$(mktemp -d "$store/.new-XXXXXX")
trap 'rm -rf "$new"' EXIT
trap 'exit 1' INT TERM
mkdir "$new/root"
echo "Unpacking"
# Each sandbox has devices of its own
tar -x -p --same-owner --numeric-owner --anchored --exclude='dev/*' -C "$new/root"
echo "$2" | base64 -d >"$new/image.json"
cd "$new/root"
[ -L usr/bin/python3 ] || [ -e usr/bin/python3 ] || [ -L usr/local/bin/python3 ] || [ -e usr/local/bin/python3 ] \
  || { echo "The image needs python3 in /usr/bin or /usr/local/bin. Simmis starts programs with it." >&2; exit 1; }
mkdir -p etc home
if [ -L etc ] || [ -L home ]; then echo "/etc and /home of the image must be directories" >&2; exit 1; fi
# Docker writes the names of the computer only when it starts one
rm -f etc/hosts
printf '127.0.0.1 localhost\n::1 localhost\n' >etc/hosts
# Programs run as nobody, and the files of a Memory have a place below /home. What they write stays in their sandbox.
chmod 777 . home
cd /
chmod 755 "$new"
exec 9>$store/.lock; flock 9
files=$store/.files/$name-${new##*-}
mv "$new" "$files"
ln -s ".files/${files##*/}" "$store/.link"
mv -T "$store/.link" "$store/$name"
