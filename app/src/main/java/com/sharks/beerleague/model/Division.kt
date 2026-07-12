package com.sharks.beerleague.model

data class Division(
    val name: String,
    val teams: List<String>,
    var isExpanded: Boolean = true
)
