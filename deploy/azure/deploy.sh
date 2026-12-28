#!/usr/bin/env bash
# venue-4 (Azure) deploy, run on the VM as root by deploy-azure.yml through
# az vm run-command (security#12): GitHub Actions signs in as the
# covia-deploy-venue-4 managed identity over OIDC, so there is no SSH and no
# stored key. Pulls the published image and (re)starts the container; exits
# non-zero if the venue does not come up healthy.

set -euo pipefail
if [[ ! "${DEPLOY_IMAGE:-}" =~ ^ghcr.io/covia-ai/covia@sha256:[0-9a-f]{64}$ ]]; then
  echo "::error::DEPLOY_IMAGE must name the published image by digest"
  exit 1
fi

# Remove the Covia images no container uses, before the pull so that a full
# disk can't stop the deploy that would clear it. Docker refuses, without
# --force, to remove an image a container uses, so the one running now stays
# until the next deploy, to go back to. (`docker image prune -f` removes none of
# them where Docker uses the containerd image store.) Nothing else is removed:
# no other image, no container, no volume, no venue's store or its backups.
# What it can't remove never stops the deploy.
for image in $(docker image ls -aq --no-trunc ghcr.io/covia-ai/covia | sort -u); do
  if docker image rm "$image" > /dev/null 2>&1; then
    echo "removed unused image $image"
  else
    echo "kept image $image"
  fi
done

# Pull the selected image (public on GHCR: no login needed). Pull with an empty
# client config: the old SSH deploys left expired GHCR logins in root's and
# azureuser's ~/.docker/config.json, and the registry denies those rather
# than falling back to an anonymous pull. Stop here if the pull fails, or the
# old image would be restarted behind a green deploy.
if ! DOCKER_CONFIG=$(mktemp -d) docker pull "$DEPLOY_IMAGE"; then
  echo "::error::docker pull failed — deploy stopped, running container left as is"
  exit 1
fi

# Ensure config exists (venues array format)
mkdir -p /home/azureuser/covia-data
if [ ! -f /home/azureuser/covia-data/config.json ]; then
  cat > /home/azureuser/covia-data/config.json <<'CONF'
{
  "venues": [
    {
      "name": "Covia Venue 4 (Test)",
      "hostname": "venue-4.covia.ai",
      "store": "/data/venue.etch",
      "trustedProxies": ["loopback", "172.16.0.0/12"],
      "mcp": {}
    }
  ]
}
CONF
fi
# The venue sits behind nginx on this host and sees it through the
# Docker bridge: it must take the client address from X-Forwarded-For,
# or every caller shares one rate-limit bucket and one authentication
# budget (covia#539). It also keeps the security audit trail and
# the per-request access log, as JSON lines a log shipper can route
# on (security#10, venue/docs/CONFIG.md "Logging"). Reconcile the
# persisted config, leaving any operator-set value alone.
sudo python3 - <<'PY'
import json
from pathlib import Path

path = Path("/home/azureuser/covia-data/config.json")
config = json.loads(path.read_text(encoding="utf-8"))
config.setdefault("operations", {}).setdefault("log-format", "json")
for venue in config.get("venues", []):
    # venue-3 and venue-4 are test venues, not production (security#53,
    # decision D3): they take develop by pull request through qa. Their
    # status name gives their number and tier as venue-1 and venue-2 do.
    # Only the old defaults are replaced: a name set by an operator is kept.
    if venue.get("name") in ("Covia Venue (Azure)", "Covia Venue 4 (Dev)"):
        venue["name"] = "Covia Venue 4 (Test)"
    venue.setdefault("trustedProxies", ["loopback", "172.16.0.0/12"])
    logging = venue.setdefault("logging", {})
    logging.setdefault("audit", True)
    logging.setdefault("access", True)
temporary = path.with_suffix(".json.tmp")
temporary.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
temporary.replace(path)
PY
sudo chown -R 1001:1001 /home/azureuser/covia-data

# Stop and remove existing container
docker stop covia-venue 2>/dev/null || true

# Preserve the stopped store and its keys before the first history-v1 migration.
# Publish the backup directory only after a complete copy; retries never replace it.
backup=/home/azureuser/covia-before-history-v1
if [ ! -d "$backup" ]; then
  running=$(docker ps -q --filter name=^/covia-venue$) || exit 1
  if [ -n "$running" ]; then
    echo "::error::venue is still running; refusing an inconsistent migration backup"
    exit 1
  fi
  backup_tmp=$(mktemp -d "${backup}.XXXXXX") || exit 1
  if ! cp -a /home/azureuser/covia-data "$backup_tmp/data" || ! mv -T "$backup_tmp" "$backup"; then
    echo "::error::migration backup failed; new venue has not been started"
    exit 1
  fi
  echo "Pre-migration store and keys saved at $backup"
fi
docker rm covia-venue 2>/dev/null || true

# Run new container. The image's ENTRYPOINT already invokes java and
# forwards CMD as arguments to MainVenue (see Dockerfile) — CMD must
# be just the config path, not a full java command line, or the
# entrypoint double-invokes java and MainVenue receives "java" as
# its config path instead of the real one.
#
# Publish on loopback only: nginx terminates TLS and proxies to
# 127.0.0.1:8080. A bare -p 8080:8080 binds 0.0.0.0, and Docker's
# iptables rules bypass host firewalls such as ufw.
#
# Rotate the json-file container log (Docker's default is unbounded):
# at most 5 x 50 MB before the oldest is dropped.
docker run -d \
  --name covia-venue \
  --stop-timeout 30 \
  -p 127.0.0.1:8080:8080 \
  -v /home/azureuser/covia-data:/data \
  -e JAVA_OPTS="-Xmx2g -XX:+UseContainerSupport -XX:+UseG1GC -XX:+UseStringDeduplication -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom -Dfile.encoding=UTF-8" \
  --log-opt max-size=50m \
  --log-opt max-file=5 \
  --restart unless-stopped \
  --health-cmd='curl -f --max-time 3 http://localhost:8080/' \
  --health-interval=30s \
  --health-timeout=5s \
  --health-start-period=15s \
  --health-retries=3 \
  "$DEPLOY_IMAGE" \
  /data/config.json

# Wait for the health check to settle; fail the deploy rather than
# leaving a crash-looping container behind a green checkmark.
status="starting"
# Cover the full health window: 15s start period + three 30s
# intervals + check time, with a final boundary inspection.
for i in $(seq 1 25); do
  status=$(docker inspect --format='{{.State.Health.Status}}' covia-venue 2>/dev/null || echo "unknown")
  echo "Health status: $status"
  [ "$status" = "healthy" ] && break
  [ "$status" = "unhealthy" ] && break
  if [ "$i" -lt 25 ]; then sleep 5; fi
done
if [ "$status" != "healthy" ]; then
  echo "::error::covia-venue did not become healthy — deploy failed"
  # run-command keeps only the last 4 KB of output, so keep this short
  docker logs --tail 30 covia-venue
  exit 1
fi
