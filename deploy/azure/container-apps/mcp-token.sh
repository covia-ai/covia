#!/usr/bin/env bash
set -euo pipefail
# Makes (or rotates) an MCP access token for the demo user and prints the
# `claude mcp add` command that uses it (demo/token.mjs). Run demo.sh first:
# it registers o/screened-note and o/recent-notes, the token's two tools.
# Needs az (with Key Vault read access), node 18+ and npm.
# The bearer acts as the demo user: send it privately.

RG="${RG:-covia-ref-rg}"
KV="${KV:-covia-ref-kv}"
AFD="covia-ref-fd"
AFD_ENDPOINT="${AFD_ENDPOINT:-covia-ref}"
HERE="$(cd "$(dirname "$0")" && pwd)"

VENUE_URL="https://$(az afd endpoint show -g "$RG" --profile-name "$AFD" --endpoint-name "$AFD_ENDPOINT" --query hostName -o tsv)"
DEMO_SEED="$(az keyvault secret show --vault-name "$KV" -n demo-user-seed --query value -o tsv)"
export VENUE_URL DEMO_SEED

cd "$HERE/demo"
[ -d node_modules ] || npm install --silent --no-audit --no-fund
node token.mjs
