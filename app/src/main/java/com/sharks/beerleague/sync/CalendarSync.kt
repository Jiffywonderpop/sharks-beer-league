package com.sharks.beerleague.sync

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import com.sharks.beerleague.model.Game

data class SyncCounts(val created: Int, val updated: Int, val deleted: Int)

object CalendarSync {

    private const val GOOGLE_ACCOUNT_TYPE = "com.google"
    /** Tags our events on the user's own Google calendar so we can find them again on the next sync. */
    private const val EXT_PROP_NAME = "com.sharks.beerleague.gameId"
    private const val GAME_DURATION_MS = 90 * 60 * 1000L
    private const val TZ_LA = "America/Los_Angeles"

    // ── Calendar ──────────────────────────────────────────────────────────────

    /**
     * Finds a calendar belonging to a Google account already set up on this device, so events land
     * in the user's real Google Calendar and sync to the cloud through Android's own Google account
     * sync — no separate calendar is created, and no sign-in flow is needed.
     *
     * Prefers the account's own primary calendar (owner_account == account_name) over a secondary or
     * shared one, and requires at least contributor access so we can actually write to it. Returns
     * null if no Google account calendar is available (e.g. no Google account on the device, or
     * calendar sync is disabled for it).
     */
    fun findGoogleCalendar(ctx: Context): Long? {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.OWNER_ACCOUNT,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        val selection = "${CalendarContract.Calendars.ACCOUNT_TYPE} = ? AND " +
                        "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?"
        val args = arrayOf(
            GOOGLE_ACCOUNT_TYPE,
            CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()
        )

        data class Candidate(val id: Long, val isPrimary: Boolean, val accessLevel: Int)
        val candidates = mutableListOf<Candidate>()

        ctx.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI, projection, selection, args, null
        )?.use { c ->
            val idCol      = c.getColumnIndex(CalendarContract.Calendars._ID)
            val accNameCol = c.getColumnIndex(CalendarContract.Calendars.ACCOUNT_NAME)
            val ownerCol   = c.getColumnIndex(CalendarContract.Calendars.OWNER_ACCOUNT)
            val accessCol  = c.getColumnIndex(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL)

            while (c.moveToNext()) {
                candidates.add(Candidate(
                    id          = c.getLong(idCol),
                    isPrimary   = c.getString(accNameCol) == c.getString(ownerCol),
                    accessLevel = c.getInt(accessCol)
                ))
            }
        }

