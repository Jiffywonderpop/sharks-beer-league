package com.sharks.beerleague.sync

import com.sharks.beerleague.model.Game

/**
 * Turns a team's projected opening playoff game into a calendar entry.
 *
 * SIAHL books playoff ice weeks before it seeds the bracket, so the schedule feed lists those slots
 * with no teams attached. The bracket says which seeds meet in each slot and the standings say who
 * holds each seed, so a team's first playoff game — its date, time and rink — is known well before
 * the league publishes the matchup.
 *
 * The entry is deliberately keyed to the *team*, not to the ice slot. If the team slides from 5th
 * to 4th it inherits a different slot on a different night, and a team-keyed sync id means the
 * existing calendar event moves to the new date, time and rink instead of being deleted and
 * re-created as a second entry.
 */
object PlayoffPlaceholders {

    private const val ID_PREFIX = "playoff-projected-"

    /** True for a calendar entry this object created, rather than a game from the SIAHL feed. */
    fun isPlaceholder(gameId: String): Boolean = gameId.startsWith(ID_PREFIX)

    /**
     * Placeholder games to sync for [userTeams], one per team that currently holds a seed in its
     * division's bracket. [projectedGames] must already have projections attached
     * (see `StandingsScraper.applyTo`).
     */
    fun forCalendar(projectedGames: List<Game>, userTeams: Set<String>): List<Game> =
        forCalendar(projectedOpeners(projectedGames, userTeams))

    /** The same entries, when the caller has already resolved the openers itself. */
    fun forCalendar(openers: Map<String, Game>): List<Game> =
        openers.map { (team, game) -> game.copy(gameId = "$ID_PREFIX${game.division}-$team") }

    /**
     * Each of [userTeams] that currently holds a seed, mapped to the ice slot it is projected into.
     * [projectedGames] must already have projections attached (see `StandingsScraper.applyTo`).
     *
     * Later rounds are left out: a team only reaches them by winning, so there's nothing to put on
     * a calendar yet. Once the league seeds a slot for real it stops being unseeded, drops out of
     * here, and syncs through the normal path under its own game id.
     */
    fun projectedOpeners(projectedGames: List<Game>, userTeams: Set<String>): Map<String, Game> {
        if (userTeams.isEmpty()) return emptyMap()

        val openers = mutableMapOf<String, Game>()
        for (game in projectedGames) {
            if (!game.isPlayoff || !game.isUnseeded || game.startTimeMs <= 0L) continue
            val projection = game.projection ?: continue

            // Two of the user's teams can be drawn against each other; that's still one game, so
            // pick a stable owner for the entry rather than emitting it twice.
            val team = projection.seededTeamsIn(userTeams).minOrNull() ?: continue

            // A seed appears once in a bracket, so a team should own exactly one slot; keep the
            // earliest if a malformed bracket ever hands us two.
            val existing = openers[team]
            if (existing == null || game.startTimeMs < existing.startTimeMs) openers[team] = game
        }
        return openers
    }
}
