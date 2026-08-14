package com.sharks.beerleague.sync

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import com.sharks.beerleague.model.Game

data class SyncCounts(val created: Int, val updated: Int, val deleted: Int)

object CalendarSync {

    private const val ACCOUNT_NAME  = "sharks.beerleague"
    private const val ACCOUNT_TYPE  = CalendarContract.ACCOUNT_TYPE_LOCAL
    private const val CALENDAR_NAME = "Sharks Hockey Schedule"
    private const val CALENDAR_COLOR = 0xFF007A87.toInt()
    private const val GAME_DURATION_MS = 90 * 60 * 1000L
    private const val TZ_LA = "America/Los_Angeles"

    // ── Calendar ──────────────────────────────────────────────────────────────

    /** Returns the ID of the "Sharks Hockey Schedule" local calendar, creating it if absent. */
    fun findOrCreateCalendar(ctx: Context): Long {
        val projection = arrayOf(CalendarContract.Calendars._ID)
        val selection  = "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND " +
                         "${CalendarContract.Calendars.ACCOUNT_TYPE} = ?"
        ctx.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection, selection,
            arrayOf(ACCOUNT_NAME, ACCOUNT_TYPE),
            null
        )?.use { c -> if (c.moveToFirst()) return c.getLong(0) }

        return createCalendar(ctx)
    }

    private fun createCalendar(ctx: Context): Long {
        val values = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME,           ACCOUNT_NAME)
            put(CalendarContract.Calendars.ACCOUNT_TYPE,           ACCOUNT_TYPE)
            put(CalendarContract.Calendars.NAME,                   CALENDAR_NAME)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,  CALENDAR_NAME)
            put(CalendarContract.Calendars.CALENDAR_COLOR,         CALENDAR_COLOR)
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                CalendarContract.Calendars.CAL_ACCESS_OWNER)
            put(CalendarContract.Calendars.OWNER_ACCOUNT,  ACCOUNT_NAME)
            put(CalendarContract.Calendars.SYNC_EVENTS,    1)
            put(CalendarContract.Calendars.VISIBLE,        1)
        }
        val uri  = CalendarContract.Calendars.CONTENT_URI.asSyncAdapter()
        val result = ctx.contentResolver.insert(uri, values)
            ?: error("Failed to create calendar")
        return ContentUris.parseId(result)
    }

    // ── Events ────────────────────────────────────────────────────────────────

    /**
     * Sync [games] into the given calendar:
     * - Insert events that don't exist yet
     * - Update events whose time or location changed
     * - Delete events that are no longer in [games]
     */
    fun syncEvents(ctx: Context, calendarId: Long, games: List<Game>): SyncCounts {
        val existing = loadExistingEvents(ctx, calendarId)

        var created = 0
        var updated = 0

        for (game in games) {
            if (game.startTimeMs == 0L) continue
            val syncId = "siahl-game-${game.gameId}"
            val values = buildEventValues(calendarId, game)

            val ev = existing.remove(syncId)
            if (ev == null) {
                values.put(CalendarContract.Events._SYNC_ID, syncId)
                ctx.contentResolver.insert(
                    CalendarContract.Events.CONTENT_URI.asSyncAdapter(), values)
                created++
            } else if (ev.needsUpdate(game)) {
                ctx.contentResolver.update(
                    ContentUris.withAppendedId(
                        CalendarContract.Events.CONTENT_URI, ev.id).asSyncAdapter(),
                    values, null, null)
                updated++
            }
        }

        // Whatever remains in `existing` was not in `games` — delete it
        var deleted = 0
        for ((_, ev) in existing) {
            ctx.contentResolver.delete(
                ContentUris.withAppendedId(
                    CalendarContract.Events.CONTENT_URI, ev.id).asSyncAdapter(),
                null, null)
            deleted++
        }

        return SyncCounts(created, updated, deleted)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun loadExistingEvents(ctx: Context, calendarId: Long): MutableMap<String, ExistingEvent> {
        val projection = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events._SYNC_ID,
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
            val synCol = c.getColumnIndex(CalendarContract.Events._SYNC_ID)
            val titCol = c.getColumnIndex(CalendarContract.Events.TITLE)
            val dtCol  = c.getColumnIndex(CalendarContract.Events.DTSTART)
            val locCol = c.getColumnIndex(CalendarContract.Events.EVENT_LOCATION)

            while (c.moveToNext()) {
                val syncId = c.getString(synCol) ?: continue
                map[syncId] = ExistingEvent(
                    id       = c.getLong(idCol),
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

    /** Appends sync-adapter query params to a CalendarContract URI. */
    private fun Uri.asSyncAdapter(): Uri = buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT_NAME)
        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, ACCOUNT_TYPE)
        .build()

    private data class ExistingEvent(
        val id: Long,
        val title: String,
        val dtStart: Long,
        val location: String,
    )
}
