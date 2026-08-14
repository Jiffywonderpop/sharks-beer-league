package com.sharks.beerleague.network

import com.sharks.beerleague.model.Game
import com.sharks.beerleague.model.PlayoffProjection
import com.sharks.beerleague.model.PlayoffSide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Fills in the blank playoff slots the ICS schedule feed leaves behind.
 *
 * The feed only ever says "there is playoff ice for Division 7C at 2:30 on Aug 16" — it carries no
 * team names and no bracket position until the league seeds the game by hand. Two other SIAHL
 * endpoints have what's missing:
 *
 *  - `get_playoff` returns each division's bracket: which seeds meet in which game, and the date,
 *    time and rink that game is scheduled for.
 *  - `get_standings` returns the current table, i.e. who holds each of those seeds today.
 *
 * Joining the two on (division, start time, rink) turns "matchup TBD" into "#5 Royals HC vs
 * #4 Shocker". Those names are a projection: standings move until the regular season ends.
 *
 * Both endpoints sit behind a small proxy that wants a session token. The token is published in
 * the markup of the (1.7 KB) playoffs page and rotates, so it's scraped fresh on each refresh.
 */
object StandingsScraper {

    private const val SITE_BASE  = "https://react.sharksice.timetoscore.com"
    private const val PLAYOFF_PAGE = "$SITE_BASE/playoff.php?league=1"
    private const val PROXY_URL    = "$SITE_BASE/api-proxy.php"
    private const val LEAGUE_ID    = "1"

    private const val TIMEOUT_MS = 30_000

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/91.0.4472.120 Mobile Safari/537.36"

    private val SESSION_REGEX = Regex("""data-proxy-session="([A-Za-z0-9]+)"""")
    private val SEASON_REGEX  = Regex("""data-season="(\d+)"""")

    /** "Sun Aug 16th 2:30PM" — only the clock part is needed; the date comes from its own field. */
    private val CLOCK_REGEX = Regex("""(\d{1,2}):(\d{2})\s*([AaPp])""")

    /** Rinks are "Black (E)" in the schedule feed but "San Jose Black (E)" in the bracket. */
    private val RINK_PREFIX_REGEX = Regex("""^san jose\s+""")

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Projections for the unseeded playoff slots in [games], keyed by slot.
     *
     * Everything is scoped to the divisions that actually have an unseeded slot — a user following
     * one team needs one division, which is two small calls rather than the league-wide standings
     * payload (~40 KB against ~460 KB). Returns an empty map (not a failure) when nothing needs
     * projecting.
     */
    suspend fun fetchProjections(games: List<Game>): Result<Map<String, PlayoffProjection>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val openSlots = games.filter { it.isPlayoff && it.isUnseeded && it.startTimeMs > 0 }
                if (openSlots.isEmpty()) return@runCatching emptyMap()

                val session  = fetchSession()
                val levelIds = fetchLevelIds(session)

                val divisions = openSlots.map { it.division }.toSet()
                val slotKeys  = openSlots.map { slotKey(it) }.toSet()

                buildMap {
                    for (division in divisions) {
                        val levelId = levelIds[division] ?: continue
                        // One bad division shouldn't cost the user the others.
                        runCatching {
                            fetchBracket(session, levelId, fetchSeeds(session, levelId), division)
                        }
                            .getOrNull()
                            ?.forEach { (key, projection) ->
                                if (key in slotKeys) put(key, projection)
                            }
                    }
                }
            }
        }

    /** Attaches [projections] to the playoff slots they belong to; other games pass through. */
    fun applyTo(games: List<Game>, projections: Map<String, PlayoffProjection>): List<Game> {
        if (projections.isEmpty()) return games
        return games.map { game ->
            if (!game.isPlayoff || !game.isUnseeded) game
            else projections[slotKey(game)]?.let { game.copy(projection = it) } ?: game
        }
    }

