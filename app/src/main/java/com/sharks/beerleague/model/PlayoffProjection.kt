package com.sharks.beerleague.model

/**
 * One side of a playoff matchup, resolved as far as the bracket and the current standings allow.
 *
 * A bracket slot draws its team from one of two places: a finishing position in the division
 * standings ([seed]), or the winner of an earlier bracket game ([sourceLabel]). A seeded slot can
 * be named as soon as standings exist; a winner-of slot stays anonymous until that game is played.
 */
data class PlayoffSide(
    /** Resolved team name, or "" when the bracket can't name this side yet. */
    val teamName: String = "",
    /** Standings position this slot draws from, or null if it comes from an earlier game. */
    val seed: Int? = null,
    /** e.g. "Winner of Play-In 1" — used when [teamName] can't be resolved. */
    val sourceLabel: String = "",
    /**
     * True when [teamName] came from the current standings rather than the league's own seeding.
     * Standings move until the regular season ends, so a projected name can still change.
     */
    val isProjected: Boolean = true
) {
    val label: String get() = when {
        teamName.isNotEmpty() && seed != null -> "#$seed $teamName"
        teamName.isNotEmpty()                 -> teamName
        seed != null                          -> "#$seed TBD"
        sourceLabel.isNotEmpty()              -> sourceLabel
        else                                  -> "TBD"
    }

    fun isTeam(teams: Set<String>): Boolean = teamName.isNotEmpty() && teamName in teams
}

/**
 * A playoff ice slot with its bracket position filled in. SIAHL books playoff ice before it seeds
 * the bracket, so the schedule feed carries these games with both team names blank; the bracket
 * says which seeds meet in that slot, and the standings say who currently holds those seeds.
 */
data class PlayoffProjection(
    /** Short round name, e.g. "Play-In 1", "Quarterfinal 3", "Championship". */
    val roundLabel: String,
    val away: PlayoffSide,
    val home: PlayoffSide
) {
    /** True while either side is still only a standings projection rather than an official seeding. */
    val isProjected: Boolean get() = away.isProjected || home.isProjected

    /** True when one of [teams] is currently projected into this slot. */
    fun involves(teams: Set<String>): Boolean = away.isTeam(teams) || home.isTeam(teams)

    /**
     * Which of [teams] hold a *seed* slot here, rather than having arrived from an earlier game.
     * A seed appears exactly once in a bracket, so this identifies a team's opening playoff game —
     * the one that can be placed purely from the standings, before a puck has dropped.
     */
    fun seededTeamsIn(teams: Set<String>): List<String> = listOfNotNull(
        away.teamName.takeIf { away.seed != null && away.isTeam(teams) },
        home.teamName.takeIf { home.seed != null && home.isTeam(teams) }
    )
}
