package com.sharks.beerleague.sync

import com.sharks.beerleague.model.Game
import com.sharks.beerleague.model.PlayoffProjection
import com.sharks.beerleague.model.PlayoffSide

/**
 * Detects a team's projected playoff game moving out from under it.
 *
 * The bracket is seeded off the standings, and the standings keep moving until the regular season
 * ends, so a team that slides from 4th to 5th inherits a different bracket slot — a different
 * opponent, and usually a different night and sheet of ice. Nothing in the SIAHL schedule feed
 * changes when that happens: the slot was always "playoff ice, teams TBD", so its fingerprint is
 * identical and [ChangeDetector] sees nothing. The projected bracket is the only place the change
 * shows up, which is what this compares between syncs.
 *
 * Only the ice slot and the opponent are watched, because that's what the user would notice: a team
 * whose seed changes without changing who it plays or when has nothing worth a notification.
 */
object PlayoffChangeDetector {

    /**
     * A change to one team's projected opening playoff game, ready to be read out in a
     * notification. Built without resources, matching how [com.sharks.beerleague.storage.PendingChanges]
     * phrases its own summaries.
     */
    data class Change(
        val team: String,
        /** The team is now drawn against someone else, or was drawn into the bracket at all. */
        val opponentChanged: Boolean,
        /** Same opponent, different date, time or rink. */
        val movedIce: Boolean,
        /** Opponent as the bracket names it, e.g. "#4 Shocker". */
        val opponent: String,
        /** True once the league has seeded this side by hand, rather than us projecting it. */
        val confirmed: Boolean,
        val game: Game
    ) {
        private val whenWhere: String get() = "${game.date}, ${game.time} · ${game.rink}"

        val description: String get() = when {
            opponentChanged && confirmed -> "$team vs $opponent is official — $whenWhere"
            opponentChanged              -> "$team is now projected vs $opponent — $whenWhere"
            else                         -> "${team}'s $roundLabel moved to $whenWhere"
        }

        private val roundLabel: String
            get() = game.projection?.roundLabel?.ifEmpty { null } ?: "playoff game"
    }

    /**
     * Changes since [oldSnapshot], for the projected openers in [openers]
     * (see [PlayoffPlaceholders.projectedOpeners]).
     *
     * An empty [oldSnapshot] is a first run with no baseline to compare against, so it reports
     * nothing rather than announcing the whole bracket as new. Slots that have already started are
     * left alone — a bracket that reshuffles behind the user is history, not news.
     */
    fun detect(
        oldSnapshot: Map<String, String>,
        openers: Map<String, Game>,
        now: Long = System.currentTimeMillis()
    ): List<Change> {
        if (oldSnapshot.isEmpty()) return emptyList()

        return openers.mapNotNull { (team, game) ->
            if (game.startTimeMs <= now) return@mapNotNull null
            val side    = opponentSideOf(game.projection ?: return@mapNotNull null, team)
                ?: return@mapNotNull null
            val current = Slot(game.startTimeMs, game.rink, side.label)
            val before  = oldSnapshot[team]?.let(Slot::decode)

            // A team we've never had a projection for has just been drawn into the bracket, which
            // reads as an opponent appearing where there wasn't one.
            val opponentChanged = before == null || before.opponent != current.opponent
            val movedIce = before != null &&
                (before.startTimeMs != current.startTimeMs || before.rink != current.rink)
            if (!opponentChanged && !movedIce) return@mapNotNull null

            Change(
                team            = team,
                opponentChanged = opponentChanged,
                movedIce        = movedIce,
                opponent        = side.label,
                confirmed       = !side.isProjected,
                game            = game
            )
        }.sortedBy { it.game.startTimeMs }
    }

    /**
     * The snapshot to store after a sync: [openers] laid over [oldSnapshot], keeping only teams the
     * user still follows.
     *
     * Old entries survive a team dropping out of [openers] on purpose. A division whose bracket or
     * standings call failed comes back with no projections at all, and forgetting the team there
     * would make its unchanged slot look brand new on the next successful sync.
     */
    fun nextSnapshot(
        oldSnapshot: Map<String, String>,
        openers: Map<String, Game>,
        userTeams: Set<String>
    ): Map<String, String> =
        oldSnapshot.filterKeys { it in userTeams } + openers.mapNotNull { (team, game) ->
            val side = opponentSideOf(game.projection ?: return@mapNotNull null, team)
                ?: return@mapNotNull null
            team to Slot(game.startTimeMs, game.rink, side.label).encode()
        }.toMap()

    // ── Snapshot entries ──────────────────────────────────────────────────────

    /** What a team's projected opener looked like at one sync: "startMs|rink|opponent". */
    private data class Slot(val startTimeMs: Long, val rink: String, val opponent: String) {
        fun encode(): String = "$startTimeMs|$rink|$opponent"

        companion object {
            fun decode(value: String): Slot? {
                val parts = value.split('|', limit = 3)
                if (parts.size != 3) return null
                val startTimeMs = parts[0].toLongOrNull() ?: return null
                return Slot(startTimeMs, parts[1], parts[2])
            }
        }
    }

    /** The side of [projection] opposite [team], or null if the team isn't in this matchup. */
    private fun opponentSideOf(projection: PlayoffProjection, team: String): PlayoffSide? = when (team) {
        projection.away.teamName -> projection.home
        projection.home.teamName -> projection.away
        else                     -> null
    }
}
