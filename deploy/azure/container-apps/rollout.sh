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
# Used by setup.sh and by .github/workflows/deploy-azure.yml.

RG="${RG:-covia-ref-rg}"
APP="${APP:-covia-ref-venue}"
IMAGE=""; SPEC=""
case "${1:-}" in
  --yaml) SPEC="${2:?--yaml needs a file}" ;;
  *) IMAGE="${1:-}" ;;
esac

for rev in $(az containerapp revision list -g "$RG" -n "$APP" --query "[?properties.active].name" -o tsv); do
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
az containerapp revision activate -g "$RG" -n "$APP" --revision "$REVISION" --output none

FQDN="$(az containerapp show -g "$RG" -n "$APP" --query properties.configuration.ingress.fqdn -o tsv)"
for _ in $(seq 1 60); do
  if curl -fsS -m 10 "https://$FQDN/api/v1/status" >/dev/null 2>&1; then
    echo "Venue up on revision $REVISION"
    exit 0
  fi
  sleep 5
done
echo "Venue did not come up on revision $REVISION within 5 minutes" >&2
exit 1
