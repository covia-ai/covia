#!/usr/bin/env bash
set -euo pipefail
# Runs the demo workflow (demo/demo.mjs) against the Azure reference venue.
# Reads endpoints and keys from the deployment; needs az, node 18+ and npm.
# The demo user's seed is created once and kept in Key Vault, so reruns act
# as the same user.

RG="${RG:-covia-ref-rg}"
KV="${KV:-covia-ref-kv}"
AOAI="${AOAI:-covia-aoai}"
AOAI_DEPLOYMENT="${AOAI_DEPLOYMENT:-gpt-5.4-mini}"
SAFETY="${SAFETY:-covia-ref-safety}"
AFD="covia-ref-fd"
AFD_ENDPOINT="${AFD_ENDPOINT:-covia-ref}"
HERE="$(cd "$(dirname "$0")" && pwd)"

kv_get() { az keyvault secret show --vault-name "$KV" -n "$1" --query value -o tsv 2>/dev/null || true; }
if [ -z "$(kv_get demo-user-seed)" ]; then
  az keyvault secret set --vault-name "$KV" -n demo-user-seed --value "$(openssl rand -hex 32)" --output none
fi

VENUE_URL="https://$(az afd endpoint show -g "$RG" --profile-name "$AFD" --endpoint-name "$AFD_ENDPOINT" --query hostName -o tsv)"
DEMO_SEED="$(kv_get demo-user-seed)"
AOAI_URL="$(az cognitiveservices account show -g "$RG" -n "$AOAI" --query properties.endpoint -o tsv)openai/v1/"
AOAI_KEY="$(kv_get azure-openai-api-key)"
SAFETY_URL="$(az cognitiveservices account show -g "$RG" -n "$SAFETY" --query properties.endpoint -o tsv)"
SAFETY_KEY="$(kv_get content-safety-key)"
export VENUE_URL DEMO_SEED AOAI_URL AOAI_DEPLOYMENT AOAI_KEY SAFETY_URL SAFETY_KEY

cd "$HERE/demo"
[ -d node_modules ] || npm install --silent --no-audit --no-fund
node demo.mjs
