import { CALENDAR_NAME, GAME_DURATION_MS, SOURCE_TAG } from './constants.js';
import { formatRinkLocation } from './scraper.js';

const API = 'https://www.googleapis.com/calendar/v3';

// ── Auth ──────────────────────────────────────────────────────────────────────

export function getAuthToken(interactive) {
  return new Promise((resolve, reject) => {
    chrome.identity.getAuthToken({ interactive }, token => {
      if (chrome.runtime.lastError) {
        const msg = chrome.runtime.lastError.message ?? 'Auth failed';
        // Surface a helpful message when the client_id placeholder hasn't been replaced
        if (msg.includes('OAuth') || msg.includes('client') || msg.includes('invalid')) {
          reject(new Error(
            'Google OAuth is not configured. See SETUP.md for instructions on adding your client_id to manifest.json.'
          ));
        } else {
          reject(new Error(msg));
        }
      } else {
        resolve(token);
      }
    });
  });
}

export function removeCachedToken(token) {
  return new Promise(resolve => chrome.identity.removeCachedAuthToken({ token }, resolve));
}

export async function signOut(token) {
  await removeCachedToken(token);
  // Best-effort revoke — ignore errors
  try {
    await fetch(`https://accounts.google.com/o/oauth2/revoke?token=${token}`);
  } catch (_) { /* ignore */ }
}

// ── Calendar management ───────────────────────────────────────────────────────

export async function findOrCreateCalendar(token) {
  const list = await gcalFetch(token, '/users/me/calendarList');
  const existing = (list.items ?? []).find(c => c.summary === CALENDAR_NAME);
  if (existing) return existing.id;

  const created = await gcalFetch(token, '/calendars', 'POST', {
    summary:     CALENDAR_NAME,
    description: 'Auto-synced SIAHL beer league schedule',
    timeZone:    'America/Los_Angeles',
  });
  return created.id;
}

// ── Event sync ────────────────────────────────────────────────────────────────

/**
 * Diff-sync myGames into the given calendar:
 *  - create events for new games
 *  - update events whose fingerprint changed (time, rink, teams)
 *  - delete events for games no longer in myGames
 *
 * Returns { created, updated, deleted }
 */
export async function syncEvents(token, calendarId, myGames) {
  // Fetch all events we own (filtered by SOURCE_TAG private property)
  const params = new URLSearchParams({
    maxResults:              '2500',
    singleEvents:            'true',
    privateExtendedProperty: `source=${SOURCE_TAG}`,
  });
  const res = await gcalFetch(token, `/calendars/${enc(calendarId)}/events?${params}`);
  const existingItems = res.items ?? [];

  // Build lookup: gameId → { eventId, fingerprint }
  const existing = new Map();
  for (const ev of existingItems) {
    const priv = ev.extendedProperties?.private ?? {};
    if (priv.gameId) existing.set(priv.gameId, { eventId: ev.id, fingerprint: priv.fingerprint ?? '' });
  }

  const incomingIds = new Set(myGames.map(g => g.gameId));
  let created = 0, updated = 0, deleted = 0;

  // Create / update
  for (const game of myGames) {
    if (!game.startTimeMs) continue;
    const fp  = fingerprint(game);
    const hit = existing.get(game.gameId);

    if (!hit) {
      await gcalFetch(token, `/calendars/${enc(calendarId)}/events`, 'POST', gameToEvent(game));
      created++;
    } else if (hit.fingerprint !== fp) {
      await gcalFetch(token, `/calendars/${enc(calendarId)}/events/${hit.eventId}`, 'PUT', gameToEvent(game));
      updated++;
    }
    // fingerprint unchanged → no-op
  }

  // Delete events for games that are no longer in myGames
  for (const [gameId, { eventId }] of existing) {
    if (!incomingIds.has(gameId)) {
      await gcalFetch(token, `/calendars/${enc(calendarId)}/events/${eventId}`, 'DELETE');
      deleted++;
    }
  }

  return { created, updated, deleted };
}

// ── Helpers ───────────────────────────────────────────────────────────────────

function fingerprint(game) {
  return `${game.startTimeMs}|${game.rink}|${game.awayTeam}|${game.homeTeam}`;
}

function gameToEvent(game) {
  const endMs = game.startTimeMs + GAME_DURATION_MS;
  return {
    summary:  `${game.awayTeam} @ ${game.homeTeam}`,
    location: formatRinkLocation(game.rink),
    description:
      `Division: ${game.division}\nGame ID: ${game.gameId}\nvia SIAHL Beer League`,
    start: { dateTime: new Date(game.startTimeMs).toISOString(), timeZone: 'America/Los_Angeles' },
    end:   { dateTime: new Date(endMs).toISOString(),            timeZone: 'America/Los_Angeles' },
    extendedProperties: {
      private: {
        source:      SOURCE_TAG,
        gameId:      game.gameId,
        fingerprint: fingerprint(game),
      },
    },
  };
}

async function gcalFetch(token, path, method = 'GET', body) {
  const opts = {
    method,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
  };
  if (body) opts.body = JSON.stringify(body);

  let res = await fetch(`${API}${path}`, opts);

  // On 401: clear the stale cached token and let the caller re-auth
  if (res.status === 401) {
    await removeCachedToken(token);
    throw new Error('Google auth expired. Please re-enable live sync.');
  }

  if (res.status === 204) return null; // DELETE success

  const data = await res.json();

  // On 404 for a calendar/event (deleted externally): caller should handle gracefully
  if (res.status === 404) {
    const err = new Error(data.error?.message ?? 'Not found');
    err.status = 404;
    throw err;
  }

  if (!res.ok) throw new Error(data.error?.message ?? `GCal error ${res.status}`);
  return data;
}

const enc = s => encodeURIComponent(s);
