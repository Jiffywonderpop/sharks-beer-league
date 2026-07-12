import { SYNC_ALARM_NAME, SYNC_INTERVAL_MIN, GAME_DURATION_MS, DEFAULT_SERVER_URL } from './src/constants.js';
import { fetchAndParseGames, extractDivisions, filterGames, buildICS, formatRinkLocation } from './src/scraper.js';
import { getSelectedTeams, setSelectedTeams, getSyncEnabled, setSyncEnabled, getSyncState, getServerUrl, setServerUrl, getPendingChanges, setPendingChanges } from './src/storage.js';
import { signOut } from './src/gcal.js';
import { runSync } from './src/sync.js';

// ── State ─────────────────────────────────────────────────────────────────────

let allGames      = [];
let myGames       = [];
let selectedTeams = new Set();

// ── Init ──────────────────────────────────────────────────────────────────────

document.addEventListener('DOMContentLoaded', async () => {
  // Wire up static buttons
  document.getElementById('btn-select-all').addEventListener('click', selectAll);
  document.getElementById('btn-clear-all').addEventListener('click', clearAll);
  document.getElementById('btn-view-schedule').addEventListener('click', showScheduleView);
  document.getElementById('btn-back').addEventListener('click', showPickerView);
  document.getElementById('btn-export-ics').addEventListener('click', downloadICS);
  document.getElementById('btn-export-gcal-all').addEventListener('click', addAllToGCal);
  document.getElementById('toggle-live-sync').addEventListener('change', onSyncToggle);
  document.getElementById('btn-sync-now').addEventListener('click', onSyncNow);
  document.getElementById('btn-webcal-toggle').addEventListener('click', toggleWebcalSection);
  document.getElementById('btn-save-server').addEventListener('click', saveServerUrl);
  document.getElementById('webcal-server-input').addEventListener('keydown', e => { if (e.key === 'Enter') saveServerUrl(); });
  document.getElementById('btn-copy-webcal').addEventListener('click', copyWebcalUrl);
  document.getElementById('btn-apple-cal').addEventListener('click', openAppleCal);
  document.getElementById('btn-gcal-subscribe').addEventListener('click', openGCalSubscribe);
  document.getElementById('btn-download-updated').addEventListener('click', downloadUpdatedICS);
  document.getElementById('btn-dismiss-changes').addEventListener('click', dismissChanges);

  // Restore persisted team selection before fetching
  const saved = await getSelectedTeams();
  if (saved.length) selectedTeams = new Set(saved);

  await fetchSchedule();
});

// ── Fetch & Parse ─────────────────────────────────────────────────────────────

async function fetchSchedule() {
  setLoading(true);
  setStatus('Fetching schedule from SIAHL…');

  try {
    allGames = await fetchAndParseGames();
    const divisions = extractDivisions(allGames);
    setStatus(`Select your team(s) — ${divisions.length} divisions, ${allGames.length} games`);
    renderPicker(divisions);
    document.getElementById('picker-actions').classList.remove('hidden');
  } catch (err) {
    setStatus('Failed to load schedule. Check your connection and try again.');
    console.error(err);
  } finally {
    setLoading(false);
  }
}

// ── Team Picker ───────────────────────────────────────────────────────────────

function renderPicker(divisions) {
  const container = document.getElementById('divisions-container');
  container.innerHTML = '';

  for (const division of divisions) {
    const section = document.createElement('div');
    section.className = 'division-section';

    const header = document.createElement('div');
    header.className = 'division-header';
    header.innerHTML =
      `<span class="div-name">${division.name}</span>` +
      `<span class="div-chevron">▶</span>`;
    header.addEventListener('click', () => {
      const open = section.classList.toggle('expanded');
      header.querySelector('.div-chevron').textContent = open ? '▼' : '▶';
    });

    const teamList = document.createElement('div');
    teamList.className = 'team-list';

    for (const team of division.teams) {
      const label = document.createElement('label');
      label.className = 'team-label';
      const cb    = document.createElement('input');
      cb.type     = 'checkbox';
      cb.value    = team;
      cb.checked  = selectedTeams.has(team);
      cb.addEventListener('change', e => {
        if (e.target.checked) selectedTeams.add(team);
        else selectedTeams.delete(team);
        setSelectedTeams([...selectedTeams]);
        updatePickerButton();
      });
      label.appendChild(cb);
      label.appendChild(document.createTextNode(` ${team}`));
      teamList.appendChild(label);
    }

    section.appendChild(header);
    section.appendChild(teamList);
    container.appendChild(section);
  }
}

