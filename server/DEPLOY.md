# Deploy the live schedule server

This gives you a permanent URL you can subscribe to in any calendar app.
No Google sign-in, no `gcloud`, no OAuth.

**Time: ~3 minutes. No command line needed.**

---

## 1 — Push the server folder to GitHub

If you haven't already, push this repo to GitHub. The `server/` folder is what Vercel will deploy.

---

## 2 — Deploy to Vercel (free)

1. Go to [vercel.com](https://vercel.com) and sign up / log in (GitHub login works)
2. Click **Add New → Project**
3. Import your GitHub repo
4. On the configuration screen:
   - **Root Directory** → set to `server`
   - Everything else can stay as the default
5. Click **Deploy**

Vercel builds and deploys in about 30 seconds. You'll get a URL like:
```
https://sharks-beer-league-abc123.vercel.app
```

---

## 3 — Add the URL to the extension

1. Open the Chrome extension and select your team(s)
2. Click **View Schedule**
3. Click **📡 Subscribe** to expand the section
4. Paste your Vercel URL (e.g. `https://sharks-beer-league-abc123.vercel.app`) and click **Save**

The extension generates your personal subscription URL:
```
https://sharks-beer-league-abc123.vercel.app/api/ics?teams=Your+Team+Name
```

---

## 4 — Subscribe in your calendar app

**Google Calendar:**
Click **📅 Google Cal** in the extension → this opens Google Calendar's "Add by URL" page with your URL pre-filled → click **Add Calendar**.

**Apple Calendar (Mac/iPhone):**
Click **🍎 Apple Cal** in the extension → Calendar opens and asks you to subscribe.

**Any other app (Outlook, Fantastical, etc.):**
Click **Copy URL** and paste it into your calendar app's "Subscribe" or "Add calendar from URL" dialog.

---

## How live it is

| App | Refresh frequency |
|-----|------------------|
| Apple Calendar | ~1 hour |
| Google Calendar | ~24 hours |
| Outlook | configurable, default ~1 hour |

The server itself caches the SIAHL page for 1 hour, so changes to the schedule
show up in Apple Calendar within ~2 hours and in Google Calendar within ~25 hours.

---

## Re-deploying

You never need to re-deploy. The server always fetches the current season's schedule live from SIAHL — it has no hardcoded season ID.
