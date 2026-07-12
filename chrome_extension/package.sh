#!/usr/bin/env bash
# package.sh — builds a distributable zip of the extension.
#
# What it does:
#   1. Asks for your Vercel server URL and bakes it into constants.js
#      so teammates get the webcal feed pre-configured with no setup.
#   2. Generates icons (requires python3, optionally pip3 install pillow).
#   3. Produces sharks-beer-league.zip ready to upload to the Chrome Web Store.
#
# Usage:
#   cd chrome_extension
#   ./package.sh

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONSTANTS="${SCRIPT_DIR}/src/constants.js"
OUT_ZIP="${SCRIPT_DIR}/sharks-beer-league.zip"

C='\033[0;36m'; G='\033[0;32m'; Y='\033[1;33m'; B='\033[1m'; NC='\033[0m'
step() { echo -e "\n${C}${B}▶  $*${NC}"; }
ok()   { echo -e "   ${G}✓${NC}  $*"; }
ask()  { echo -en "   ${B}?${NC}  $* "; }

# ── 1. Server URL ─────────────────────────────────────────────────────────────

step "Webcal server URL"

# Read current value from constants.js
CURRENT=$(python3 -c "
import re, sys
text = open('${CONSTANTS}').read()
m = re.search(r\"DEFAULT_SERVER_URL\s*=\s*'([^']*)'\" , text)
print(m.group(1) if m else '')
" 2>/dev/null || true)

if [[ -n "$CURRENT" ]]; then
  echo -e "   Current: ${B}${CURRENT}${NC}"
  ask "Press Enter to keep it, or paste a new URL:"
  read -r INPUT
  SERVER_URL="${INPUT:-$CURRENT}"
else
  ask "Paste your Vercel URL (e.g. https://sharks-bl-abc.vercel.app):"
  read -r SERVER_URL
fi

SERVER_URL="${SERVER_URL%/}"   # strip trailing slash

if [[ -n "$SERVER_URL" ]]; then
  python3 - <<PYEOF
import re
path = '${CONSTANTS}'
text = open(path).read()
text = re.sub(
    r"(DEFAULT_SERVER_URL\s*=\s*)'[^']*'",
    lambda m: m.group(0).replace(m.group(0), f"{m.group(1)}'{${SERVER_URL}}'"),
    text
)
# Simpler replacement
text = re.sub(r"DEFAULT_SERVER_URL\s*=\s*'[^']*'", f"DEFAULT_SERVER_URL  = '{SERVER_URL}'", text)
open(path, 'w').write(text)
PYEOF
  ok "Server URL set to: ${SERVER_URL}"
else
  ok "No server URL set — teammates will need to configure it manually."
fi

# ── 2. Icons ──────────────────────────────────────────────────────────────────

step "Icons"

if [[ -f "${SCRIPT_DIR}/icons/icon128.png" && \
      -f "${SCRIPT_DIR}/icons/icon48.png"  && \
      -f "${SCRIPT_DIR}/icons/icon16.png"  ]]; then
  ok "Icons already present — skipping generation"
else
  python3 "${SCRIPT_DIR}/icons/generate.py"
fi

# ── 3. Build zip ──────────────────────────────────────────────────────────────

step "Building zip"

# Files to include (explicit list — never accidentally bundle secrets)
INCLUDE=(
  manifest.json
  popup.html
  popup.js
  styles.css
  background.js
  icons/icon16.png
  icons/icon48.png
  icons/icon128.png
  src/constants.js
  src/gcal.js
  src/scraper.js
  src/storage.js
  src/sync.js
)

rm -f "${OUT_ZIP}"
cd "${SCRIPT_DIR}"
zip -q "${OUT_ZIP}" "${INCLUDE[@]}"

SIZE=$(du -sh "${OUT_ZIP}" | cut -f1)
ok "Created: ${B}sharks-beer-league.zip${NC} (${SIZE})"

# ── 4. Next steps ─────────────────────────────────────────────────────────────

echo
echo -e "${G}${B}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
echo -e " Package ready!"
echo -e "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━${NC}"
echo
echo -e "   ${B}Upload to Chrome Web Store (recommended):${NC}"
echo -e "   1. Go to ${B}https://chrome.google.com/webstore/devconsole${NC}"
echo -e "   2. Register as a developer (\$5 one-time fee) if you haven't already"
echo -e "   3. Click ${B}New Item${NC} → upload ${B}sharks-beer-league.zip${NC}"
echo -e "   4. Fill in a title, short description, and any screenshot"
echo -e "   5. Under ${B}Visibility${NC} → choose ${B}Unlisted${NC}"
echo -e "      (only people with the direct link can find it)"
echo -e "   6. Submit for review — typically approved in a few hours"
echo -e "   7. Share the store link with your teammates"
echo -e "      They click it and install like any normal extension."
echo
echo -e "   ${B}Free alternative (no CWS account needed):${NC}"
echo -e "   Upload ${B}sharks-beer-league.zip${NC} to a GitHub Release."
echo -e "   Teammates download it, unzip it, go to ${B}chrome://extensions${NC},"
echo -e "   enable ${B}Developer mode${NC}, and click ${B}Load unpacked${NC}."
echo -e "   ${Y}Downside: no auto-updates — they must repeat this for each new version.${NC}"
echo
