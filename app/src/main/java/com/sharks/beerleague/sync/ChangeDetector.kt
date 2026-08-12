package com.sharks.beerleague.sync

import com.sharks.beerleague.model.Game
import com.sharks.beerleague.storage.PendingChanges

object ChangeDetector {

    private const val GAME_DURATION_MS = 90 * 60 * 1000L

    /**
     * Stable fingerprint for a game: "startTimeMs|rink|away@home". Changes if the game is moved
     * or if the matchup changes — the latter is how a playoff slot announces its seeding, since
     * SIAHL publishes the ice time first and fills the teams in later. None of the three parts
     * ever contains a "|" in this feed.
     */
    fun fingerprint(game: Game): String =
        "${game.startTimeMs}|${game.rink}|${game.awayTeam}@${game.homeTeam}"

    /** "startTimeMs|rink" — when this changes, the game itself moved. */
    private fun slotOf(fingerprint: String): String = fingerprint.substringBeforeLast('|')

    /** "away@home" — empty on either side means the league hasn't seeded that spot yet. */
    private fun matchupOf(fingerprint: String): String = fingerprint.substringAfterLast('|')

    private fun hasUnseededSide(matchup: String): Boolean {
        val at = matchup.lastIndexOf('@')
        return at <= 0 || at == matchup.length - 1
    }

    /**
     * Compare a previous fingerprint snapshot against the current game list.
     * Returns null if there are no changes or if [oldFingerprints] is empty
     * (first run — no baseline to compare against).
     */
    fun detect(oldFingerprints: Map<String, String>, newGames: List<Game>): PendingChanges? {
        if (oldFingerprints.isEmpty()) return null

        val newMap = newGames.associate { it.gameId to fingerprint(it) }

        val added     = newMap.keys.count           { it !in oldFingerprints }
        val cancelled = oldFingerprints.keys.count  { it !in newMap }

        var rescheduled = 0
        var matchupSet  = 0
        for ((id, newFp) in newMap) {
            val oldFp = oldFingerprints[id] ?: continue
            if (oldFp == newFp) continue
            when {
                // Moved to a different time or sheet of ice.
                slotOf(oldFp) != slotOf(newFp)          -> rescheduled++
                // Same slot, but an opponent that used to be TBD now has a name.
                hasUnseededSide(matchupOf(oldFp))       -> matchupSet++
                // Same slot, opponent swapped outright — still worth surfacing.
                else                                    -> rescheduled++
            }
        }

        return if (added > 0 || rescheduled > 0 || cancelled > 0 || matchupSet > 0)
            PendingChanges(added, rescheduled, cancelled, matchupSet)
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
