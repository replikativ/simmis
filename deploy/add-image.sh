#!/bin/sh
# Give the rooms of this server the programs of an image: deploy/add-image.sh NAME [DOCKER-IMAGE]
# Without the second it builds deploy/images/NAME. See doc/deploy.md.
set -eu
cd "$(dirname "$0")/.."
name=${1:-} image=${2:-}
[ -n "$name" ] || { echo "usage: add-image.sh NAME [DOCKER-IMAGE], such as: $(ls deploy/images | tr '\n' ' ')" >&2; exit 2; }
if [ -z "$image" ]; then
  image=simmis-image-$name
  docker build -t "$image" "deploy/images/$name"
fi
container=$(docker create "$image" true)
trap 'docker rm "$container" >/dev/null' EXIT
about=$(docker image inspect --format '{{json .}}' "$image" | base64 | tr -d '\n')
docker export "$container" | docker compose run --rm -T --no-deps simmis deploy/unpack-image.sh "$name" "$about"
echo "Added $name. Rooms can choose it after: docker compose restart simmis"
