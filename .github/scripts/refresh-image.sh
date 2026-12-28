#!/usr/bin/env bash
set -euo pipefail
# Rebuilds a published venue image on another Java base image, keeping its
# covia.jar byte for byte. Used by .github/workflows/refresh-docker.yml.
#
#   refresh-image.sh <image@digest> <commit> <source-dir> <dockerfile>
#
# <source-dir> is a checkout of <commit>, whose own Dockerfile is used with the
# FROM line of <dockerfile>. The new image is started and must answer before
# the script succeeds; it is tagged locally, not pushed.

PUBLISHED="${1:?image@digest}"; COMMIT="${2:?commit}"; SOURCE="${3:?source dir}"
FROM=$(grep '^FROM ' "${4:?dockerfile}")
[ "$(wc -l <<<"$FROM")" = 1 ] && [[ "$FROM" =~ @sha256:[0-9a-f]{64}$ ]] || {
  echo "$4 must have one FROM line, pinned by digest" >&2; exit 1; }
[ "$(grep -c '^FROM ' "$SOURCE/Dockerfile")" = 1 ] || {
  echo "The Dockerfile of $COMMIT must have one FROM line" >&2; exit 1; }

java_version() {
  docker run --rm --entrypoint sh "$1" -c '. "$JAVA_HOME/release"; echo "$JAVA_VERSION"'
}
jar_sum() {
  docker run --rm --entrypoint sha256sum "$1" /app/covia.jar | cut -d' ' -f1
}

docker pull -q "$PUBLISHED"
label=$(docker image inspect "$PUBLISHED" --format '{{index .Config.Labels "org.opencontainers.image.revision"}}')
[ "$label" = "$COMMIT" ] || { echo "$PUBLISHED was built from $label, not $COMMIT" >&2; exit 1; }

mkdir -p "$SOURCE/venue/target"
copy=$(docker create "$PUBLISHED")
docker cp "$copy:/app/covia.jar" "$SOURCE/venue/target/covia.jar"
docker rm "$copy" >/dev/null

sed -i "s|^FROM .*|$FROM|" "$SOURCE/Dockerfile"
docker build --label "org.opencontainers.image.revision=$COMMIT" -t covia-refresh "$SOURCE"

[ "$(jar_sum covia-refresh)" = "$(jar_sum "$PUBLISHED")" ] || {
  echo "The new image's covia.jar differs from the published one" >&2; exit 1; }

venue=$(docker run -d covia-refresh)
trap 'docker rm -f "$venue" >/dev/null' EXIT
for i in $(seq 1 60); do
  docker exec "$venue" curl -fsS -m 5 http://localhost:8080/api/v1/status >/dev/null 2>&1 && break
  [ "$i" -lt 60 ] || { docker logs "$venue"; echo "The new image did not start" >&2; exit 1; }
  sleep 2
done

before=$(java_version "$PUBLISHED"); after=$(java_version covia-refresh)
IMAGE="ghcr.io/covia-ai/covia:${COMMIT:0:7}-java$after"
docker tag covia-refresh "$IMAGE"
echo "Java $before -> $after, covia.jar of ${COMMIT:0:12} unchanged: $IMAGE" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"
echo "image=$IMAGE" >> "${GITHUB_OUTPUT:-/dev/null}"