    /**
     * Identifies a playoff ice slot across both feeds: "{division}|{yyyyMMddHHmm}|{rink}".
     * Division and start time alone aren't unique — a division can run two games on separate
     * sheets at the same time — so the rink is part of the key.
     */
    fun slotKey(game: Game): String =
        slotKey(game.division, ptStampFmt().format(Date(game.startTimeMs)), game.rink)

    private fun slotKey(division: String, ptStamp: String, rink: String): String =
        "${division.trim()}|$ptStamp|${normalizeRink(rink)}"

    private fun normalizeRink(rink: String): String =
        RINK_PREFIX_REGEX.replace(rink.trim().lowercase(Locale.US), "")

    private fun ptStampFmt() = SimpleDateFormat("yyyyMMddHHmm", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("America/Los_Angeles")
    }

    // ── Session ───────────────────────────────────────────────────────────────

    /** Session token plus season id, both published as data attributes on the playoffs page. */
    private data class Session(val token: String, val seasonId: String)

    private fun fetchSession(): Session {
        val html = Jsoup.connect(PLAYOFF_PAGE)
            .userAgent(USER_AGENT)
            .timeout(TIMEOUT_MS)
            .execute()
            .body()

        val token = SESSION_REGEX.find(html)?.groupValues?.get(1)
            ?: error("SIAHL stats page didn't publish a session token")
        return Session(token, SEASON_REGEX.find(html)?.groupValues?.get(1) ?: "")
    }

    private fun callApi(session: Session, endpoint: String, params: Map<String, String>): JSONObject {
        val connection = Jsoup.connect(PROXY_URL)
            .userAgent(USER_AGENT)
            .header("X-Proxy-Session", session.token)
            .timeout(TIMEOUT_MS)
            .maxBodySize(0)              // the full-league standings payload is ~460 KB
            .ignoreContentType(true)
            .ignoreHttpErrors(true)
            .data("endpoint", endpoint)
            .data("league_id", LEAGUE_ID)

        params.forEach { (k, v) -> connection.data(k, v) }

        val response = connection.execute()
        if (response.statusCode() != 200) {
            error("$endpoint returned HTTP ${response.statusCode()}")
        }
        return JSONObject(response.body())
    }

    // ── Standings ─────────────────────────────────────────────────────────────

    /**
     * Division label (e.g. "Adult Division 7C") to the level id both endpoints want. Asking for
     * the bracket of level 0 returns just this index — about 1 KB — and only lists divisions that
     * have a playoff published, which is exactly the set worth projecting.
     */
    private fun fetchLevelIds(session: Session): Map<String, String> {
        val levels = callApi(session, "get_playoff", playoffParams(session, "0"))
            .optJSONArray("available_levels") ?: return emptyMap()

        return buildMap {
            for (i in 0 until levels.length()) {
                val level = levels.getJSONObject(i)
                val label = level.optString("level_label").trim()
                val id    = level.optString("level_id")
                if (label.isNotEmpty() && id.isNotEmpty()) put(label, id)
            }
        }
    }

    /** Finishing position to team name for one division, straight from the current table. */
    private fun fetchSeeds(session: Session, levelId: String): Map<Int, String> {
        val leagues = callApi(session, "get_standings", mapOf("level_id" to levelId))
            .optJSONObject("standings")
            ?.optJSONArray("leagues") ?: return emptyMap()

        return buildMap {
            for (l in 0 until leagues.length()) {
                val levels = leagues.getJSONObject(l).optJSONArray("levels") ?: continue
                for (i in 0 until levels.length()) {
                    val conferences = levels.getJSONObject(i).optJSONArray("conferences") ?: continue
                    for (c in 0 until conferences.length()) {
                        val teams = conferences.getJSONObject(c).optJSONArray("teams") ?: continue
                        for (t in 0 until teams.length()) {
                            val team  = teams.getJSONObject(t)
                            val place = team.optInt("place", 0)
                            val name  = team.optString("team_name").trim()
                            if (place > 0 && name.isNotEmpty()) put(place, name)
                        }
                    }
                }
            }
        }
    }