function selectAll() {
  document.querySelectorAll('#divisions-container input[type=checkbox]').forEach(cb => {
    cb.checked = true;
    selectedTeams.add(cb.value);
  });
  setSelectedTeams([...selectedTeams]);
  updatePickerButton();
}

function clearAll() {
  document.querySelectorAll('#divisions-container input[type=checkbox]').forEach(cb => {
    cb.checked = false;
  });
  selectedTeams.clear();
  setSelectedTeams([]);
  updatePickerButton();
}

function updatePickerButton() {
  const btn = document.getElementById('btn-view-schedule');
  const n   = selectedTeams.size;
  btn.disabled    = n === 0;
  btn.textContent = n > 0
    ? `View Schedule (${n} team${n > 1 ? 's' : ''} selected)`
    : 'View My Schedule';
}

// ── Schedule View ─────────────────────────────────────────────────────────────

async function showScheduleView() {
  if (selectedTeams.size === 0) return;

  myGames = filterGames(allGames, selectedTeams);
  const upcoming = myGames.filter(g => g.startTimeMs > Date.now()).length;

  document.getElementById('schedule-meta').innerHTML =
    `<div class="teams-summary">${[...selectedTeams].sort().join(' &bull; ')}</div>` +
    `<div class="game-count">${upcoming} upcoming &middot; ${myGames.length} total games</div>`;

  const hasGames = myGames.length > 0;
  document.getElementById('btn-export-ics').disabled      = !hasGames;
  document.getElementById('btn-export-gcal-all').disabled = !hasGames;

  renderGames(myGames);

  const [syncEnabled, syncState, storedUrl, pendingChanges] = await Promise.all([
    getSyncEnabled(), getSyncState(), getServerUrl(), getPendingChanges(),
  ]);
  const serverUrl = storedUrl || DEFAULT_SERVER_URL;
  initSyncSection(syncEnabled, syncState);
  initWebcalSection(serverUrl);
  initChangesBanner(pendingChanges);

  // If sync is on and the team selection changed since the last sync,
  // run an immediate sync rather than waiting up to 6 hours.
  if (syncEnabled && syncState.lastSyncedAt) {
    const prev = new Set(syncState.syncedTeams ?? []);
    const teamsChanged =
      [...selectedTeams].some(t => !prev.has(t)) ||
      [...prev].some(t => !selectedTeams.has(t));
    if (teamsChanged) autoSyncTeamChange();
  }

  document.getElementById('view-picker').classList.add('hidden');
  document.getElementById('view-schedule').classList.remove('hidden');
}

function showPickerView() {
  document.getElementById('view-schedule').classList.add('hidden');
  document.getElementById('view-picker').classList.remove('hidden');
}

