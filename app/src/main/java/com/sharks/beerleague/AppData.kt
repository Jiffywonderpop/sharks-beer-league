package com.sharks.beerleague

import com.sharks.beerleague.model.Game
import com.sharks.beerleague.model.IceviteGame
import com.sharks.beerleague.model.PlayoffProjection

// Simple in-memory store shared between activities/fragments
object AppData {
    var allGames: List<Game> = emptyList()

    /**
     * Projected playoff matchups keyed by ice slot, from the standings and the published bracket.
     * Seeded from the Prefs cache and refreshed whenever the schedule is.
     */
    var playoffProjections: Map<String, PlayoffProjection> = emptyMap()

    /** Games read from icevite's authenticated schedule page (updated when the Icevite tab loads). */
    var iceviteGames: List<IceviteGame> = emptyList()
}
