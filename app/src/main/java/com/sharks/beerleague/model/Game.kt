package com.sharks.beerleague.model

data class Game(
    val gameId: String,
    val date: String,       // e.g. "Wed Sep 3"
    val time: String,       // e.g. "9:15 PM"
    val rink: String,       // e.g. "San Jose Orange (N)"
    val division: String,   // e.g. "Adult Division 5A"
    val awayTeam: String,   // empty when the feed hasn't seeded this slot yet
    val homeTeam: String,   // empty when the feed hasn't seeded this slot yet
    val startTimeMs: Long,  // parsed epoch ms, 0 if unparseable
    /**
     * True for post-season slots: SIAHL publishes playoff ice times before the bracket is
     * seeded, so one or both teams are blank until the regular season finishes.
     */
    val isPlayoff: Boolean = false,
    /**
     * How many feed entries this row stands for. Always 1 for a real game; a display-only row
     * that collapses a division's unseeded playoff slots for one night carries the slot count.
     */
    val playoffSlotCount: Int = 1
) {
    /** True for a playoff slot the league has booked ice for but not yet assigned teams to. */
    val isUnseeded: Boolean get() = awayTeam.isEmpty() && homeTeam.isEmpty()

    val awayLabel: String get() = awayTeam.ifBlank { "TBD" }
    val homeLabel: String get() = homeTeam.ifBlank { "TBD" }

    /** Title used for calendar events and ICS export. */
    val title: String get() = "$awayLabel @ $homeLabel"
}
