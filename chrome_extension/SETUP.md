# Setting Up Live Google Calendar Sync

Run the setup script — it handles everything automatically:

```bash
cd chrome_extension
./setup.sh
```

**Prerequisites** (the script will tell you if any are missing):
- [Google Cloud SDK (`gcloud`)](https://cloud.google.com/sdk/docs/install)
- `openssl` — `sudo apt install openssl`
- `python3` — `sudo apt install python3`

---

## What the script does

| Step | Automated? |
|------|-----------|
| Create Google Cloud project | ✅ fully automated |
| Enable Google Calendar API | ✅ fully automated |
| Configure OAuth consent screen | ✅ fully automated |
| Generate stable extension key (so the ID doesn't change) | ✅ fully automated |
| Create Chrome Extension OAuth client | ⚠️ opens browser — one 30-second form fill |
| Write `client_id` and `key` into `manifest.json` | ✅ fully automated |

Google does not provide an API for creating Chrome Extension OAuth credentials,
so that one step requires filling in a short form in the browser. The script
opens the page, tells you exactly what to paste (one field), and finishes the
rest once you paste the client ID back.

---

## After the script

1. Go to `chrome://extensions`
2. Enable **Developer mode** (top-right toggle)
3. Click **Load unpacked** → select this `chrome_extension/` folder
   *(or click the Reload ↺ button if already loaded)*
4. Open the extension, select your teams, and enable **Live Google Calendar Sync**

> **First sign-in:** Google may show an "unverified app" warning since this
> extension isn't published to the Chrome Web Store. Click **Advanced** →
> **Go to Sharks Beer League (unsafe)** to proceed. This is normal for
> personal-use extensions.

---

## Troubleshooting

| Error | Fix |
|-------|-----|
| "OAuth is not configured" | Run `./setup.sh` — `client_id` hasn't been set |
| "Authorization page could not be loaded" | Extension ID mismatch — re-run `./setup.sh` to regenerate the key and re-create the credential |
| "Sign in required" | Open the popup and re-enable the Live Sync toggle |
| "Not found" (calendar deleted) | Disable and re-enable sync — a new calendar will be created |

---

## Re-running the script

The script is fully idempotent — it reuses the existing project, key, and
consent screen if they already exist. Run it again any time to re-configure.