function renderGames(games) {
  const container = document.getElementById('games-container');
  container.innerHTML = '';

  if (games.length === 0) {
    container.innerHTML = '<div class="empty-state">No games found for selected teams.</div>';
    return;
  }

  const byDate = new Map();
  for (const game of games) {
    if (!byDate.has(game.date)) byDate.set(game.date, []);
    byDate.get(game.date).push(game);
  }

  const now = Date.now();

  for (const [, dateGames] of byDate) {
    const dateHeader = document.createElement('div');
    dateHeader.className = 'date-header';
    dateHeader.textContent = formatDisplayDate(dateGames[0].startTimeMs, dateGames[0].date);
    container.appendChild(dateHeader);

    for (const game of dateGames) {
      const past       = game.startTimeMs > 0 && game.startTimeMs < now;
      const awayIsUser = selectedTeams.has(game.awayTeam);
      const homeIsUser = selectedTeams.has(game.homeTeam);

      const card = document.createElement('div');
      card.className = `game-card${past ? ' past' : ''}`;
      card.innerHTML =
        `<div class="game-top-row">` +
          `<span class="game-time">${game.time}</span>` +
          `<button class="btn-gcal-game" title="Add to Google Calendar">📅 GCal</button>` +
        `</div>` +
        `<div class="game-rink">📍 ${game.rink}</div>` +
        `<div class="game-teams">` +
          `<span class="team-name${awayIsUser ? ' my-team' : ''}">${game.awayTeam}</span>` +
          `<span class="at-sign">@</span>` +
          `<span class="team-name${homeIsUser ? ' my-team' : ''}">${game.homeTeam}</span>` +
        `</div>` +
        `<div class="game-division">${game.division}</div>`;

      card.querySelector('.btn-gcal-game').addEventListener('click', () => openGCal(game));
      container.appendChild(card);
    }
  }
}

function formatDisplayDate(ms, fallback) {
  if (!ms) return fallback;
  return new Date(ms).toLocaleDateString('en-US', {
    weekday: 'short', month: 'short', day: 'numeric', year: 'numeric'
  });
}

// ── One-off Calendar Export ───────────────────────────────────────────────────

function openGCal(game) {
  if (!game.startTimeMs) return;
  const endMs  = game.startTimeMs + GAME_DURATION_MS;
  const fmtUTC = ms => new Date(ms).toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, '');

  const params = new URLSearchParams({
    action:   'TEMPLATE',
    text:     `${game.awayTeam} @ ${game.homeTeam}`,
    dates:    `${fmtUTC(game.startTimeMs)}/${fmtUTC(endMs)}`,
    details:  `Division: ${game.division}\nGame ID: ${game.gameId}\nvia SIAHL Beer League`,
    location: formatRinkLocation(game.rink),
  });
  chrome.tabs.create({ url: `https://calendar.google.com/calendar/render?${params}` });
}

function addAllToGCal() {
  const exportable = myGames.filter(g => g.startTimeMs > 0);
  if (!exportable.length) return;

  if (exportable.length > 10) {
    const ok = confirm(
      `This will open ${exportable.length} Google Calendar tabs.\n\n` +
      `Tip: "Download .ics" and import the file into Google Calendar (Settings → Import) is easier for large schedules.\n\n` +
      `Open all tabs anyway?`
    );
    if (!ok) return;
  }
  for (const game of exportable) openGCal(game);
}

function downloadICS() {
  const exportable = myGames.filter(g => g.icsDate);
  if (!exportable.length) return;

  const content = buildICS(exportable);
  const blob    = new Blob([content], { type: 'text/calendar;charset=utf-8' });
  const url     = URL.createObjectURL(blob);
  const a       = Object.assign(document.createElement('a'), { href: url, download: 'sharks_hockey_schedule.ics' });
  a.click();
  URL.revokeObjectURL(url);
}

// ── Live Sync ─────────────────────────────────────────────────────────────────

function initSyncSection(enabled, state) {
  document.getElementById('toggle-live-sync').checked = enabled;
  renderSyncStatus(enabled, state);
}

async function autoSyncTeamChange() {
  setSyncUiBusy(true, 'Team selection changed — syncing…');
  const syncResult = await runSync({ interactive: true });
  setSyncUiBusy(false);
  if (syncResult.error) {
    showSyncError(syncResult.error);
  } else {
    renderSyncStatus(true, await getSyncState());
  }
}

async function onSyncToggle(e) {
  const enable = e.target.checked;
  if (enable) {
    await enableSync();
  } else {
    await disableSync();
  }
}

