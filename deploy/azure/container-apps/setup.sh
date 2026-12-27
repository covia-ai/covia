#!/usr/bin/env bash
set -euo pipefail

###############################################################################
# Covia Venue — Azure reference deployment (covia#752)
#
# Runs the venue on Azure Container Apps behind Azure Front Door, with each
# supporting service doing one job:
#
#   Container Apps        the venue, from the published image (+ SQL module)
#   Container Registry    that image, built here by ACR Tasks
#   Key Vault             venue config (with its seed), store key, provider keys
#   Storage (Azure Files) the venue's persistent store (/data)
#   Azure OpenAI          model operations (langchain:openai, covia#749)
#   Log Analytics         container logs
#   Application Insights  request traces (Java agent in the image)
#   PostgreSQL Flexible   data operations through the covia-sql module
#   AI Content Safety     Prompt Shields, as an HTTP operation (demo)
#   Front Door            TLS and the public endpoint, /mcp included
#
# Idempotent: every step checks what already exists. Rerun it after a new
# venue image is published to rebuild the image and roll the app onto it; a
# rerun restarts the venue (stop, then start: about a minute of downtime).
#
# Prerequisites: az CLI (logged in, Owner or Contributor + User Access
# Administrator on the subscription), python3, curl, openssl.
#
# Usage:
#   BUDGET_EMAILS="ops@example.com,other@example.com" ./setup.sh   # first run
#   ./setup.sh                                                      # later runs
###############################################################################

# ── Configuration (override with environment variables) ─────────────────────
RG="${RG:-covia-ref-rg}"
LOCATION="${LOCATION:-centralindia}"       # beside venue-4
AI_LOCATION="${AI_LOCATION:-southindia}"   # Azure OpenAI and Content Safety
                                           # are not offered in centralindia
ACR="${ACR:-coviaref}"                     # globally unique, alphanumeric
KV="${KV:-covia-ref-kv}"                   # globally unique
STORAGE="${STORAGE:-coviarefdata}"         # globally unique, lowercase
SHARE="venue-data"
PG="${PG:-covia-ref-pg}"                   # globally unique
PG_LOCATION="${PG_LOCATION:-eastasia}"     # Burstable is closed to new servers
                                           # in centralindia and southindia
PG_TIER="${PG_TIER:-Burstable}"
PG_SKU="${PG_SKU:-Standard_B1ms}"
POSTGRES="${POSTGRES:-on}"                 # off: no server, no azure_pg database
                                           # (Burstable needs enabling on some
                                           # subscriptions, see the README)
PG_DB="covia"
PG_ADMIN="coviaadmin"
AOAI="${AOAI:-covia-aoai}"                 # globally unique (custom domain)
AOAI_DEPLOYMENT="gpt-5.4-mini"
AOAI_MODEL="gpt-5.4-mini"
AOAI_MODEL_VERSION="2026-03-17"
AOAI_SKU="DataZoneStandard"                # the SKU this subscription has quota for
SAFETY="${SAFETY:-covia-ref-safety}"       # globally unique (custom domain)
LAW="covia-ref-logs"
APPI="covia-ref-appi"
IDENTITY="covia-ref-id"
ACA_ENV="covia-ref-env"
APP="covia-ref-venue"
AFD="covia-ref-fd"
AFD_ENDPOINT="${AFD_ENDPOINT:-covia-ref}"
IMAGE_REPO="covia-ai/covia"                # on ghcr.io
IMAGE_TAG="${IMAGE_TAG:-latest}"           # latest = the qa tier, as venue-4
MODULE_RELEASE="${MODULE_RELEASE:-latest-snapshot}"  # release with the matching SQL module
BUDGET_AMOUNT="${BUDGET_AMOUNT:-100}"      # USD per month, resource group only
BUDGET_EMAILS="${BUDGET_EMAILS:-}"        # alert recipients, comma-separated; empty
                                           # keeps the budget as it is (first run: required)
# The GitHub OIDC identity deploy-azure.yml signs in as: it pushes images to
# ACR and rolls the app (step 14). Leave DEPLOY_IDENTITY empty to skip.
DEPLOY_IDENTITY="${DEPLOY_IDENTITY-covia-deploy-venue-4}"
DEPLOY_IDENTITY_RG="${DEPLOY_IDENTITY_RG:-covia-venue-rg}"
# ─────────────────────────────────────────────────────────────────────────────

