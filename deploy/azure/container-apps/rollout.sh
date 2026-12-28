#!/usr/bin/env bash
set -euo pipefail
# Rolls the reference venue (covia#752) onto an image already in its ACR, onto
# a whole app spec, or restarts it unchanged:
#
#   rollout.sh coviaref.azurecr.io/covia-ref:<commit>-<base-image>
#   rollout.sh --yaml <app-spec.json>
#   rollout.sh
#
# Stop, update, start: Container Apps starts a new replica before stopping the
# old one, but the venue's Etch store takes a file lock on its Azure Files
# share, so the new replica could never open it. Stopping first costs about a
# minute of downtime. Starting a revision also re-reads its Key Vault secrets.
#
# An update can start the old revision again beside the new one, which then
# can't open the store. So any revision but the new one is stopped again while
# waiting, and success needs the new revision's own replica to be ready: the
# public address alone may be answered by the old one.
# Used by setup.sh and by .github/workflows/deploy-azure.yml.

RG="${RG:-covia-ref-rg}"
APP="${APP:-covia-ref-venue}"
IMAGE=""; SPEC=""
case "${1:-}" in
  --yaml) SPEC="${2:?--yaml needs a file}" ;;
  *) IMAGE="${1:-}" ;;
esac

active_revisions() {
  az containerapp revision list -g "$RG" -n "$APP" --query "[?properties.active].name" -o tsv
}

for rev in $(active_revisions); do
  az containerapp revision deactivate -g "$RG" -n "$APP" --revision "$rev" --output none
done
for _ in $(seq 1 60); do
  [ "$(az containerapp replica list -g "$RG" -n "$APP" --query 'length(@)' -o tsv 2>/dev/null)" = "0" ] && break
  sleep 5
done
if [ -n "$SPEC" ]; then
  az containerapp update -g "$RG" -n "$APP" --yaml "$SPEC" --output none
elif [ -n "$IMAGE" ]; then
  az containerapp update -g "$RG" -n "$APP" --image "$IMAGE" --output none
fi
REVISION="$(az containerapp show -g "$RG" -n "$APP" --query properties.latestRevisionName -o tsv)"
FQDN="$(az containerapp show -g "$RG" -n "$APP" --query properties.configuration.ingress.fqdn -o tsv)"

deadline=$((SECONDS + 300))
while [ "$SECONDS" -lt "$deadline" ]; do
  # Azure may be changing the same revisions, so a call that fails here is
  # tried again on the next round.
  active="$(active_revisions)" || active=""
  others=0
  for rev in $active; do
    [ "$rev" = "$REVISION" ] && continue
    others=1
    echo "Stopping $rev, which is active beside $REVISION"
    az containerapp revision deactivate -g "$RG" -n "$APP" --revision "$rev" --output none || true
  done
  if ! grep -qxF "$REVISION" <<<"$active"; then
    az containerapp revision activate -g "$RG" -n "$APP" --revision "$REVISION" --output none || true
  elif [ "$others" = 0 ]; then
    ready="$(az containerapp replica list -g "$RG" -n "$APP" --revision "$REVISION" \
      --query "length([?properties.containers[0].ready])" -o tsv 2>/dev/null)" || ready=0
    if [ "${ready:-0}" -gt 0 ] && curl -fsS -m 10 "https://$FQDN/api/v1/status" >/dev/null 2>&1; then
      echo "Venue up on revision $REVISION"
      exit 0
    fi
  fi
  sleep 5
done
echo "Venue did not come up on revision $REVISION within 5 minutes" >&2
exit 1
