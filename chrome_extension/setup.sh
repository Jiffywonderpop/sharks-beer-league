#!/usr/bin/env bash
# setup.sh — one-command Google Cloud setup for Sharks Beer League live sync
#
# Automates everything except one browser step: Google does not expose an API
# for creating Chrome Extension OAuth clients. The script opens the browser to
# the exact page, shows you what to paste (one field), and then finishes the
# rest (updating manifest.json) once you paste the client ID back.
#
# Re-running this script is safe — it reuses the existing project and key.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MANIFEST="${SCRIPT_DIR}/manifest.json"
KEY_FILE="${SCRIPT_DIR}/.extension_key.pem"
PROJECT_LABEL="sharks-beer-league"   # used to find/reuse the project

# ── Terminal colours ──────────────────────────────────────────────────────────
C='\033[0;36m'; G='\033[0;32m'; Y='\033[1;33m'; R='\033[0;31m'; B='\033[1m'; NC='\033[0m'
step()  { echo -e "\n${C}${B}▶  $*${NC}"; }
ok()    { echo -e "   ${G}✓${NC}  $*"; }
warn()  { echo -e "   ${Y}⚠${NC}  $*"; }
die()   { echo -e "\n${R}✗  $*${NC}\n" >&2; exit 1; }
ask()   { echo -en "   ${B}?${NC}  $* "; }

# ── 1. Prerequisites ──────────────────────────────────────────────────────────

step "Checking prerequisites"

command -v gcloud  >/dev/null || die "gcloud not found.\n  Install: https://cloud.google.com/sdk/docs/install"
command -v openssl >/dev/null || die "openssl not found.\n  Install: sudo apt install openssl"
command -v python3 >/dev/null || die "python3 not found.\n  Install: sudo apt install python3"

# sha256sum (Linux) or shasum (macOS)
if command -v sha256sum >/dev/null; then
  SHA256="sha256sum"
elif command -v shasum >/dev/null; then
  SHA256="shasum -a 256"
else
  die "No SHA-256 tool found (expected sha256sum or shasum)."
fi

# xdg-open (Linux) or open (macOS) for opening the browser
if command -v xdg-open >/dev/null; then
  OPEN_CMD="xdg-open"
elif command -v open >/dev/null; then
  OPEN_CMD="open"
else
  OPEN_CMD=""
fi

ok "gcloud, openssl, python3 found"

# ── 2. Authenticate ───────────────────────────────────────────────────────────

step "Google Cloud authentication"

ACCOUNT=$(gcloud auth list --filter=status:ACTIVE --format='value(account)' 2>/dev/null | head -1 || true)
if [[ -z "$ACCOUNT" ]]; then
  gcloud auth login --brief
  ACCOUNT=$(gcloud auth list --filter=status:ACTIVE --format='value(account)' | head -1)
fi
ok "Signed in as ${B}${ACCOUNT}${NC}"

# ── 3. Project ────────────────────────────────────────────────────────────────

step "Google Cloud project"

# Reuse any project we previously created (identified by label)
EXISTING=$(gcloud projects list \
  --filter="labels.managed-by=${PROJECT_LABEL}" \
  --format='value(projectId)' 2>/dev/null | head -1 || true)

if [[ -n "$EXISTING" ]]; then
  PROJECT_ID="$EXISTING"
  ok "Reusing existing project: ${B}${PROJECT_ID}${NC}"
else
  PROJECT_ID="${PROJECT_LABEL}-$(date +%s)"
  gcloud projects create "${PROJECT_ID}" \
    --name="Sharks Beer League" \
    --labels="managed-by=${PROJECT_LABEL}" \
    --quiet
  ok "Created project: ${B}${PROJECT_ID}${NC}"
fi

gcloud config set project "${PROJECT_ID}" --quiet
PROJECT_NUMBER=$(gcloud projects describe "${PROJECT_ID}" --format='value(projectNumber)')

# ── 4. Enable APIs ────────────────────────────────────────────────────────────

step "Enabling APIs"

gcloud services enable \
  calendar-json.googleapis.com \
  iap.googleapis.com \
  --quiet

ok "Google Calendar API enabled"
ok "Cloud IAP API enabled (needed for consent screen)"

# ── 5. OAuth consent screen ───────────────────────────────────────────────────

step "OAuth consent screen"

ACCESS_TOKEN=$(gcloud auth print-access-token)