HERE="$(cd "$(dirname "$0")" && pwd)"
SUB="$(az account show --query id -o tsv)"
ME="$(az ad signed-in-user show --query id -o tsv)"
RG_ID="/subscriptions/$SUB/resourceGroups/$RG"

exists() { "$@" >/dev/null 2>&1; }

# Role assignments are idempotent here: create fails if one already exists.
assign() { # <assignee-object-id> <principal-type> <role> <scope>
  local n
  n="$(az role assignment list --assignee "$1" --role "$3" --scope "$4" --query 'length(@)' -o tsv)"
  if [ "$n" = "0" ]; then
    az role assignment create --assignee-object-id "$1" --assignee-principal-type "$2" \
      --role "$3" --scope "$4" --output none
  fi
}

# Key Vault data-plane roles take a minute or two to apply after assignment.
kv_set() { # <name> <value>
  for _ in $(seq 1 30); do
    if az keyvault secret set --vault-name "$KV" -n "$1" --value "$2" --output none 2>/dev/null; then return 0; fi
    sleep 10
  done
  echo "Could not write secret $1 to $KV" >&2; return 1
}
kv_get() { az keyvault secret show --vault-name "$KV" -n "$1" --query value -o tsv 2>/dev/null || true; }
kv_ensure_random() { # <name> <openssl rand -hex bytes>: generated once, then kept
  if [ -z "$(kv_get "$1")" ]; then kv_set "$1" "$(openssl rand -hex "$2")"; fi
}

echo "=== 1/14  Resource group ==="
az group create -n "$RG" -l "$LOCATION" --tags purpose=covia-752 --output none

echo "=== 2/14  Log Analytics + Application Insights ==="
exists az monitor log-analytics workspace show -g "$RG" -n "$LAW" || \
  az monitor log-analytics workspace create -g "$RG" -n "$LAW" -l "$LOCATION" --retention-time 30 --output none
LAW_ID="$(az monitor log-analytics workspace show -g "$RG" -n "$LAW" --query id -o tsv)"
LAW_CUSTOMER_ID="$(az monitor log-analytics workspace show -g "$RG" -n "$LAW" --query customerId -o tsv)"
LAW_KEY="$(az monitor log-analytics workspace get-shared-keys -g "$RG" -n "$LAW" --query primarySharedKey -o tsv)"
exists az monitor app-insights component show -g "$RG" -a "$APPI" || \
  az monitor app-insights component create -g "$RG" -a "$APPI" -l "$LOCATION" --workspace "$LAW_ID" \
    --application-type web --output none
APPI_CONN="$(az monitor app-insights component show -g "$RG" -a "$APPI" --query connectionString -o tsv)"

echo "=== 3/14  Managed identity for the venue ==="
exists az identity show -g "$RG" -n "$IDENTITY" || az identity create -g "$RG" -n "$IDENTITY" -l "$LOCATION" --output none
ID_RES="$(az identity show -g "$RG" -n "$IDENTITY" --query id -o tsv)"
ID_PRINCIPAL="$(az identity show -g "$RG" -n "$IDENTITY" --query principalId -o tsv)"

echo "=== 4/14  Key Vault ==="
exists az keyvault show -g "$RG" -n "$KV" || \
  az keyvault create -g "$RG" -n "$KV" -l "$LOCATION" --enable-rbac-authorization true \
    --retention-days 7 --output none
KV_ID="$(az keyvault show -g "$RG" -n "$KV" --query id -o tsv)"
KV_URI="$(az keyvault show -g "$RG" -n "$KV" --query properties.vaultUri -o tsv)"
assign "$ME" User "Key Vault Secrets Officer" "$KV_ID"
assign "$ID_PRINCIPAL" ServicePrincipal "Key Vault Secrets User" "$KV_ID"
kv_ensure_random venue-seed 32        # venue identity (its did:key)
kv_ensure_random etch-key 32          # encrypted store key
kv_ensure_random pg-admin-password 24

echo "=== 5/14  Storage account + file share (venue data) ==="
exists az storage account show -g "$RG" -n "$STORAGE" || \
  az storage account create -g "$RG" -n "$STORAGE" -l "$LOCATION" --sku Standard_LRS --kind StorageV2 \
    --min-tls-version TLS1_2 --allow-blob-public-access false --output none
