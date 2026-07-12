// chrome.storage.sync  → user preferences (roam across devices, small quota)
// chrome.storage.local → sync state (device-specific, larger quota)

// ── Selected teams ────────────────────────────────────────────────────────────

export async function getSelectedTeams() {
  const { selectedTeams } = await chrome.storage.sync.get('selectedTeams');
  return selectedTeams ?? [];
}

export async function setSelectedTeams(teams) {
  await chrome.storage.sync.set({ selectedTeams: [...teams] });
}

// ── Live sync enabled flag ────────────────────────────────────────────────────

export async function getSyncEnabled() {
  const { syncEnabled } = await chrome.storage.sync.get('syncEnabled');
  return syncEnabled ?? false;
}

export async function setSyncEnabled(enabled) {
  await chrome.storage.sync.set({ syncEnabled: enabled });
}

// ── Webcal server URL ─────────────────────────────────────────────────────────

export async function getServerUrl() {
  const { serverUrl } = await chrome.storage.sync.get('serverUrl');
  return serverUrl ?? '';
}

export async function setServerUrl(url) {
  await chrome.storage.sync.set({ serverUrl: url });
}

// ── Sync state (device-local, may be large) ───────────────────────────────────

export async function getSyncState() {
  const { syncState } = await chrome.storage.local.get('syncState');
  return syncState ?? {
    calendarId:   null,
    lastSyncedAt: null,
    lastError:    null,
    syncedTeams:  [],
  };
}

export async function setSyncState(partial) {
  const current = await getSyncState();
  await chrome.storage.local.set({ syncState: { ...current, ...partial } });
}

// ── Schedule change detection ──────────────────────────────────────────────

// Stored fingerprints: { [gameId]: fingerprint } — baseline for change detection
export async function getStoredFingerprints() {
  const { storedFingerprints } = await chrome.storage.local.get('storedFingerprints');
  return storedFingerprints ?? null; // null = no baseline established yet
}

export async function setStoredFingerprints(map) {
  await chrome.storage.local.set({ storedFingerprints: map });
}

// Pending change summary surfaced in the popup banner
export async function getPendingChanges() {
  const { pendingChanges } = await chrome.storage.local.get('pendingChanges');
  return pendingChanges ?? null;
}

export async function setPendingChanges(changes) {
  // changes: { added, rescheduled, cancelled } counts, or null to clear
  await chrome.storage.local.set({ pendingChanges: changes });
}
