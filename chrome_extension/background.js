import { SYNC_ALARM_NAME, SYNC_INTERVAL_MIN } from './src/constants.js';
import {
  getSyncEnabled, setSyncState, getSelectedTeams,
  getStoredFingerprints, setStoredFingerprints, setPendingChanges,
} from './src/storage.js';
import { runSync }                                    from './src/sync.js';
import { fetchAndParseGames, filterGames, gameFingerprint } from './src/scraper.js';

// ── Alarm setup ───────────────────────────────────────────────────────────────

// The alarm drives both change detection (always) and OAuth sync (when enabled).
// Always create it so change detection works even without Google sign-in.

chrome.runtime.onInstalled.addListener(async () => {
  await ensureAlarm();
});

chrome.runtime.onStartup.addListener(async () => {
  await ensureAlarm();
});

async function ensureAlarm() {
  const alarm = await chrome.alarms.get(SYNC_ALARM_NAME);
  if (!alarm) {
    chrome.alarms.create(SYNC_ALARM_NAME, { periodInMinutes: SYNC_INTERVAL_MIN });
  }
}

// ── Alarm handler ─────────────────────────────────────────────────────────────

chrome.alarms.onAlarm.addListener(async alarm => {
  if (alarm.name !== SYNC_ALARM_NAME) return;

  // Always run change detection — no sign-in required
  await detectChanges();

  // OAuth sync only if the user has it enabled
  const enabled = await getSyncEnabled();
  if (enabled) {
    await setSyncState({ lastError: null });
    await runSync({ interactive: false });
  }
});

// ── Change detection ──────────────────────────────────────────────────────────

// Fetches the schedule, diffs fingerprints against the last known state,
// and badges the icon if anything changed.  No sign-in or server needed.

async function detectChanges() {
  try {
    const selectedTeams = await getSelectedTeams();
    if (selectedTeams.length === 0) return;

    const games   = await fetchAndParseGames();
    const myGames = filterGames(games, selectedTeams);

    // Build current fingerprint map: { [gameId]: "startTimeMs|rink" }
    const current = {};
    for (const g of myGames) current[g.gameId] = gameFingerprint(g);

    const stored = await getStoredFingerprints();
    await setStoredFingerprints(current); // always save the latest snapshot

    if (stored === null) return; // First run — just establish baseline

    // Diff
    const added = [], rescheduled = [], cancelled = [];
    for (const [id, fp] of Object.entries(current)) {
      if (!(id in stored))      added.push(id);
      else if (stored[id] !== fp) rescheduled.push(id);
    }
    for (const id of Object.keys(stored)) {
      if (!(id in current)) cancelled.push(id);
    }

    if (added.length + rescheduled.length + cancelled.length > 0) {
      await setPendingChanges({
        added:       added.length,
        rescheduled: rescheduled.length,
        cancelled:   cancelled.length,
      });
      chrome.action.setBadgeText({ text: '!' });
      chrome.action.setBadgeBackgroundColor({ color: '#f05a1a' });
    }
  } catch (_) {
    // Non-critical — silently ignore transient fetch/parse errors
  }
}

// ── Message handler (popup → background) ─────────────────────────────────────

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (msg?.type !== 'SYNC_NOW') return false;

  runSync({ interactive: false })
    .then(sendResponse)
    .catch(err => sendResponse({ error: err.message, created: 0, updated: 0, deleted: 0 }));

  return true; // keep the message channel open for the async response
});
