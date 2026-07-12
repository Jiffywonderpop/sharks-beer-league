package com.sharks.beerleague.model

/**
 * A game as seen on icevite's authenticated schedule page (one `#response_<gameId>` card).
 * Used to map SIAHL [Game]s to their icevite counterpart so the user can RSVP from the
 * schedule list. See the icevite-rsvp-structure memory for the source DOM.
 */
data class IceviteGame(
    val gameId: String,        // icevite id, e.g. "20015" (URL: /ice/game/<gameId>/)
    val timeText: String,      // "Mon Jun 8 8:15PM" as rendered by icevite
    val rink: String,          // "SJ Sharks"
    val team: String,          // the user's team on this game
    val opponent: String,      // "@ EDWS-SJ" → "EDWS-SJ"
    val division: String,      // "5B"
    val state: IceviteRsvpState
)
