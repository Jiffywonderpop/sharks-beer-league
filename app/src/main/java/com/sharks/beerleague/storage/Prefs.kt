package com.sharks.beerleague.storage

import android.content.Context
import com.sharks.beerleague.model.PlayoffProjection
import com.sharks.beerleague.model.PlayoffSide
import org.json.JSONArray
import org.json.JSONObject

// ── Data models ───────────────────────────────────────────────────────────────

data class SyncState(
    val calendarId: Long = -1L,
    val lastSyncedAt: Long = 0L,
    val lastError: String? = null,
    val syncedTeams: List<String> = emptyList()
)

data class PendingChanges(
    val added: Int = 0,
    val rescheduled: Int = 0,
    val cancelled: Int = 0,
    /** Playoff slots whose opponent went from TBD to a real team. */
    val matchupSet: Int = 0
) {
    /** Human-readable fragments, e.g. ["2 new games", "1 playoff matchup set"]. */
    fun summaryParts(): List<String> = buildList {
        if (added > 0)       add("$added new game${if (added > 1) "s" else ""}")
        if (rescheduled > 0) add("$rescheduled rescheduled")
        if (cancelled > 0)   add("$cancelled cancelled")
        if (matchupSet > 0)  add("$matchupSet playoff matchup${if (matchupSet > 1) "s" else ""} set")
    }
}

// ── Prefs wrapper ─────────────────────────────────────────────────────────────

object Prefs {
    private const val PREFS_NAME           = "sharks_beer_league"
    private const val KEY_SELECTED_TEAMS   = "selected_teams"
    private const val KEY_SYNC_ENABLED     = "sync_enabled"
    private const val KEY_SYNC_STATE       = "sync_state"
    private const val KEY_PENDING_CHANGES  = "pending_changes"
    private const val KEY_FINGERPRINTS     = "game_fingerprints"
    private const val KEY_CONFLICT_COUNT   = "conflict_count"
    private const val KEY_PROJECTIONS      = "playoff_projections"
    private const val KEY_PROJECTIONS_AT   = "playoff_projections_at"
    private const val KEY_PLAYOFF_SLOTS    = "playoff_slot_snapshot"
    private const val KEY_SCHEDULE_FORMAT  = "schedule_format_version"
    private const val KEY_ACTIVE_SEASON    = "active_season_id"
    // Bump this whenever the scraper's game ID or fingerprint scheme changes to avoid spurious
    // change notifications.
    //   1 = HTML table (numeric IDs)
    //   2 = ICS feed (UID hashes), fingerprint "start|rink"
    //   3 = fingerprint "start|rink|away@home" (detects playoff seeding)
    private const val CURRENT_FORMAT       = 3

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ── Selected teams ────────────────────────────────────────────────────────