# Check for an existing IAP brand (= the project's OAuth consent screen)
BRAND=$(curl -sf \
  -H "Authorization: Bearer ${ACCESS_TOKEN}" \
  "https://iap.googleapis.com/v1/projects/${PROJECT_NUMBER}/brands" \
  | python3 -c "
import sys, json
brands = json.load(sys.stdin).get('brands', [])
print(brands[0]['name'] if brands else '')
" || true)

if [[ -z "$BRAND" ]]; then
  curl -sf -X POST \
    -H "Authorization: Bearer ${ACCESS_TOKEN}" \
    -H "Content-Type: application/json" \
    -d "{\"applicationTitle\":\"Sharks Beer League\",\"supportEmail\":\"${ACCOUNT}\"}" \
    "https://iap.googleapis.com/v1/projects/${PROJECT_NUMBER}/brands" \
    >/dev/null
  ok "Consent screen created (app: Sharks Beer League, email: ${ACCOUNT})"
else
  ok "Consent screen already configured"
fi

# ── 6. Stable extension key ───────────────────────────────────────────────────

step "Extension key (makes the extension ID stable across reloads)"

if [[ ! -f "${KEY_FILE}" ]]; then
  openssl genrsa 2048 > "${KEY_FILE}" 2>/dev/null
  ok "Generated new key → ${KEY_FILE}"
else
  ok "Reusing existing key → ${KEY_FILE}"
fi

# The manifest "key" field = base64-encoded DER public key
PUB_KEY_B64=$(openssl rsa -in "${KEY_FILE}" -pubout -outform DER 2>/dev/null | base64 | tr -d '\n')

# Compute the deterministic Chrome extension ID:
#   SHA-256 of DER public key → first 128 bits (32 hex chars) → map hex → a-p
EXTENSION_ID=$(
  openssl rsa -in "${KEY_FILE}" -pubout -outform DER 2>/dev/null \
  | ${SHA256} \
  | head -c 32 \
  | tr '0-9a-f' 'a-p'
)

# Write the key into manifest.json so Chrome uses it for a stable ID
PUB_KEY_B64="${PUB_KEY_B64}" python3 - <<'PYEOF'
import json, os
with open('MANIFEST_PATH') as f:
    m = json.load(f)
m['key'] = os.environ['PUB_KEY_B64']
with open('MANIFEST_PATH', 'w') as f:
    json.dump(m, f, indent=2)
    f.write('\n')
PYEOF
# The heredoc can't expand MANIFEST in the script body, use sed to inject it first
PUB_KEY_B64="${PUB_KEY_B64}" python3 - "${MANIFEST}" <<'PYEOF'
import json, os, sys
path = sys.argv[1]
with open(path) as f:
    m = json.load(f)
m['key'] = os.environ['PUB_KEY_B64']
with open(path, 'w') as f:
    json.dump(m, f, indent=2)
    f.write('\n')
PYEOF

ok "manifest.json updated with key"
ok "Extension ID: ${B}${EXTENSION_ID}${NC}"

# ── 7. OAuth client ID (one browser step) ────────────────────────────────────

step "OAuth client for Chrome Extension  ${Y}(one browser step)${NC}"

CREDENTIALS_URL="https://console.cloud.google.com/apis/credentials/oauthclient?project=${PROJECT_ID}"

echo
echo -e "   Google does not provide an API for creating Chrome Extension OAuth clients,"
echo -e "   so this one step needs a 30-second browser interaction.\n"
echo -e "   ${B}What to do in the browser:${NC}"
echo -e "   ┌─────────────────────────────────────────────────────────────┐"
echo -e "   │  Application type  →  ${B}Chrome Extension${NC}"
echo -e "   │  Name              →  ${B}Sharks Beer League${NC}"
echo -e "   │  Item ID           →  ${B}${EXTENSION_ID}${NC}"
echo -e "   │                                                             │"
echo -e "   │  Click ${B}Create${NC}, then copy the ${B}Client ID${NC} from the dialog.  │"
echo -e "   └─────────────────────────────────────────────────────────────┘\n"
echo -e "   Opening browser…"

if [[ -n "$OPEN_CMD" ]]; then
  $OPEN_CMD "${CREDENTIALS_URL}" 2>/dev/null &
else
  echo -e "\n   ${Y}Open this URL manually:${NC}\n   ${CREDENTIALS_URL}\n"
fi

# Validate the pasted client ID format
while true; do
  echo
  ask "Paste the Client ID here:"
  read -r CLIENT_ID
  if [[ "${CLIENT_ID}" =~ ^[0-9]+-[A-Za-z0-9]+\.apps\.googleusercontent\.com$ ]]; then
    break
  fi
  warn "Doesn't look right. Expected format: 1234567890-abc.apps.googleusercontent.com"
done

# ── 8. Update manifest.json with client ID ────────────────────────────────────

step "Updating manifest.json"

CLIENT_ID="${CLIENT_ID}" python3 - "${MANIFEST}" <<'PYEOF'
import json, os, sys
path = sys.argv[1]
with open(path) as f:
    m = json.load(f)
m['oauth2']['client_id'] = os.environ['CLIENT_ID']
with open(path, 'w') as f:
    json.dump(m, f, indent=2)
    f.write('\n')
PYEOF

ok "client_id written to manifest.json"

# ── Done ──────────────────────────────────────────────────────────────────────

echo
echo -e "${G}${B}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
echo -e " Setup complete!"
echo -e "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━${NC}"
echo
echo -e "   ${B}Load the extension in Chrome:${NC}"
echo -e "   1. Go to ${B}chrome://extensions${NC}"
echo -e "   2. Enable ${B}Developer mode${NC} (top-right toggle)"
echo -e "   3. Click ${B}Load unpacked${NC} → select this ${B}chrome_extension/${NC} folder"
echo -e "      ${Y}If already loaded: click the Reload (↺) button instead${NC}"
echo -e "   4. Verify the extension ID is: ${B}${EXTENSION_ID}${NC}"
echo -e "   5. Open the extension → select your teams → enable ${B}Live Google Calendar Sync${NC}"
echo
echo -e "   ${Y}Note: On first sign-in Google may show an 'unverified app' warning."
echo -e "   Click 'Advanced' → 'Go to Sharks Beer League (unsafe)' to proceed."
echo -e "   This is expected for personal-use extensions not submitted to the Web Store.${NC}"
echo