    private fun playoffParams(session: Session, levelId: String): Map<String, String> = buildMap {
        put("level_id", levelId)
        if (session.seasonId.isNotEmpty()) put("season_id", session.seasonId)
    }

    // ── Bracket ───────────────────────────────────────────────────────────────

    /** A bracket slot's origin: a seed rank, or the winner of an earlier match. */
    private data class SlotSource(
        val seedRank: Int?,
        val winnerOfMatch: String?,
        /** Conference this seed is counted within, for divisions split into two brackets. */
        val conference: Int? = null
    )

    private data class Match(
        val id: String,
        val sequence: String,
        val homeSlot: String,
        val awaySlot: String,
        /** Full label from the API, e.g. "Division 7C Play-In 1". */
        val label: String,
        /** Round id, e.g. "qf" — indexes into the bracket's own round names. */
        val round: String
    )

    /**
     * One division's bracket, resolved against [seeds] and keyed by ice slot.
     * Divisions without a published bracket yield an empty map.
     */
    private fun fetchBracket(
        session: Session,
        levelId: String,
        seeds: Map<Int, String>,
        division: String
    ): Map<String, PlayoffProjection> {
        val playoff = callApi(session, "get_playoff", playoffParams(session, levelId))
            .optJSONObject("playoff") ?: return emptyMap()

        val spec    = playoff.optJSONObject("spec") ?: return emptyMap()
        val results = playoff.optJSONObject("results") ?: return emptyMap()

        // The API prefixes every match label with the short division name ("Division 7C Play-In 1");
        // the card already shows the division, so strip it back to just the round.
        val labelPrefix = playoff.optString("level_name").trim()

        val slots   = parseSlots(spec)
        val matches = parseMatches(spec)
        val rounds  = parseRounds(spec)

        // Divisions split into two conferences seed each bracket half separately ("conference 0
        // 1st seed"), but get_standings only publishes one combined table for the division — there
        // is no way to tell which half a team is in. Reading those ranks off the combined table
        // would put the division leader at the top of *both* halves and never place anyone below
        // 8th, so leave the division unprojected rather than invent a matchup.
        if (slots.values.any { it.conference != null }) return emptyMap()

        return buildMap {
            for (match in matches) {
                val result = results.optJSONObject(match.sequence) ?: continue
                val key = resultSlotKey(division, result) ?: continue
                put(key, PlayoffProjection(
                    roundLabel = roundLabel(match, labelPrefix, rounds),
                    away = resolveSide(match.awaySlot, slots, matches, results, seeds,
                                       result.optString("away_team").trim()),
                    home = resolveSide(match.homeSlot, slots, matches, results, seeds,
                                       result.optString("home_team").trim())
                ))
            }
        }
    }

    /**
     * The round name to show on the card. Normally the match label carries it ("Play-In 1",
     * "Game 4"), but some brackets label their matches with a bare number — Division 6B's read
     * "Division 6B  1". Those fall back to the bracket's own round names, keeping the number.
     */
    private fun roundLabel(match: Match, labelPrefix: String, rounds: Map<String, String>): String {
        val stripped = match.label.removePrefix(labelPrefix).trim()
        if (stripped.any { it.isLetter() }) return stripped

        val round = rounds[match.round].orEmpty().ifEmpty { "Playoff game" }
        return if (stripped.isEmpty()) round else "$round $stripped"
    }

    /** Round id to display name, e.g. "cqf" → "Conference Quarterfinals". */
    private fun parseRounds(spec: JSONObject): Map<String, String> {
        val array = spec.optJSONArray("rounds") ?: return emptyMap()
        return buildMap {
            for (i in 0 until array.length()) {
                val round = array.getJSONObject(i)
                val id    = round.optString("id")
                val label = round.optString("label").trim()
                if (id.isNotEmpty() && label.isNotEmpty()) put(id, label)
            }
        }
    }