exists az storage share-rm show -g "$RG" --storage-account "$STORAGE" -n "$SHARE" || \
  az storage share-rm create -g "$RG" --storage-account "$STORAGE" -n "$SHARE" --quota 10 --output none
STORAGE_KEY="$(az storage account keys list -g "$RG" -n "$STORAGE" --query '[0].value' -o tsv)"

echo "=== 6/14  PostgreSQL Flexible Server ==="
PG_HOST=""
if [ "$POSTGRES" = "on" ]; then
  if ! exists az postgres flexible-server show -g "$RG" -n "$PG"; then
    az postgres flexible-server create -g "$RG" -n "$PG" -l "$PG_LOCATION" \
      --tier "$PG_TIER" --sku-name "$PG_SKU" --storage-size 32 --version 16 \
      --admin-user "$PG_ADMIN" --admin-password "$(kv_get pg-admin-password)" \
      --public-access 0.0.0.0 --backup-retention 7 --yes --output none
  fi
  exists az postgres flexible-server db show -g "$RG" -s "$PG" -n "$PG_DB" || \
    az postgres flexible-server db create -g "$RG" -s "$PG" -n "$PG_DB" --output none
  PG_HOST="$(az postgres flexible-server show -g "$RG" -n "$PG" --query fullyQualifiedDomainName -o tsv)"
else
  echo "  skipped (POSTGRES=off)"
fi

echo "=== 7/14  Azure OpenAI + Content Safety ==="
if ! exists az cognitiveservices account show -g "$RG" -n "$AOAI"; then
  az cognitiveservices account create -g "$RG" -n "$AOAI" -l "$AI_LOCATION" --kind OpenAI --sku S0 \
    --custom-domain "$AOAI" --yes --output none
fi
exists az cognitiveservices account deployment show -g "$RG" -n "$AOAI" --deployment-name "$AOAI_DEPLOYMENT" || \
  az cognitiveservices account deployment create -g "$RG" -n "$AOAI" --deployment-name "$AOAI_DEPLOYMENT" \
    --model-name "$AOAI_MODEL" --model-version "$AOAI_MODEL_VERSION" --model-format OpenAI \
    --sku-name "$AOAI_SKU" --sku-capacity 10 --output none
AOAI_URL="$(az cognitiveservices account show -g "$RG" -n "$AOAI" --query properties.endpoint -o tsv)openai/v1/"
if ! exists az cognitiveservices account show -g "$RG" -n "$SAFETY"; then
  az cognitiveservices account create -g "$RG" -n "$SAFETY" -l "$AI_LOCATION" --kind ContentSafety --sku S0 \
    --custom-domain "$SAFETY" --yes --output none
fi
SAFETY_URL="$(az cognitiveservices account show -g "$RG" -n "$SAFETY" --query properties.endpoint -o tsv)"
kv_set azure-openai-api-key "$(az cognitiveservices account keys list -g "$RG" -n "$AOAI" --query key1 -o tsv)"
kv_set content-safety-key "$(az cognitiveservices account keys list -g "$RG" -n "$SAFETY" --query key1 -o tsv)"

echo "=== 8/14  Container Registry + venue image ==="
exists az acr show -g "$RG" -n "$ACR" || \
  az acr create -g "$RG" -n "$ACR" -l "$LOCATION" --sku Basic --admin-enabled false --output none
ACR_ID="$(az acr show -g "$RG" -n "$ACR" --query id -o tsv)"
ACR_SERVER="$(az acr show -g "$RG" -n "$ACR" --query loginServer -o tsv)"
assign "$ID_PRINCIPAL" ServicePrincipal AcrPull "$ACR_ID"
# The base image by digest, and the SQL module from the release built from the
# same commit: a module must match the venue it loads into.
read -r BASE_DIGEST BASE_REVISION SQL_URL SQL_SHA256 < <(python3 "$HERE/resolve-image.py" "$IMAGE_REPO" "$IMAGE_TAG" "$MODULE_RELEASE")
# Named after the commit and the base image, as deploy-azure.yml does.
BASE_SHA256="${BASE_DIGEST##*:}"
IMAGE_NAME="covia-ref:${BASE_REVISION:0:12}-${BASE_SHA256:0:12}"
IMAGE="$ACR_SERVER/$IMAGE_NAME"
if ! exists az acr repository show -n "$ACR" --image "$IMAGE_NAME"; then
  az acr build -r "$ACR" -t "$IMAGE_NAME" \
    --build-arg "BASE_IMAGE=$BASE_DIGEST" --build-arg "SQL_MODULE_URL=$SQL_URL" \
    --build-arg "SQL_MODULE_SHA256=$SQL_SHA256" "$HERE" --output none
