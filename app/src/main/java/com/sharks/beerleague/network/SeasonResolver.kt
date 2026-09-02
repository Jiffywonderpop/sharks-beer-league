package com.sharks.beerleague.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * Works out which SIAHL season the schedule feed should be pulled for.
 *
 * `team-cal.php` takes an optional `season=<n>` parameter. Left off, timetoscore serves whatever it
 * treats as the current season — which has tracked the live season closely enough in practice, but
 * is undocumented and, at a season rollover, flips on timetoscore's own schedule rather than the
 * league's.
 *
 * The league's React site publishes the current season number as `data-season` on its (~1.7 KB)
 * playoff page, and keeps it on the outgoing season until that season's playoffs are done. Reading
 * it and passing it through explicitly means the app follows the league's cutover exactly and needs
 * no code change when a new season opens. [StandingsScraper] already reads the same attribute off
 * the same page for the bracket projections.
 *
 * Season numbers are not a clean progression — recent openers were 72 (Fall 2025), 74 (Spring 2026)
 * and 77 (Fall 2026), with unused numbers in between — so the value is read live rather than
 * computed. The past few seasons only feed the bound check below: the league runs two or three
 * seasons a year and each bumps the number by two or three. A value under what was current when
 * this build shipped, or implausibly far above it for today's date, is treated as bad data and
 * ignored, and the app falls back to the no-parameter feed.
 */
object SeasonResolver {

    private const val PLAYOFF_PAGE =
        "https://react.sharksice.timetoscore.com/playoff.php?league=1"

    private const val TIMEOUT_MS = 15_000

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/91.0.4472.120 Mobile Safari/537.36"

    private val SEASON_REGEX = Regex("""data-season="(\d+)"""")

    /** The season current when this build shipped: Fall 2026. The result never resolves below this. */
    private const val SEASON_FLOOR = 77

    /** First day of the season named by [SEASON_FLOOR], for dating the plausible-ceiling estimate. */
    private val ANCHOR = GregorianCalendar(2026, Calendar.SEPTEMBER, 1).apply {
        timeZone = TimeZone.getTimeZone("America/Los_Angeles")
    }.timeInMillis

    private const val MS_PER_MONTH = 30L * 24 * 60 * 60 * 1000

    /**
     * The current season number to append to the schedule URL, or null to let timetoscore pick the
     * season itself. Never throws — any failure (offline, page moved, markup changed, value out of
     * range) yields null and the caller pulls the parameter-less feed.
     */
    suspend fun resolveCurrentSeasonId(): String? = withContext(Dispatchers.IO) {
        val scraped = runCatching {
            val html = Jsoup.connect(PLAYOFF_PAGE)
                .userAgent(USER_AGENT)
                .timeout(TIMEOUT_MS)
                .execute()
                .body()
            SEASON_REGEX.find(html)?.groupValues?.get(1)?.toIntOrNull()
        }.getOrNull() ?: return@withContext null

        if (scraped in SEASON_FLOOR..plausibleCeiling()) scraped.toString() else null
    }

    /**
     * Highest season number that could plausibly be current today: about three season-number steps
     * every three months since the anchor, plus slack. Wide enough that a real rollover always
     * clears it, tight enough to reject a garbage value like a stray year.
     */
    private fun plausibleCeiling(): Int {
        val monthsSinceAnchor =
            ((System.currentTimeMillis() - ANCHOR) / MS_PER_MONTH).toInt().coerceAtLeast(0)
        return SEASON_FLOOR + (monthsSinceAnchor / 3 + 1) * 3 + 3
    }
}