async function enableSync() {
  setSyncUiBusy(true, 'Connecting to Google Calendar…');

  const syncResult = await runSync({ interactive: true });

  setSyncUiBusy(false);

  if (syncResult.error) {
    // Revert toggle if auth/sync failed
    document.getElementById('toggle-live-sync').checked = false;
    showSyncError(syncResult.error);
    return;
  }

  await setSyncEnabled(true);
  // Set up the background alarm
  chrome.alarms.create(SYNC_ALARM_NAME, { periodInMinutes: SYNC_INTERVAL_MIN });

  const state = await getSyncState();
  renderSyncStatus(true, state);
}

async function disableSync() {
  await setSyncEnabled(false);
  chrome.alarms.clear(SYNC_ALARM_NAME);

  // Best-effort token revoke
  try {
    await new Promise(resolve => chrome.identity.getAuthToken({ interactive: false }, token => {
      if (token) signOut(token).finally(resolve);
      else resolve();
    }));
  } catch (_) { /* ignore */ }

  renderSyncStatus(false, await getSyncState());
}

async function onSyncNow() {
  setSyncUiBusy(true, 'Syncing…');

  // Ask the background service worker to sync (avoids duplicate token refreshes)
  const result = await new Promise(resolve => {
    chrome.runtime.sendMessage({ type: 'SYNC_NOW' }, res => {
      if (chrome.runtime.lastError) resolve({ error: chrome.runtime.lastError.message });
      else resolve(res);
    });
  });

  setSyncUiBusy(false);

  if (result?.error) {
    showSyncError(result.error);
  } else {
    const state = await getSyncState();
    renderSyncStatus(true, state);
  }
}

function renderSyncStatus(enabled, state) {
  const statusRow = document.getElementById('sync-status-row');
  const statusTxt = document.getElementById('sync-status-text');
  const errorDiv  = document.getElementById('sync-error');
  const hint      = document.getElementById('sync-hint');

  errorDiv.classList.add('hidden');

  if (!enabled) {
    statusRow.classList.add('hidden');
    hint.classList.remove('hidden');
    hint.textContent = 'Automatically keeps your Google Calendar up to date when the schedule changes. Checks every 6 hours in the background.';
    return;
  }

  hint.classList.add('hidden');
  statusRow.classList.remove('hidden');

  if (state.lastError) {
    statusTxt.textContent = 'Last sync failed';
    showSyncError(state.lastError);
  } else if (state.lastSyncedAt) {
    statusTxt.textContent = `Synced ${relativeTime(state.lastSyncedAt)} · checks every 6 h`;
  } else {
    statusTxt.textContent = 'Sync enabled — will check every 6 hours';
  }
}

function setSyncUiBusy(busy, msg) {
  const toggle  = document.getElementById('toggle-live-sync');
  const syncBtn = document.getElementById('btn-sync-now');
  const statusTxt = document.getElementById('sync-status-text');

  toggle.disabled  = busy;
  syncBtn.disabled = busy;
  if (busy && msg) statusTxt.textContent = msg;
  document.getElementById('sync-status-row').classList.toggle('hidden', busy && !document.getElementById('sync-status-row').classList.contains('hidden') === false);
  if (busy) document.getElementById('sync-status-row').classList.remove('hidden');
}

function showSyncError(msg) {
  const el = document.getElementById('sync-error');
  el.textContent = msg;
  el.classList.remove('hidden');
}

function relativeTime(ms) {
  const diff = Date.now() - ms;
  const min  = Math.floor(diff / 60_000);
  if (min < 1)   return 'just now';
  if (min < 60)  return `${min}m ago`;
  const h = Math.floor(min / 60);
  if (h < 24)    return `${h}h ago`;
  return `${Math.floor(h / 24)}d ago`;
}

// ── Webcal subscription ───────────────────────────────────────────────────────

