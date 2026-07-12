package com.sharks.beerleague.network

import com.sharks.beerleague.model.Division
import com.sharks.beerleague.model.Game
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.*

object ScheduleScraper {

    private const val SCHEDULE_URL =
        "https://stats.sharksice.timetoscore.com/team-cal.php?stat_class=1&league=1"

    private val DIVISION_REGEX = Regex("""Adult Division \S+""")

    suspend fun fetchSchedule(): Result<List<Game>> = withContext(Dispatchers.IO) {
        runCatching {
            val icsText = Jsoup.connect(SCHEDULE_URL)
                .userAgent("Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/91.0.4472.120 Mobile Safari/537.36")
                .timeout(20_000)
                .ignoreContentType(true)
                .execute()
                .body()
            parseGames(icsText)
        }
    }

    private fun parseGames(icsText: String): List<Game> {
        // Unfold ICS line continuations (RFC 5545 §3.1: folded lines start with SPACE or TAB)
        val unfolded = icsText.replace(Regex("\r?\n[ \t]"), "")

        val ptZone = TimeZone.getTimeZone("America/Los_Angeles")
        val utcFmt = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
        val dateFmt = SimpleDateFormat("EEE MMM d", Locale.US).apply { timeZone = ptZone }
        val timeFmt = SimpleDateFormat("h:mm a", Locale.US).apply { timeZone = ptZone }

        val games = mutableListOf<Game>()
        var uid = ""; var summary = ""; var location = ""
        var description = ""; var dtstart = ""
        var inEvent = false

        for (line in unfolded.lineSequence()) {
            when {
                line == "BEGIN:VEVENT" -> {
                    inEvent = true
                    uid = ""; summary = ""; location = ""; description = ""; dtstart = ""
                }
                line == "END:VEVENT" && inEvent -> {
                    inEvent = false
                    buildGame(uid, summary, location, description, dtstart,
                        utcFmt, dateFmt, timeFmt)?.let { games.add(it) }
                }
                !inEvent                        -> Unit
                line.startsWith("UID:")         -> uid         = line.removePrefix("UID:")
                line.startsWith("SUMMARY:")     -> summary     = line.removePrefix("SUMMARY:")
                line.startsWith("LOCATION:")    -> location    = line.removePrefix("LOCATION:")
                // Game description uses DESCRIPTION;ENCODING=8BIT:  — the VALARM reminder uses DESCRIPTION: (no params)
                line.startsWith("DESCRIPTION;") -> description = line.substringAfter(":")
                line.startsWith("DTSTART:")     -> dtstart     = line.removePrefix("DTSTART:")
            }
        }

        return games.sortedWith(compareBy({ it.startTimeMs }, { it.division }))
    }

    private fun buildGame(
        uid: String, summary: String, location: String,
        description: String, dtstart: String,
        utcFmt: SimpleDateFormat, dateFmt: SimpleDateFormat, timeFmt: SimpleDateFormat
    ): Game? {
        // Division lives in the game description: "…Adult Division 5A…"
        val division = DIVISION_REGEX.find(description)?.value ?: return null

        // Teams live in SUMMARY as "{location} {away}  @ {home}"
        val teamsStr = summary.removePrefix("$location ").trim()
        val sepIdx   = teamsStr.indexOf("  @ ")
        if (sepIdx < 0) return null
        val awayTeam = teamsStr.substring(0, sepIdx).trim()
        val homeTeam = teamsStr.substring(sepIdx + 4).trim()
        if (awayTeam.isEmpty() || homeTeam.isEmpty()) return null

        val startTimeMs = try { utcFmt.parse(dtstart)?.time ?: 0L } catch (_: Exception) { 0L }
        val date = if (startTimeMs > 0L) dateFmt.format(Date(startTimeMs)) else ""
        val time = if (startTimeMs > 0L) timeFmt.format(Date(startTimeMs)) else ""

        return Game(
            gameId      = uid.ifEmpty { dtstart },
            date        = date,
            time        = time,
            rink        = location,
            division    = division,
            awayTeam    = awayTeam,
            homeTeam    = homeTeam,
            startTimeMs = startTimeMs
        )
    }

    fun extractDivisions(games: List<Game>): List<Division> {
        val divisionTeams = linkedMapOf<String, TreeSet<String>>()
        for (game in games) {
            divisionTeams.getOrPut(game.division) { TreeSet(String.CASE_INSENSITIVE_ORDER) }
                .apply {
                    add(game.awayTeam)
                    add(game.homeTeam)
                }
        }
        return divisionTeams.entries
            .sortedBy { it.key }
            .map { (name, teams) -> Division(name = name, teams = teams.toList()) }
    }
}
