package com.sharks.beerleague.network

import com.sharks.beerleague.model.Division
import com.sharks.beerleague.model.Game
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.*

object ScheduleScraper {

    private const val SCHEDULE_BASE_URL =
        "https://stats.sharksice.timetoscore.com/team-cal.php?stat_class=1&league=1"

    // The full-league feed is ~600 KB and the server regularly takes 30–40 s to produce it.
    private const val FETCH_TIMEOUT_MS = 90_000

    private val DIVISION_REGEX = Regex("""Adult Division \S+""")

    // SUMMARY is "{location} {away}  @ {home}". Either team is blank on playoff slots that
    // the league has put on the ice schedule but not yet seeded.
    private val SUMMARY_TEAMS_REGEX = Regex("""^(.*?)\s*@\s*(.*)$""")

    /**
     * @param seasonId the SIAHL season to pull, from [SeasonResolver]. Null (or blank) pulls the
     * feed without a `season` parameter, letting timetoscore serve the season it considers current.
     */
    suspend fun fetchSchedule(seasonId: String? = null): Result<List<Game>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = if (seasonId.isNullOrBlank()) SCHEDULE_BASE_URL
                      else "$SCHEDULE_BASE_URL&season=$seasonId"
            val icsText = Jsoup.connect(url)
                .userAgent("Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/91.0.4472.120 Mobile Safari/537.36")
                .timeout(FETCH_TIMEOUT_MS)
                .maxBodySize(0)          // default is 1 MB; the feed is close to that and growing
                .ignoreContentType(true)
                .execute()
                .body()

            // A truncated response still arrives as HTTP 200. Importing one would look like a
            // mass cancellation to ChangeDetector, so insist on a complete calendar.
            if (!icsText.contains("BEGIN:VCALENDAR") || !icsText.contains("END:VCALENDAR")) {
                error("Schedule feed was cut off after ${icsText.length} bytes — please retry")
            }

            val games = parseGames(icsText)
            if (games.isEmpty()) {
                error("Schedule feed contained no games — the SIAHL feed format may have changed")
            }
            games
        }
    }

    /** A game as read out of the feed, before playoff slots are identified. */
    private data class ParsedGame(
        val gameId: String,
        val date: String,
        val time: String,
        val rink: String,
        val division: String,
        val awayTeam: String,
        val homeTeam: String,
        val startTimeMs: Long,
        val day: String          // "yyyyMMdd" in Pacific time, "" if the time was unparseable
    ) {
        val isSeeded: Boolean get() = awayTeam.isNotEmpty() && homeTeam.isNotEmpty()

        fun toGame(isPlayoff: Boolean) = Game(
            gameId      = gameId,
            date        = date,
            time        = time,
            rink        = rink,
            division    = division,
            awayTeam    = awayTeam,
            homeTeam    = homeTeam,
            startTimeMs = startTimeMs,
            isPlayoff   = isPlayoff
        )
    }

    private fun parseGames(icsText: String): List<Game> {
        // Unfold ICS line continuations (RFC 5545 §3.1: folded lines start with SPACE or TAB)
        val unfolded = icsText.replace(Regex("\r?\n[ \t]"), "")

        val ptZone = TimeZone.getTimeZone("America/Los_Angeles")
        val utcFmt = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
        val dateFmt = SimpleDateFormat("EEE MMM d", Locale.US).apply { timeZone = ptZone }
        val timeFmt = SimpleDateFormat("h:mm a", Locale.US).apply { timeZone = ptZone }
        val dayFmt  = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = ptZone }

        val parsed = mutableListOf<ParsedGame>()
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
                    parseEvent(uid, summary, location, description, dtstart,
                        utcFmt, dateFmt, timeFmt, dayFmt)?.let { parsed.add(it) }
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

        return classifyPlayoffs(parsed)
            .sortedWith(compareBy({ it.startTimeMs }, { it.division }))
    }

    /**
     * SIAHL books playoff ice before the bracket is seeded, so those events reach the feed with
     * one or both team names blank. A blank slot is treated as a playoff game when it falls on or
     * after the last day its division has a fully-seeded game — i.e. once the regular season is
     * done. Blank slots earlier in the season are unassigned or rescheduled ice, and are dropped.
     */
    private fun classifyPlayoffs(parsed: List<ParsedGame>): List<Game> {
        val regularSeasonEnd = mutableMapOf<String, String>()
        for (game in parsed) {
            if (!game.isSeeded || game.day.isEmpty()) continue
            val current = regularSeasonEnd[game.division]
            if (current == null || game.day > current) regularSeasonEnd[game.division] = game.day
        }

        val games = mutableListOf<Game>()
        for (game in parsed) {
            if (game.isSeeded) {
                games.add(game.toGame(isPlayoff = false))
                continue
            }
            val seasonEnd = regularSeasonEnd[game.division] ?: continue
            if (game.day.isEmpty() || game.day < seasonEnd) continue
            games.add(game.toGame(isPlayoff = true))
        }
        return games
    }

    private fun parseEvent(
        uid: String, summary: String, location: String,
        description: String, dtstart: String,
        utcFmt: SimpleDateFormat, dateFmt: SimpleDateFormat,
        timeFmt: SimpleDateFormat, dayFmt: SimpleDateFormat
    ): ParsedGame? {
        // The description opens with "Play at {rink}" for games and "Practice at {rink}" otherwise.
        if (description.trimStart().startsWith("Practice at")) return null

        // Division lives in the game description: "…Adult Division 5A…"
        val division = DIVISION_REGEX.find(description)?.value ?: return null

        val teamsStr = summary.removePrefix("$location ")
        val teams    = SUMMARY_TEAMS_REGEX.find(teamsStr) ?: return null
        val awayTeam = teams.groupValues[1].trim()
        val homeTeam = teams.groupValues[2].trim()

        val startTimeMs = try { utcFmt.parse(dtstart)?.time ?: 0L } catch (_: Exception) { 0L }
        val hasTime = startTimeMs > 0L
        val start   = Date(startTimeMs)

        return ParsedGame(
            gameId      = uid.ifEmpty { dtstart },
            date        = if (hasTime) dateFmt.format(start) else "",
            time        = if (hasTime) timeFmt.format(start) else "",
            rink        = location,
            division    = division,
            awayTeam    = awayTeam,
            homeTeam    = homeTeam,
            startTimeMs = startTimeMs,
            day         = if (hasTime) dayFmt.format(start) else ""
        )
    }

    fun extractDivisions(games: List<Game>): List<Division> {
        val divisionTeams = linkedMapOf<String, TreeSet<String>>()
        for (game in games) {
            val teams = divisionTeams.getOrPut(game.division) {
                TreeSet(String.CASE_INSENSITIVE_ORDER)
            }
            // Unseeded playoff slots carry blank team names — never offer those in the picker.
            if (game.awayTeam.isNotEmpty()) teams.add(game.awayTeam)
            if (game.homeTeam.isNotEmpty()) teams.add(game.homeTeam)
        }
        return divisionTeams.entries
            .sortedBy { it.key }
            .map { (name, teams) -> Division(name = name, teams = teams.toList()) }
    }
}