function initWebcalSection(serverUrl) {
  const body       = document.getElementById('webcal-body');
  const urlRow     = document.getElementById('webcal-url-row');
  const setupRow   = document.getElementById('webcal-setup-row');
  const hint       = document.getElementById('webcal-hint');
  const serverInput = document.getElementById('webcal-server-input');

  // Keep the section collapsed on init; only update its contents
  if (serverUrl) {
    const teamsParam = [...selectedTeams].map(encodeURIComponent).join(',');
    document.getElementById('webcal-url-display').value =
      `${serverUrl}/api/ics?teams=${teamsParam}`;
    urlRow.classList.remove('hidden');
    setupRow.classList.add('hidden');
    hint.innerHTML = 'Paste this URL into any calendar app to subscribe.';
  } else {
    urlRow.classList.add('hidden');
    setupRow.classList.remove('hidden');
    serverInput.value = '';
    hint.innerHTML =
      'Deploy a free Vercel server to get a live URL — no Google sign-in needed. ' +
      '<a id="webcal-deploy-link" href="#" style="color:var(--teal)">How to deploy →</a>';
    document.getElementById('webcal-deploy-link')?.addEventListener('click', e => {
      e.preventDefault();
      chrome.tabs.create({ url: 'https://github.com' }); // placeholder; replaced by real URL after deploy
    });
  }
}

function toggleWebcalSection() {
  const body    = document.getElementById('webcal-body');
  const chevron = document.getElementById('webcal-chevron');
  const open    = body.classList.toggle('hidden');
  chevron.textContent = open ? '▶' : '▼';
}

async function saveServerUrl() {
  let url = document.getElementById('webcal-server-input').value.trim().replace(/\/$/, '');
  if (!url) return;
  if (!url.startsWith('http')) url = 'https://' + url;
  await setServerUrl(url);
  initWebcalSection(url);
}

function copyWebcalUrl() {
  const url = document.getElementById('webcal-url-display').value;
  navigator.clipboard.writeText(url).then(() => {
    const btn = document.getElementById('btn-copy-webcal');
    const orig = btn.textContent;
    btn.textContent = 'Copied!';
    setTimeout(() => { btn.textContent = orig; }, 2000);
  });
}

async function openAppleCal() {
  const url = document.getElementById('webcal-url-display').value;
  if (!url) return;
  // webcal:// tells macOS/iOS to open the URL in Calendar and subscribe
  chrome.tabs.create({ url: url.replace(/^https?:\/\//, 'webcal://') });
}

async function openGCalSubscribe() {
  const url = document.getElementById('webcal-url-display').value;
  if (!url) return;
  // Opens Google Calendar's "Add calendar from URL" page with the URL pre-filled
  chrome.tabs.create({
    url: `https://calendar.google.com/calendar/r/settings/addbyurl?url=${encodeURIComponent(url)}`,
  });
}

// ── Schedule changes banner ───────────────────────────────────────────────────

function initChangesBanner(changes) {
  const banner = document.getElementById('changes-banner');
  if (!changes) {
    banner.classList.add('hidden');
    return;
  }

  const parts = [];
  if (changes.added)       parts.push(`${changes.added} new game${changes.added > 1 ? 's' : ''}`);
  if (changes.rescheduled) parts.push(`${changes.rescheduled} rescheduled`);
  if (changes.cancelled)   parts.push(`${changes.cancelled} cancelled`);

  document.getElementById('changes-text').textContent =
    `Schedule updated: ${parts.join(', ')}`;
  banner.classList.remove('hidden');
}

async function dismissChanges() {
  await setPendingChanges(null);
  chrome.action.setBadgeText({ text: '' });
  document.getElementById('changes-banner').classList.add('hidden');
}

function downloadUpdatedICS() {
  downloadICS(); // reuse existing download — always builds from current myGames
  dismissChanges();
}

// ── Misc helpers ──────────────────────────────────────────────────────────────

function setLoading(show) {
  document.getElementById('loading').style.display = show ? 'flex' : 'none';
}

function setStatus(text) {
  document.getElementById('status').textContent = text;
}