    private fun parseSlots(spec: JSONObject): Map<String, SlotSource> {
        val array = spec.optJSONArray("slots") ?: return emptyMap()
        return buildMap {
            for (i in 0 until array.length()) {
                val slot   = array.getJSONObject(i)
                val source = slot.optJSONObject("source") ?: continue
                put(slot.optString("id"), when (source.optString("kind")) {
                    "seed"     -> SlotSource(
                        seedRank      = source.optInt("rank").takeIf { it > 0 },
                        winnerOfMatch = null,
                        conference    = if (source.has("conf")) source.optInt("conf") else null
                    )
                    "winnerOf" -> SlotSource(null, source.optString("match").ifEmpty { null })
                    else       -> continue
                })
            }
        }
    }

    private fun parseMatches(spec: JSONObject): List<Match> {
        val array = spec.optJSONArray("matches") ?: return emptyList()
        return (0 until array.length()).map { i ->
            val match = array.getJSONObject(i)
            Match(
                id       = match.optString("id"),
                sequence = match.optString("sequence"),
                homeSlot = match.optString("home"),
                awaySlot = match.optString("away"),
                label    = match.optString("label"),
                round    = match.optString("round")
            )
        }
    }

    /** The ice slot a bracket game is scheduled into, or null if it has no date/time/rink yet. */
    private fun resultSlotKey(division: String, result: JSONObject): String? {
        // "2026-08-16" → "20260816"
        val date = result.optString("date").replace("-", "")
        if (date.length != 8) return null

        val clock = CLOCK_REGEX.find(result.optString("formatted_time")) ?: return null
        val hour12 = clock.groupValues[1].toIntOrNull() ?: return null
        val hour24 = hour12 % 12 + if (clock.groupValues[3].equals("p", ignoreCase = true)) 12 else 0

        val rink = result.optString("location")
        if (rink.isEmpty()) return null

        val stamp = date + String.format(Locale.US, "%02d", hour24) + clock.groupValues[2]
        return slotKey(division, stamp, rink)
    }

    /**
     * Names the team in a bracket slot. An [officialTeam] straight off the bracket wins — that's the
     * league having seeded the game. Otherwise a seed slot resolves through the standings, and a
     * winner-of slot resolves to the winner if that game is final, or to "Winner of …" if not.
     */
    private fun resolveSide(
        slotId: String,
        slots: Map<String, SlotSource>,
        matches: List<Match>,
        results: JSONObject,
        seeds: Map<Int, String>,
        officialTeam: String
    ): PlayoffSide {
        val source = slots[slotId]

        if (officialTeam.isNotEmpty()) {
            return PlayoffSide(
                teamName = officialTeam,
                seed = source?.seedRank,
                isProjected = false
            )
        }

        if (source == null) return PlayoffSide()

        source.seedRank?.let { rank ->
            return PlayoffSide(teamName = seeds[rank].orEmpty(), seed = rank)
        }

        val feeder = matches.firstOrNull { it.id == source.winnerOfMatch } ?: return PlayoffSide()
        val feederResult = results.optJSONObject(feeder.sequence)

        winnerOf(feederResult)?.let { winner ->
            return PlayoffSide(teamName = winner, isProjected = false)
        }

        // The feeder hasn't been played, so the best we can say is which game decides this side.
        val round = feeder.label.substringAfterLast("Division ")
            .substringAfter(' ')
            .ifEmpty { feeder.label }
        return PlayoffSide(sourceLabel = "Winner of $round")
    }

    /** The winning team of a finished bracket game, or null while it's unplayed or tied. */
    private fun winnerOf(result: JSONObject?): String? {
        if (result == null) return null
        if (result.isNull("home_goals") || result.isNull("away_goals")) return null

        val homeGoals = result.optString("home_goals").toIntOrNull() ?: return null
        val awayGoals = result.optString("away_goals").toIntOrNull() ?: return null
        if (homeGoals == awayGoals) return null

        val winner = if (homeGoals > awayGoals) result.optString("home_team") else result.optString("away_team")
        return winner.trim().ifEmpty { null }
    }
}
