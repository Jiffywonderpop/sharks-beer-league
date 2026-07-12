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
import com.sharks.beerleague.network.ScheduleScraper
import com.sharks.beerleague.storage.PendingChanges
import com.sharks.beerleague.storage.Prefs
import com.sharks.beerleague.storage.SyncState
import java.util.concurrent.TimeUnit

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        private const val WORK_NAME          = "sharks_schedule_sync"
        private const val CHANNEL_ID         = "sharks_schedule_changes"
        private const val CHANNEL_ID_CONFLICT = "sharks_game_conflicts"
        private const val NOTIF_ID           = 1001
        private const val NOTIF_ID_CONFLICT  = 1002
        private const val PENDING_REQ_SCHEDULE  = 100
        private const val PENDING_REQ_CONFLICT  = 101

        /** Enqueue a 6-hour repeating sync (no-op if already enqueued with KEEP policy). */
        fun schedule(ctx: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** Cancel the background sync. */
        fun cancel(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
        }
    }

    // ── Worker body ───────────────────────────────────────────────────────────

    override suspend fun doWork(): Result {
        val ctx   = applicationContext
        val teams = Prefs.getSelectedTeams(ctx)
        if (teams.isEmpty()) return Result.success()

        // Discard fingerprints built from the old HTML scraper so we don't get a
        // spurious "all games new / all games cancelled" notification on first run.
        Prefs.clearFingerprintsIfFormatChanged(ctx)

        val games = ScheduleScraper.fetchSchedule()
            .getOrElse { err ->
                Prefs.setSyncState(ctx, Prefs.getSyncState(ctx).copy(
                    lastError = err.message ?: "Fetch failed"))
                return Result.retry()
            }

        val myGames = games.filter { it.awayTeam in teams || it.homeTeam in teams }
        val oldFingerprints = Prefs.getGameFingerprints(ctx)
        val changes = ChangeDetector.detect(oldFingerprints, myGames)

        return try {
            val calendarId = CalendarSync.findOrCreateCalendar(ctx)
            CalendarSync.syncEvents(ctx, calendarId, myGames)

            Prefs.setGameFingerprints(ctx,
                myGames.associate { it.gameId to ChangeDetector.fingerprint(it) })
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

        val parts = buildList {
            if (changes.added > 0)
                add("${changes.added} new game${if (changes.added > 1) "s" else ""}")
            if (changes.rescheduled > 0)
                add("${changes.rescheduled} rescheduled")
            if (changes.cancelled > 0)
                add("${changes.cancelled} cancelled")
        }

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_calendar_small)
            .setContentTitle("Schedule Updated")
            .setContentText(parts.joinToString(", "))
            .setContentIntent(buildOpenSchedulePendingIntent(ctx, PENDING_REQ_SCHEDULE))
            .setAutoCancel(true)
            .build()

        try {
            nm.notify(NOTIF_ID, notif)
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