fi
echo "  image: $IMAGE (from $BASE_DIGEST)"

echo "=== 9/14  Front Door profile + endpoint ==="
exists az afd profile show -g "$RG" --profile-name "$AFD" || \
  az afd profile create -g "$RG" --profile-name "$AFD" --sku Standard_AzureFrontDoor \
    --origin-response-timeout-seconds 240 --output none
exists az afd endpoint show -g "$RG" --profile-name "$AFD" --endpoint-name "$AFD_ENDPOINT" || \
  az afd endpoint create -g "$RG" --profile-name "$AFD" --endpoint-name "$AFD_ENDPOINT" \
    --enabled-state Enabled --output none
HOST="$(az afd endpoint show -g "$RG" --profile-name "$AFD" --endpoint-name "$AFD_ENDPOINT" --query hostName -o tsv)"

echo "=== 10/14  Venue config (kept in Key Vault) ==="
# The image's venue reads its seed only inline, so the whole config is a
# secret, mounted into the container as a file. Everything else secret
# reaches the venue as environment variables from Key Vault.
#
# Requests reach the venue through Front Door and then the Container Apps
# proxy (100.100.0.0/16). Trusting both lets the venue take the client's own
# address from X-Forwarded-For for rate limiting and the authentication
# throttle; a caller that bypasses Front Door cannot forge it, because its own
# address is then the rightmost untrusted hop.
AFD_RANGES="$(az network list-service-tags -l "$LOCATION" \
  --query "values[?name=='AzureFrontDoor.Backend'].properties.addressPrefixes | [0]" -o json)"
OLD_CONFIG="$(kv_get venue-config)"
NEW_CONFIG="$(python3 - "$HOST" "$(kv_get venue-seed)" "$PG_HOST" "$PG_DB" "$PG_ADMIN" "$AFD_RANGES" <<'PY'
import json, sys
host, seed, pg_host, pg_db, pg_admin, afd_ranges = sys.argv[1:]
print(json.dumps({
  "operations": {"log-format": "json"},
  "venues": [{
    "name": "Covia Azure Reference Venue",
    "hostname": host,
    "baseUrl": f"https://{host}",
    "port": 8080,
    "bindAddress": "0.0.0.0",
    "trustedProxies": ["100.100.0.0/16"] + json.loads(afd_ranges),
    "seed": seed,
    "store": "/data/venue.etch",
    "etch": {"version": 3, "cipher": "aes-256-ctr", "encryptIndex": True,
             "key": {"env": "COVIA_ETCH_KEY"}},
    "users": {"autoCreate": True},
    "mcp": {},
    "modules": ["/app/modules/covia-sql-module.jar"],
    "adapters": {"sql": {"databases": {"azure_pg": {
      "url": f"jdbc:postgresql://{pg_host}:5432/{pg_db}?sslmode=require",
      "user": pg_admin,
      "password": "s/COVIA_PG_PASSWORD"
    }}}} if pg_host else {}
  }]
}, indent=2))
PY
)"
[ "$OLD_CONFIG" = "$NEW_CONFIG" ] || kv_set venue-config "$NEW_CONFIG"

echo "=== 11/14  Container Apps environment + venue app ==="
if ! exists az containerapp env show -g "$RG" -n "$ACA_ENV"; then
  az containerapp env create -g "$RG" -n "$ACA_ENV" -l "$LOCATION" \
    --logs-workspace-id "$LAW_CUSTOMER_ID" --logs-workspace-key "$LAW_KEY" --output none
fi
az containerapp env storage set -g "$RG" -n "$ACA_ENV" --storage-name "$SHARE" \
  --azure-file-account-name "$STORAGE" --azure-file-account-key "$STORAGE_KEY" \
  --azure-file-share-name "$SHARE" --access-mode ReadWrite --output none
