package com.sharks.beerleague.network

import com.sharks.beerleague.model.Game
import com.sharks.beerleague.model.IceviteGame

/**
 * Matches SIAHL [Game]s (from timetoscore) to icevite [IceviteGame]s so the schedule list
 * can show RSVP controls. Primary key is the rendered date+time (icevite "Mon Jun 8 8:15PM"
 * equals SIAHL date "Mon Jun 8" + time "8:15 PM" once whitespace is stripped); the division
 * code and a loose team-name overlap disambiguate same-slot games.
 */
object IceviteMatcher {

    private fun normTime(s: String): String =
        s.uppercase().filterNot { it.isWhitespace() }

    private fun normName(s: String): String =
        s.lowercase().filter { it.isLetterOrDigit() }

    /** Returns siahlGameId → matched icevite game. */
    fun match(siahlGames: List<Game>, iceviteGames: List<IceviteGame>): Map<String, IceviteGame> {
        if (iceviteGames.isEmpty()) return emptyMap()

        val byTime = iceviteGames.groupBy { normTime(it.timeText) }
        val result = LinkedHashMap<String, IceviteGame>()

        for (game in siahlGames) {
            val key = normTime(game.date + game.time)
            val candidates = byTime[key] ?: continue
            if (candidates.isEmpty()) continue

            val best = candidates.firstOrNull { ic ->
                // Division code (icevite "5B") appears in SIAHL "Adult Division 5B"
                val divMatch = ic.division.isNotEmpty() &&
                    normName(game.division).contains(normName(ic.division))
                // Either icevite team name overlaps one of the SIAHL teams
                val teamMatch = teamsOverlap(ic.team, game) || teamsOverlap(ic.opponent, game)
                divMatch && teamMatch
            } ?: candidates.firstOrNull { ic ->
                teamsOverlap(ic.team, game) || teamsOverlap(ic.opponent, game)
            } ?: candidates.first()

            result[game.gameId] = best
        }
        return result
    }

    private fun teamsOverlap(iceviteTeam: String, game: Game): Boolean {
        val ic = normName(iceviteTeam)
        if (ic.isEmpty()) return false
        val home = normName(game.homeTeam)
        val away = normName(game.awayTeam)
        return home.contains(ic) || ic.contains(home) || away.contains(ic) || ic.contains(away)
    }
}
