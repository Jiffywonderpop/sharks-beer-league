package com.sharks.beerleague.sync

import com.sharks.beerleague.model.Game
import com.sharks.beerleague.storage.PendingChanges

object ChangeDetector {

    private const val GAME_DURATION_MS = 90 * 60 * 1000L

    /** Stable fingerprint for a game — changes if the time or rink changes. */
    fun fingerprint(game: Game): String = "${game.startTimeMs}|${game.rink}"

    /**
     * Compare a previous fingerprint snapshot against the current game list.
     * Returns null if there are no changes or if [oldFingerprints] is empty
     * (first run — no baseline to compare against).
     */
    fun detect(oldFingerprints: Map<String, String>, newGames: List<Game>): PendingChanges? {
        if (oldFingerprints.isEmpty()) return null

        val newMap = newGames.associate { it.gameId to fingerprint(it) }

        val added       = newMap.keys.count       { it !in oldFingerprints }
        val rescheduled = newMap.entries.count    { (id, fp) -> id in oldFingerprints && oldFingerprints[id] != fp }
        val cancelled   = oldFingerprints.keys.count { it !in newMap }

        return if (added > 0 || rescheduled > 0 || cancelled > 0)
            PendingChanges(added, rescheduled, cancelled)
        else
            null
    }

    /**
     * Returns the number of upcoming game pairs that overlap (start within 90 min of each other).
     * Only considers games with a valid start time in the future.
     */
    fun detectConflicts(games: List<Game>): Int {
        val upcoming = games
            .filter { it.startTimeMs > System.currentTimeMillis() }
            .sortedBy { it.startTimeMs }
        var conflicts = 0
        for (i in upcoming.indices) {
            for (j in i + 1 until upcoming.size) {
                if (upcoming[j].startTimeMs < upcoming[i].startTimeMs + GAME_DURATION_MS) {
                    conflicts++
                } else {
                    break
                }
            }
        }
        return conflicts
    }
}