ACA_ENV_ID="$(az containerapp env show -g "$RG" -n "$ACA_ENV" --query id -o tsv)"
APP_SPEC="$(mktemp)"; trap 'rm -f "$APP_SPEC"' EXIT
python3 - "$APP_SPEC" <<PY
import json, sys
kv = "$KV_URI".rstrip("/")
secret = lambda name: {"name": name, "keyVaultUrl": f"{kv}/secrets/{name}", "identity": "$ID_RES"}
json.dump({
  "location": "$LOCATION",
  "identity": {"type": "UserAssigned", "userAssignedIdentities": {"$ID_RES": {}}},
  "properties": {
    "environmentId": "$ACA_ENV_ID",
    "configuration": {
      "activeRevisionsMode": "Single",
      "ingress": {"external": True, "targetPort": 8080, "transport": "auto", "allowInsecure": False},
      "registries": [{"server": "$ACR_SERVER", "identity": "$ID_RES"}],
      "secrets": [secret(n) for n in ("venue-config", "etch-key", "pg-admin-password",
                                      "azure-openai-api-key", "content-safety-key")]
    },
    "template": {
      "containers": [{
        "name": "venue",
        "image": "$IMAGE",
        "args": ["/config/config.json"],
        "resources": {"cpu": 0.5, "memory": "1Gi"},
        "env": [
          {"name": "COVIA_ETCH_KEY", "secretRef": "etch-key"},
          {"name": "COVIA_PG_PASSWORD", "secretRef": "pg-admin-password"},
          {"name": "AZURE_OPENAI_API_KEY", "secretRef": "azure-openai-api-key"},
          {"name": "CONTENT_SAFETY_KEY", "secretRef": "content-safety-key"},
          {"name": "APPLICATIONINSIGHTS_CONNECTION_STRING", "value": "$APPI_CONN"},
          {"name": "OTEL_SERVICE_NAME", "value": "$APP"}
        ],
        "volumeMounts": [{"volumeName": "config", "mountPath": "/config"},
                         {"volumeName": "data", "mountPath": "/data"}],
        "probes": [{"type": "Startup", "httpGet": {"path": "/api/v1/status", "port": 8080},
                    "periodSeconds": 5, "failureThreshold": 36}]
      }],
      # One replica: the venue's Etch store has a single writer.
      "scale": {"minReplicas": 1, "maxReplicas": 1},
      "volumes": [
        {"name": "config", "storageType": "Secret",
         "secrets": [{"secretRef": "venue-config", "path": "config.json"}]},
        {"name": "data", "storageType": "AzureFile", "storageName": "$SHARE"}
      ]
    }
  }
}, open(sys.argv[1], "w"), indent=2)
PY
if exists az containerapp show -g "$RG" -n "$APP"; then
  RG="$RG" APP="$APP" "$HERE/rollout.sh" --yaml "$APP_SPEC"   # stop, update, start (Etch file lock)
else
  az containerapp create -g "$RG" -n "$APP" --yaml "$APP_SPEC" --output none
fi
APP_FQDN="$(az containerapp show -g "$RG" -n "$APP" --query properties.configuration.ingress.fqdn -o tsv)"

echo "=== 12/14  Front Door origin + route ==="
exists az afd origin-group show -g "$RG" --profile-name "$AFD" --origin-group-name venue || \
  az afd origin-group create -g "$RG" --profile-name "$AFD" --origin-group-name venue \
    --probe-request-type GET --probe-protocol Https --probe-path /api/v1/status \
    --probe-interval-in-seconds 120 --sample-size 4 --successful-samples-required 3 \
    --additional-latency-in-milliseconds 50 --output none
exists az afd origin show -g "$RG" --profile-name "$AFD" --origin-group-name venue --origin-name aca || \
  az afd origin create -g "$RG" --profile-name "$AFD" --origin-group-name venue --origin-name aca \
    --host-name "$APP_FQDN" --origin-host-header "$APP_FQDN" --http-port 80 --https-port 443 \
    --priority 1 --weight 1000 --enabled-state Enabled --enforce-certificate-name-check true --output none
exists az afd route show -g "$RG" --profile-name "$AFD" --endpoint-name "$AFD_ENDPOINT" --route-name venue || \
  az afd route create -g "$RG" --profile-name "$AFD" --endpoint-name "$AFD_ENDPOINT" --route-name venue \
    --origin-group venue --supported-protocols Http Https --patterns-to-match '/*' \
    --forwarding-protocol HttpsOnly --link-to-default-domain Enabled --https-redirect Enabled --output none