        return candidates
            .sortedWith(compareByDescending<Candidate> { it.isPrimary }.thenByDescending { it.accessLevel })
            .firstOrNull()?.id
    }

    // ── Events ────────────────────────────────────────────────────────────────

    /**
     * Sync [games] into the given calendar:
     * - Insert events that don't exist yet
     * - Update events whose time or location changed
     * - Delete events that are no longer in [games]
     *
     * Events are inserted as a normal app write (not a sync adapter), so Android marks them dirty and
     * the Google account's own sync adapter pushes them up to the cloud on its usual schedule.
     */
    fun syncEvents(ctx: Context, calendarId: Long, games: List<Game>): SyncCounts {
        val existing = loadExistingEvents(ctx, calendarId)
        val accountName = getAccountName(ctx, calendarId)

        var created = 0
        var updated = 0

        for (game in games) {
            if (game.startTimeMs == 0L) continue
            val values = buildEventValues(calendarId, game)

            val ev = existing.remove(game.gameId)
            if (ev == null) {
                val uri = ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
                val eventId = uri?.let { ContentUris.parseId(it) }
                if (eventId != null && accountName != null) {
                    val extValues = ContentValues().apply {
                        put(CalendarContract.ExtendedProperties.EVENT_ID, eventId)
                        put(CalendarContract.ExtendedProperties.NAME, EXT_PROP_NAME)
                        put(CalendarContract.ExtendedProperties.VALUE, game.gameId)
                    }
                    // The extended properties table can only be written by a caller presenting
                    // itself as the calendar's sync adapter (CALLER_IS_SYNCADAPTER + matching
                    // account) — a plain app write is rejected even though the same isn't true
                    // of the Events table. WRITE_CALENDAR is enough to claim this; we don't need
                    // to actually be Google's registered sync adapter.
                    ctx.contentResolver.insert(
                        asSyncAdapter(CalendarContract.ExtendedProperties.CONTENT_URI, accountName),
                        extValues)
                }
                created++
            } else if (ev.needsUpdate(game)) {
                ctx.contentResolver.update(
                    ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ev.id),
                    values, null, null)
                updated++
            }
        }

        // Whatever remains in `existing` was not in `games` — delete it
        var deleted = 0
        for ((_, ev) in existing) {
            ctx.contentResolver.delete(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ev.id),
                null, null)
            deleted++
        }

        return SyncCounts(created, updated, deleted)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun getAccountName(ctx: Context, calendarId: Long): String? {
        return ctx.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars.ACCOUNT_NAME),
            "${CalendarContract.Calendars._ID} = ?",
            arrayOf(calendarId.toString()),
            null
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }

    /** Marks [uri] as a sync-adapter request so writes to sync-adapter-only tables are allowed. */
    private fun asSyncAdapter(uri: Uri, accountName: String): Uri =
        uri.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, accountName)
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, GOOGLE_ACCOUNT_TYPE)
            .build()

    /**
     * Finds our own events on [calendarId] by looking up the extended property we tag them with,
     * since a normal (non-sync-adapter) write doesn't own `_SYNC_ID` — that belongs to whichever
     * sync adapter owns the calendar (Google's, here).
     */
    private fun loadExistingEvents(ctx: Context, calendarId: Long): MutableMap<String, ExistingEvent> {
        val gameIdByEventId = mutableMapOf<Long, String>()
        ctx.contentResolver.query(
            CalendarContract.ExtendedProperties.CONTENT_URI,
            arrayOf(CalendarContract.ExtendedProperties.EVENT_ID, CalendarContract.ExtendedProperties.VALUE),
            "${CalendarContract.ExtendedProperties.NAME} = ?",
            arrayOf(EXT_PROP_NAME),
            null
        )?.use { c ->
            val eidCol = c.getColumnIndex(CalendarContract.ExtendedProperties.EVENT_ID)
            val valCol = c.getColumnIndex(CalendarContract.ExtendedProperties.VALUE)
            while (c.moveToNext()) {
                gameIdByEventId[c.getLong(eidCol)] = c.getString(valCol)
            }
        }
        if (gameIdByEventId.isEmpty()) return mutableMapOf()

        val projection = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.EVENT_LOCATION,
        )
        val selection = "${CalendarContract.Events.CALENDAR_ID} = ? AND " +
                        "${CalendarContract.Events.DELETED} = 0"
        val map = mutableMapOf<String, ExistingEvent>()

        ctx.contentResolver.query(
            CalendarContract.Events.CONTENT_URI,
            projection, selection, arrayOf(calendarId.toString()), null
        )?.use { c ->
            val idCol  = c.getColumnIndex(CalendarContract.Events._ID)
            val titCol = c.getColumnIndex(CalendarContract.Events.TITLE)
            val dtCol  = c.getColumnIndex(CalendarContract.Events.DTSTART)
            val locCol = c.getColumnIndex(CalendarContract.Events.EVENT_LOCATION)

            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val gameId = gameIdByEventId[id] ?: continue
                map[gameId] = ExistingEvent(
                    id       = id,
                    title    = c.getString(titCol) ?: "",
                    dtStart  = c.getLong(dtCol),
                    location = c.getString(locCol) ?: "",
                )
            }
        }
        return map
    }

    private fun buildEventValues(calendarId: Long, game: Game) = ContentValues().apply {
        put(CalendarContract.Events.CALENDAR_ID,    calendarId)
        put(CalendarContract.Events.TITLE,          game.title)
        put(CalendarContract.Events.DTSTART,        game.startTimeMs)
        put(CalendarContract.Events.DTEND,          game.startTimeMs + GAME_DURATION_MS)
        put(CalendarContract.Events.EVENT_TIMEZONE, TZ_LA)
        put(CalendarContract.Events.EVENT_LOCATION, formatRinkLocation(game.rink))
        put(CalendarContract.Events.DESCRIPTION, buildString {
            append("Division: ${game.division}\n")
            append("Game ID: ${game.gameId}\n")
            game.projection?.takeIf { it.isProjected }?.let { p ->
                append("${p.roundLabel} — projected from the current standings. ")
                append("The date, time and rink update automatically if the seeding changes.\n")
            }
            append("via SIAHL Beer League")
        })
    }

    private fun ExistingEvent.needsUpdate(game: Game): Boolean {
        val expectedTitle    = game.title
        val expectedLocation = formatRinkLocation(game.rink)
        return title != expectedTitle || dtStart != game.startTimeMs || location != expectedLocation
    }

    fun formatRinkLocation(rink: String): String = when {
        // Short names from the current ICS feed
        rink == "Tech CU" ->
            "$rink — Tech CU Arena, 525 W Santa Clara St, San Jose, CA 95113"
        rink in setOf("Grey", "Orange (N)", "Black (E)", "White (C)", "Sharks") ->
            "$rink — Sharks Ice at San Jose, 1500 S 10th St, San Jose, CA 95112"
        // Legacy full names from the old HTML feed
        rink.contains("San Jose", ignoreCase = true) ->
            "$rink — Sharks Ice at San Jose, 1500 S 10th St, San Jose, CA 95112"
        rink.contains("Fremont", ignoreCase = true) ->
            "$rink — Solar4America Ice at Fremont, 44388 Old Warm Springs Blvd, Fremont, CA 94538"
        rink.contains("Oakland", ignoreCase = true) ->
            "$rink — Oakland Ice Center, 519 18th St, Oakland, CA 94612"
        else -> rink
    }

    private data class ExistingEvent(
        val id: Long,
        val title: String,
        val dtStart: Long,
        val location: String,
    )
}
