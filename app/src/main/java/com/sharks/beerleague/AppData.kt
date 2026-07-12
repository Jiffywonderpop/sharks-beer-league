package com.sharks.beerleague

import com.sharks.beerleague.model.Game
import com.sharks.beerleague.model.IceviteGame

// Simple in-memory store shared between activities/fragments
object AppData {
    var allGames: List<Game> = emptyList()

    /** Games read from icevite's authenticated schedule page (updated when the Icevite tab loads). */
    var iceviteGames: List<IceviteGame> = emptyList()
}