    fun getSelectedTeams(ctx: Context): Set<String> {
        val json = prefs(ctx).getString(KEY_SELECTED_TEAMS, null) ?: return emptySet()
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        } catch (_: Exception) { emptySet() }
    }

    fun setSelectedTeams(ctx: Context, teams: Set<String>) {
        prefs(ctx).edit()
            .putString(KEY_SELECTED_TEAMS, JSONArray(teams.toList()).toString())
            .apply()
    }

    // ── Sync enabled flag ─────────────────────────────────────────────────────

    fun isSyncEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_SYNC_ENABLED, false)

    fun setSyncEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SYNC_ENABLED, enabled).apply()
    }

    // ── Sync state ────────────────────────────────────────────────────────────

    fun getSyncState(ctx: Context): SyncState {
        val json = prefs(ctx).getString(KEY_SYNC_STATE, null) ?: return SyncState()
        return try {
            val obj = JSONObject(json)
            SyncState(
                calendarId   = obj.optLong("calendarId", -1L),
                lastSyncedAt = obj.optLong("lastSyncedAt", 0L),
                lastError    = if (obj.isNull("lastError")) null else obj.optString("lastError"),
                syncedTeams  = obj.optJSONArray("syncedTeams")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                } ?: emptyList()
            )
        } catch (_: Exception) { SyncState() }
    }

    fun setSyncState(ctx: Context, state: SyncState) {
        val obj = JSONObject().apply {
            put("calendarId",   state.calendarId)
            put("lastSyncedAt", state.lastSyncedAt)
            put("lastError",    state.lastError ?: JSONObject.NULL)
            put("syncedTeams",  JSONArray(state.syncedTeams))
        }
        prefs(ctx).edit().putString(KEY_SYNC_STATE, obj.toString()).apply()
    }

    // ── Pending schedule changes ──────────────────────────────────────────────

    fun getPendingChanges(ctx: Context): PendingChanges? {
        val json = prefs(ctx).getString(KEY_PENDING_CHANGES, null) ?: return null
        return try {
            val obj = JSONObject(json)
            PendingChanges(
                added       = obj.optInt("added", 0),
                rescheduled = obj.optInt("rescheduled", 0),
                cancelled   = obj.optInt("cancelled", 0),
                matchupSet  = obj.optInt("matchupSet", 0)
            )
        } catch (_: Exception) { null }
    }

    fun setPendingChanges(ctx: Context, changes: PendingChanges?) {
        val editor = prefs(ctx).edit()
        if (changes == null) {
            editor.remove(KEY_PENDING_CHANGES)
        } else {
            val obj = JSONObject().apply {
                put("added",       changes.added)
                put("rescheduled", changes.rescheduled)
                put("cancelled",   changes.cancelled)
                put("matchupSet",  changes.matchupSet)
            }
            editor.putString(KEY_PENDING_CHANGES, obj.toString())
        }
        editor.apply()
    }

    // ── Format migration ──────────────────────────────────────────────────────

    /**
     * Clears the stored game fingerprints and conflict count if the scraper format version
     * changed (e.g. from HTML table to ICS feed). This prevents a spurious "all games new /
     * all games cancelled" notification on the first sync after an update.
     */
    fun clearFingerprintsIfFormatChanged(ctx: Context) {
        val stored = prefs(ctx).getInt(KEY_SCHEDULE_FORMAT, 1)
        if (stored != CURRENT_FORMAT) {
            prefs(ctx).edit()
                .remove(KEY_FINGERPRINTS)
                .remove(KEY_CONFLICT_COUNT)
                // Rink and time strings come from the same scraper, so a stale playoff baseline
                // would read as every projected slot having moved.
                .remove(KEY_PLAYOFF_SLOTS)
                .putInt(KEY_SCHEDULE_FORMAT, CURRENT_FORMAT)
                .apply()
        }
    }

    // ── Season rollover ───────────────────────────────────────────────────────

    /** The SIAHL season the stored baselines belong to, or null if none has been recorded yet. */
    fun getActiveSeasonId(ctx: Context): String? =
        prefs(ctx).getString(KEY_ACTIVE_SEASON, null)

    /**
     * Records the season the schedule is being pulled for and, when it changes, clears the same
     * baselines as [clearFingerprintsIfFormatChanged]. A new season replaces every game id at once;
     * without this the first sync afterwards would report the entire previous season as cancelled
     * and every projected playoff slot as moved. The calendar sync still runs and quietly drops the
     * finished season's events. No-ops when [seasonId] is null so a failed season lookup never
     * discards a valid baseline.
     */
    fun clearBaselinesIfSeasonChanged(ctx: Context, seasonId: String?) {
        if (seasonId.isNullOrBlank()) return
        val previous = prefs(ctx).getString(KEY_ACTIVE_SEASON, null)
        val editor = prefs(ctx).edit().putString(KEY_ACTIVE_SEASON, seasonId)
        if (previous != null && previous != seasonId) {
            editor.remove(KEY_FINGERPRINTS)
                .remove(KEY_CONFLICT_COUNT)
                .remove(KEY_PLAYOFF_SLOTS)
        }
        editor.apply()
    }

    // ── Conflict count (last known count; -1 = never checked) ────────────────

    fun getConflictCount(ctx: Context): Int =
        prefs(ctx).getInt(KEY_CONFLICT_COUNT, -1)

    fun setConflictCount(ctx: Context, count: Int) {
        prefs(ctx).edit().putInt(KEY_CONFLICT_COUNT, count).apply()
    }

    // ── Playoff projections (slot key → projected matchup) ────────────────────

    /**
     * Cached so the schedule shows projected playoff matchups the moment it opens, and keeps
     * showing them if a later standings fetch fails. Refreshed on every sync, foreground or
     * background. Keys embed the division, start time and rink, so entries for a slot that moved
     * simply stop matching rather than showing the wrong matchup.
     */
    fun getPlayoffProjections(ctx: Context): Map<String, PlayoffProjection> {
        val json = prefs(ctx).getString(KEY_PROJECTIONS, null) ?: return emptyMap()
        return try {
            val root = JSONObject(json)
            buildMap {
                for (key in root.keys()) {
                    val obj = root.getJSONObject(key)
                    put(key, PlayoffProjection(
                        roundLabel = obj.optString("round"),
                        away       = readSide(obj.getJSONObject("away")),
                        home       = readSide(obj.getJSONObject("home"))
                    ))
                }
            }
        } catch (_: Exception) { emptyMap() }
    }

    fun setPlayoffProjections(ctx: Context, projections: Map<String, PlayoffProjection>) {
        val root = JSONObject()
        for ((key, projection) in projections) {
            root.put(key, JSONObject().apply {
                put("round", projection.roundLabel)
                put("away",  writeSide(projection.away))
                put("home",  writeSide(projection.home))
            })
        }
        prefs(ctx).edit()
            .putString(KEY_PROJECTIONS, root.toString())
            .putLong(KEY_PROJECTIONS_AT, System.currentTimeMillis())
            .apply()
    }

    /** When the projections were last refreshed, or 0 if never. */
    fun getPlayoffProjectionsAt(ctx: Context): Long =
        prefs(ctx).getLong(KEY_PROJECTIONS_AT, 0L)

    private fun readSide(obj: JSONObject) = PlayoffSide(
        teamName    = obj.optString("team"),
        seed        = obj.optInt("seed", 0).takeIf { it > 0 },
        sourceLabel = obj.optString("source"),
        isProjected = obj.optBoolean("projected", true)
    )

    private fun writeSide(side: PlayoffSide) = JSONObject().apply {
        put("team",      side.teamName)
        put("seed",      side.seed ?: 0)
        put("source",    side.sourceLabel)
        put("projected", side.isProjected)
    }

    // ── Projected playoff openers (team → "startMs|rink|opponent") ────────────

    /**
     * Last known projected opening playoff game per team, so the next sync can tell whether the
     * standings moved a team into a different bracket slot. The schedule feed can't answer that —
     * an unseeded playoff slot looks identical either way — so it needs its own baseline rather
     * than riding along with the game fingerprints.
     */
    fun getPlayoffSlotSnapshot(ctx: Context): Map<String, String> =
        getStringMap(ctx, KEY_PLAYOFF_SLOTS)

    fun setPlayoffSlotSnapshot(ctx: Context, snapshot: Map<String, String>) {
        setStringMap(ctx, KEY_PLAYOFF_SLOTS, snapshot)
    }

    // ── Game fingerprints (gameId → "startMs|rink|away@home") ─────────────────

    fun getGameFingerprints(ctx: Context): Map<String, String> =
        getStringMap(ctx, KEY_FINGERPRINTS)

    fun setGameFingerprints(ctx: Context, fingerprints: Map<String, String>) {
        setStringMap(ctx, KEY_FINGERPRINTS, fingerprints)
    }

    private fun getStringMap(ctx: Context, key: String): Map<String, String> {
        val json = prefs(ctx).getString(key, null) ?: return emptyMap()
        return try {
            val obj = JSONObject(json)
            buildMap { obj.keys().forEach { k -> put(k, obj.getString(k)) } }
        } catch (_: Exception) { emptyMap() }
    }

    private fun setStringMap(ctx: Context, key: String, values: Map<String, String>) {
        val obj = JSONObject().also { o -> values.forEach { (k, v) -> o.put(k, v) } }
        prefs(ctx).edit().putString(key, obj.toString()).apply()
    }
}
