import { fetchAndParseGames, filterGames } from './scraper.js';
import { getAuthToken, findOrCreateCalendar, syncEvents } from './gcal.js';
import { getSelectedTeams, getSyncState, setSyncState } from './storage.js';

/**
 * Top-level sync function used by both the popup and the background service worker.
 *
 * @param {object} opts
 * @param {boolean} opts.interactive  true = popup (can show Google sign-in UI)
 *                                    false = background (fails silently if not authed)
 * @returns {Promise<SyncResult>}
 */
export async function runSync({ interactive }) {
  const selectedTeams = await getSelectedTeams();
  if (!selectedTeams.length) return result(0, 0, 0, 'No teams selected.');

  let token;
  try {
    token = await getAuthToken(interactive);
  } catch (err) {
    await setSyncState({ lastError: err.message });
    return result(0, 0, 0, err.message);
  }

  const state = await getSyncState();

  try {
    // Re-use stored calendarId; if it's gone (user deleted it), create a new one
    let calendarId = state.calendarId;
    try {
      calendarId = calendarId ?? await findOrCreateCalendar(token);
    } catch (_) {
      calendarId = await findOrCreateCalendar(token);
    }

    const games   = await fetchAndParseGames();
    const myGames = filterGames(games, selectedTeams);

    let counts;
    try {
      counts = await syncEvents(token, calendarId, myGames);
    } catch (err) {
      // If calendar was externally deleted, recreate and retry once
      if (err.status === 404) {
        calendarId = await findOrCreateCalendar(token);
        counts = await syncEvents(token, calendarId, myGames);
      } else {
        throw err;
      }
    }

    await setSyncState({ calendarId, lastSyncedAt: Date.now(), lastError: null, syncedTeams: selectedTeams });
    return result(counts.created, counts.updated, counts.deleted);
  } catch (err) {
    await setSyncState({ lastError: err.message });
    return result(0, 0, 0, err.message);
  }
}

function result(created, updated, deleted, error) {
  return { created, updated, deleted, total: created + updated + deleted, error: error ?? null };
}