echo "=== 13/14  Budget alert on the resource group ==="
BUDGET_URL="https://management.azure.com$RG_ID/providers/Microsoft.Consumption/budgets/covia-ref-budget?api-version=2023-05-01"
if [ -z "$BUDGET_EMAILS" ]; then
  if exists az rest --method get --url "$BUDGET_URL"; then
    echo "  kept (BUDGET_EMAILS empty)"
  else
    echo "  BUDGET_EMAILS is required to create the budget" >&2; exit 1
  fi
else
az rest --method put --output none \
  --url "$BUDGET_URL" \
  --body "$(python3 - "$BUDGET_AMOUNT" "$BUDGET_EMAILS" <<'PY'
import datetime, json, sys
amount, emails = float(sys.argv[1]), [e.strip() for e in sys.argv[2].split(",") if e.strip()]
start = datetime.date.today().replace(day=1).isoformat() + "T00:00:00Z"
note = lambda t, kind: {"enabled": True, "operator": "GreaterThan", "threshold": t,
                        "thresholdType": kind, "contactEmails": emails}
print(json.dumps({"properties": {
  "category": "Cost", "amount": amount, "timeGrain": "Monthly", "timePeriod": {"startDate": start},
  "notifications": {"actual80": note(80, "Actual"), "actual100": note(100, "Actual"),
                    "forecast100": note(100, "Forecasted")}}}))
PY
)"
fi

echo "=== 14/14  Deploy identity for GitHub Actions ==="
if [ -n "$DEPLOY_IDENTITY" ]; then
  DEPLOY_PRINCIPAL="$(az identity show -g "$DEPLOY_IDENTITY_RG" -n "$DEPLOY_IDENTITY" --query principalId -o tsv)"
  # Only what rollout.sh needs: read the app, update it (which joins its
  # environment and assigns its identity), and stop and start revisions.
  ROLE="Covia Container App Rollout"
  ROLE_SPEC="$(python3 - "$ROLE" "$RG_ID" <<'PY'
import json, sys
role, scope = sys.argv[1:]
print(json.dumps({
  "Name": role,
  "Description": "Roll the Covia reference venue onto a new image (covia#752)",
  "Actions": [
    "Microsoft.App/containerApps/read",
    "Microsoft.App/containerApps/write",
    "Microsoft.App/containerApps/revisions/read",
    "Microsoft.App/containerApps/revisions/activate/action",
    "Microsoft.App/containerApps/revisions/deactivate/action",
    "Microsoft.App/containerApps/revisions/replicas/read",
    "Microsoft.App/managedEnvironments/read",
    "Microsoft.App/managedEnvironments/join/action",
    "Microsoft.ManagedIdentity/userAssignedIdentities/assign/action",
    "Microsoft.ContainerRegistry/registries/read"
  ],
  "AssignableScopes": [scope]
}))
PY
)"
  if [ "$(az role definition list --custom-role-only true -n "$ROLE" --query 'length(@)' -o tsv)" = "0" ]; then
    az role definition create --role-definition "$ROLE_SPEC" --output none
  else
    az role definition update --role-definition "$ROLE_SPEC" --output none
  fi
  for _ in $(seq 1 30); do  # a new role definition takes a moment to replicate
    az role definition list --custom-role-only true -n "$ROLE" --scope "$RG_ID" --query '[0].id' -o tsv | grep -q . && break
    sleep 10
  done
  assign "$DEPLOY_PRINCIPAL" ServicePrincipal "$ROLE" "$RG_ID"
  assign "$DEPLOY_PRINCIPAL" ServicePrincipal AcrPush "$ACR_ID"
else
  echo "  skipped (DEPLOY_IDENTITY empty)"
fi

cat <<EOF

Done.
  Venue (Front Door):  https://$HOST
  Container App:       https://$APP_FQDN
  MCP:                 https://$HOST/mcp
  Azure OpenAI url:    $AOAI_URL  (deployment $AOAI_DEPLOYMENT)
  Content Safety:      $SAFETY_URL
  Image:               $IMAGE
Front Door can take several minutes to serve a new endpoint.
Run the demo with: ./demo.sh
EOF
