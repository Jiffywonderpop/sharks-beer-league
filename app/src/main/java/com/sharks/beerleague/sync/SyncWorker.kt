package com.sharks.beerleague.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.*
import com.sharks.beerleague.MainActivity
import com.sharks.beerleague.R
import com.sharks.beerleague.model.Game
import com.sharks.beerleague.model.PlayoffProjection
import com.sharks.beerleague.network.ScheduleScraper
import com.sharks.beerleague.network.SeasonResolver
import com.sharks.beerleague.network.StandingsScraper
import com.sharks.beerleague.storage.PendingChanges
import com.sharks.beerleague.storage.Prefs
import com.sharks.beerleague.storage.SyncState
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        private const val WORK_NAME          = "sharks_schedule_sync"
        private const val CHANNEL_ID         = "sharks_schedule_changes"
        private const val CHANNEL_ID_CONFLICT = "sharks_game_conflicts"
        private const val CHANNEL_ID_PLAYOFF  = "sharks_playoff_bracket"
        private const val NOTIF_ID           = 1001
        private const val NOTIF_ID_CONFLICT  = 1002
        private const val NOTIF_ID_PLAYOFF   = 1003
        private const val PENDING_REQ_SCHEDULE  = 100
        private const val PENDING_REQ_CONFLICT  = 101
        private const val PENDING_REQ_PLAYOFF   = 102

        private const val TAG_POSTGAME              = "sharks_playoff_postgame"
        private const val WORK_NAME_POSTGAME_PREFIX = "sharks_playoff_postgame_"
        private const val GAME_DURATION_MS           = 90 * 60 * 1000L
        // Gives the league a little time to post the result before we go check the bracket again.
        private const val POST_GAME_BUFFER_MS        = 20 * 60 * 1000L

        /**
         * Enqueue (or re-arm) the 6-hour repeating sync. Uses UPDATE rather than KEEP so a call on
         * app launch revives the periodic work if a past run left it in a terminal state — see the
         * note on [doWork] about never returning [Result.failure] from periodic work. For a healthy
         * worker the request is identical each time, so UPDATE is a no-op and the schedule doesn't
         * drift.
         */
        fun schedule(ctx: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        /** Cancel the background sync, including any pending post-game playoff checks. */
        fun cancel(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
            WorkManager.getInstance(ctx).cancelAllWorkByTag(TAG_POSTGAME)
        }

        /**
         * Beyond the periodic 6-hour sync, queue a one-off sync shortly after each of [playoffGames]
         * is expected to finish. Standings and bracket seeding only move once a playoff game is
         * played, and waiting up to 6 hours for the next periodic run to notice would sit on that
         * news for most of an evening. Each request is keyed to its game id with REPLACE, so
         * re-running this on every sync just re-times it if the slot moves, instead of piling up
         * duplicates.
         */
        fun schedulePostGameSyncs(ctx: Context, playoffGames: List<Game>) {
            val now = System.currentTimeMillis()
            for (game in playoffGames) {
                if (game.startTimeMs <= 0L) continue
                val triggerAt = game.startTimeMs + GAME_DURATION_MS + POST_GAME_BUFFER_MS
                if (triggerAt <= now) continue

                val request = OneTimeWorkRequestBuilder<SyncWorker>()
                    .setInitialDelay(triggerAt - now, TimeUnit.MILLISECONDS)
                    .addTag(TAG_POSTGAME)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build()
                    )
                    .build()
                WorkManager.getInstance(ctx).enqueueUniqueWork(
                    "$WORK_NAME_POSTGAME_PREFIX${game.gameId}",
                    ExistingWorkPolicy.REPLACE,
                    request
                )
            }
        }
    }

    // ── Worker body ───────────────────────────────────────────────────────────

    /**
     * WorkManager runs periodic work again only after [Result.success] or [Result.retry]; a single
     * [Result.failure] marks the periodic work terminally FAILED and it never fires again. So every
     * path here resolves to success or retry, and the whole body is wrapped so an unexpected
     * exception (a content-provider hiccup, a parse edge case) becomes a retry instead of an
     * uncaught throwable, which CoroutineWorker would otherwise surface as failure.
     */
    override suspend fun doWork(): Result =
        try {
            runSync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Prefs.setSyncState(applicationContext, Prefs.getSyncState(applicationContext).copy(
                lastError = e.message ?: "Sync failed"))
            Result.retry()
        }

    private suspend fun runSync(): Result {
        val ctx   = applicationContext
        val teams = Prefs.getSelectedTeams(ctx)
        if (teams.isEmpty()) return Result.success()

        // Discard fingerprints built from the old HTML scraper so we don't get a
        // spurious "all games new / all games cancelled" notification on first run.
        Prefs.clearFingerprintsIfFormatChanged(ctx)

        // Same treatment when the league rolls over to a new season: every game id changes at once.
        val seasonId = SeasonResolver.resolveCurrentSeasonId()
        Prefs.clearBaselinesIfSeasonChanged(ctx, seasonId)

        val games = ScheduleScraper.fetchSchedule(seasonId)
            .getOrElse { err ->
                Prefs.setSyncState(ctx, Prefs.getSyncState(ctx).copy(
                    lastError = err.message ?: "Fetch failed"))
                return Result.retry()
            }

        val myGames = games.filter { it.awayTeam in teams || it.homeTeam in teams }
        val oldFingerprints = Prefs.getGameFingerprints(ctx)
        val changes = ChangeDetector.detect(oldFingerprints, myGames)

        // Standings move as the season plays out, so the projected bracket is refreshed on the same
        // cadence as the schedule itself, and each team's projected opening playoff game goes onto
        // the calendar alongside its real games.
        val projections  = refreshPlayoffProjections(ctx, games, myGames)
        val openers      = PlayoffPlaceholders.projectedOpeners(
            StandingsScraper.applyTo(games, projections), teams)
        val placeholders = PlayoffPlaceholders.forCalendar(openers)

        // Seeding changes never touch the feed — the slot reads "playoff ice, teams TBD" either
        // way — so they're compared against their own baseline rather than the game fingerprints.
        val playoffSnapshot = Prefs.getPlayoffSlotSnapshot(ctx)
        val playoffChanges  = PlayoffChangeDetector.detect(playoffSnapshot, openers)

        // A result only moves the bracket once a playoff game is actually played, so this is
        // scheduled regardless of how the calendar sync below turns out.
        schedulePostGameSyncs(ctx, myGames.filter { it.isPlayoff } + placeholders)

        val calendarId = CalendarSync.findGoogleCalendar(ctx)
        if (calendarId == null) {
            // Not a transient error to back off and retry against, but never Result.failure() — that
            // would kill the periodic work for good. Record it for the UI and wait for the next run;
            // the calendar will be there once a Google account with sync is set up on the device.
            Prefs.setSyncState(ctx, Prefs.getSyncState(ctx).copy(
                lastError = "No Google account calendar found on this device"))
            return Result.success()
        }

        return try {
            CalendarSync.syncEvents(ctx, calendarId, myGames + placeholders)

            Prefs.setGameFingerprints(ctx,
                myGames.associate { it.gameId to ChangeDetector.fingerprint(it) })
            Prefs.setPlayoffSlotSnapshot(ctx,
                PlayoffChangeDetector.nextSnapshot(playoffSnapshot, openers, teams))
            Prefs.setSyncState(ctx, SyncState(
                calendarId   = calendarId,
                lastSyncedAt = System.currentTimeMillis(),
                lastError    = null,
                syncedTeams  = teams.toList()
            ))

            if (changes != null) {
                Prefs.setPendingChanges(ctx, changes)
                postScheduleNotification(ctx, changes)
            }

            if (playoffChanges.isNotEmpty()) {
                postPlayoffNotification(ctx, playoffChanges)
            }

            val conflictCount = ChangeDetector.detectConflicts(myGames)
            val prevConflictCount = Prefs.getConflictCount(ctx)
            Prefs.setConflictCount(ctx, conflictCount)
            if (conflictCount > 0 && conflictCount != prevConflictCount) {
                postConflictNotification(ctx, conflictCount)
            }

            Result.success()
        } catch (e: Exception) {
            Prefs.setSyncState(ctx, Prefs.getSyncState(ctx).copy(
                lastError = e.message ?: "Sync failed"))
            Result.retry()
        }
    }

    // ── Playoff projections ───────────────────────────────────────────────────

    /**
     * Refreshes the projected playoff bracket for the divisions the user plays in and caches it for
     * the schedule screen. A standings outage falls back to the last known projections rather than
     * returning nothing: an empty result would drop the placeholders out of the sync, and
     * CalendarSync would delete the user's playoff entry over a transient network error.
     */
    private suspend fun refreshPlayoffProjections(
        ctx: Context,
        allGames: List<Game>,
        myGames: List<Game>
    ): Map<String, PlayoffProjection> {
        val myDivisions = myGames.map { it.division }.toSet()
        if (myDivisions.isEmpty()) return emptyMap()

        return StandingsScraper.fetchProjections(allGames.filter { it.division in myDivisions })
            .onSuccess { Prefs.setPlayoffProjections(ctx, it) }
            .getOrElse { Prefs.getPlayoffProjections(ctx) }
    }

    // ── Notifications ─────────────────────────────────────────────────────────

    private fun buildOpenSchedulePendingIntent(ctx: Context, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_SCHEDULE, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureChannel(
        nm: NotificationManager,
        channelId: String,
        name: String,
        description: String,
        importance: Int = NotificationManager.IMPORTANCE_DEFAULT
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, name, importance)
                    .apply { this.description = description }
            )
        }
    }

    private fun postScheduleNotification(ctx: Context, changes: PendingChanges) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm, CHANNEL_ID, "Schedule Changes",
            "Alerts when the SIAHL schedule changes")

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_calendar_small)
            .setContentTitle("Schedule Updated")
            .setContentText(changes.summaryParts().joinToString(", "))
            .setContentIntent(buildOpenSchedulePendingIntent(ctx, PENDING_REQ_SCHEDULE))
            .setAutoCancel(true)
            .build()

        try {
            nm.notify(NOTIF_ID, notif)
        } catch (_: SecurityException) { }
    }

    /**
     * Tells the user their projected playoff game moved. Each line names the team, because someone
     * following two teams can't otherwise tell which bracket shifted, and carries the new date,
     * time and rink so the notification stands on its own.
     */
    private fun postPlayoffNotification(ctx: Context, changes: List<PlayoffChangeDetector.Change>) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm, CHANNEL_ID_PLAYOFF, "Playoff Bracket",
            "Alerts when standings move your projected playoff matchup")

        val lines = changes.map { it.description }
        val title = if (changes.size == 1 && !changes.first().movedIce)
            "Playoff Matchup Changed"
        else
            "Playoff Schedule Changed"

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID_PLAYOFF)
            .setSmallIcon(R.drawable.ic_calendar_small)
            .setContentTitle(title)
            .setContentText(lines.first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            .setContentIntent(buildOpenSchedulePendingIntent(ctx, PENDING_REQ_PLAYOFF))
            .setAutoCancel(true)
            .build()

        try {
            nm.notify(NOTIF_ID_PLAYOFF, notif)
        } catch (_: SecurityException) { }
    }

    private fun postConflictNotification(ctx: Context, conflictCount: Int) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm, CHANNEL_ID_CONFLICT, "Game Conflicts",
            "Alerts when your upcoming games have overlapping times",
            NotificationManager.IMPORTANCE_HIGH)

        val text = if (conflictCount == 1)
            "Two of your games overlap — tap to view schedule"
        else
            "$conflictCount of your games overlap — tap to view schedule"

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID_CONFLICT)
            .setSmallIcon(R.drawable.ic_calendar_small)
            .setContentTitle("Game Conflict${if (conflictCount > 1) "s" else ""} Detected")
            .setContentText(text)
            .setContentIntent(buildOpenSchedulePendingIntent(ctx, PENDING_REQ_CONFLICT))
            .setAutoCancel(true)
            .build()

        try {
            nm.notify(NOTIF_ID_CONFLICT, notif)
        } catch (_: SecurityException) { }
    }
}
