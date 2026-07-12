package com.sharks.beerleague.model

data class Game(
    val gameId: String,
    val date: String,       // e.g. "Wed Sep 3"
    val time: String,       // e.g. "9:15 PM"
    val rink: String,       // e.g. "San Jose Orange (N)"
    val division: String,   // e.g. "Adult Division 5A"
    val awayTeam: String,
    val homeTeam: String,
    val startTimeMs: Long   // parsed epoch ms, 0 if unparseable
)
