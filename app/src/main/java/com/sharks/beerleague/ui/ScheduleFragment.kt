package com.sharks.beerleague.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CalendarContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.sharks.beerleague.AppData
import com.sharks.beerleague.R
import com.sharks.beerleague.adapter.GameAdapter
import com.sharks.beerleague.databinding.FragmentScheduleBinding
import com.sharks.beerleague.model.Game
import com.sharks.beerleague.model.IceviteGame
import com.sharks.beerleague.model.IceviteRsvpState
import com.sharks.beerleague.model.PlayoffProjection
import com.sharks.beerleague.network.IceviteMatcher
import com.sharks.beerleague.network.ScheduleScraper
import com.sharks.beerleague.network.SeasonResolver
import com.sharks.beerleague.network.StandingsScraper
import com.sharks.beerleague.storage.Prefs
import com.sharks.beerleague.storage.SyncState
import com.sharks.beerleague.sync.CalendarSync
import com.sharks.beerleague.sync.ChangeDetector
import com.sharks.beerleague.sync.PlayoffChangeDetector
import com.sharks.beerleague.sync.PlayoffPlaceholders
import com.sharks.beerleague.sync.SyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class ScheduleFragment : Fragment() {

    companion object {
        private const val ARG_TEAMS = "arg_teams"

        fun newInstance(teams: Set<String>) = ScheduleFragment().apply {
            arguments = Bundle().apply {
                putStringArrayList(ARG_TEAMS, ArrayList(teams))
            }
        }

        /**
         * The user's own games, plus their divisions' playoff nights. SIAHL publishes playoff ice
         * before the bracket is seeded, so those slots carry no team names — without them the
         * schedule looks like it just stops after the regular season. A division can hold half a
         * dozen unseeded slots on the same night and the user will play at most one, so those are
         * collapsed into a single row per night instead of listed individually.
         *
         * [projections] resolves those slots against the published bracket and the current
         * standings. Where a projection puts one of the user's teams on the ice, that slot is worth
         * a row of its own — it's the game they're currently in line to play — so it's kept out of
         * the collapsed night and shown with its projected matchup.
         */
        fun selectMyGames(
            allGames: List<Game>,
            userTeams: Set<String>,
            projections: Map<String, PlayoffProjection> = emptyMap()
        ): List<Game> {
            if (userTeams.isEmpty()) return emptyList()

            val games = StandingsScraper.applyTo(allGames, projections)

            val myGames = games.filter {
                it.awayTeam in userTeams || it.homeTeam in userTeams
            }
            val myDivisions = myGames.map { it.division }.toSet()

            // Playoff games that already name the user's team are real games and stay in myGames;
            // only the fully unseeded ones get collapsed.
            val openSlots = games.filter {
                it.isPlayoff && it.isUnseeded && it.division in myDivisions
            }
            val (projectedForUser, stillOpen) = openSlots.partition {
                it.projection?.involves(userTeams) == true
            }

            return (myGames + projectedForUser + collapsePlayoffNights(stillOpen))
                .sortedBy { it.startTimeMs }
        }

        /** One row per division per calendar night, spanning that night's unseeded slots. */
        private fun collapsePlayoffNights(slots: List<Game>): List<Game> {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("America/Los_Angeles"))
            return slots
                .filter { it.startTimeMs > 0 }
                .groupBy { slot ->
                    cal.timeInMillis = slot.startTimeMs
                    slot.division to
                        "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.DAY_OF_YEAR)}"
                }
                .map { (key, nightSlots) ->
                    val ordered = nightSlots.sortedBy { it.startTimeMs }
                    val first   = ordered.first()
                    val last    = ordered.last()
                    first.copy(
                        gameId  = "playoff-${key.first}-${key.second}",
                        time    = if (ordered.size > 1) "${first.time} – ${last.time}" else first.time,
                        rink    = ordered.map { it.rink }.distinct().sorted().joinToString(", "),
                        playoffSlotCount = ordered.size,
                        // The row stands for several slots, so no single matchup describes it.
                        projection = null
                    )
                }
        }
    }

    private var _binding: FragmentScheduleBinding? = null
    private val binding get() = _binding!!

    private lateinit var userTeams: Set<String>
    private lateinit var myGames: List<Game>
    private var gameAdapter: GameAdapter? = null
    private var suppressToggle = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val calendarGranted = grants[Manifest.permission.READ_CALENDAR]  == true &&
                              grants[Manifest.permission.WRITE_CALENDAR] == true
        if (calendarGranted) {
            onCalendarPermissionGranted()
        } else {
            suppressToggle = true
            binding.switchLiveSync.isChecked = false
            suppressToggle = false
            Toast.makeText(requireContext(),
                "Calendar permission is required for live sync", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userTeams = arguments?.getStringArrayList(ARG_TEAMS)?.toSet() ?: emptySet()
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentScheduleBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Show the last known projections immediately, then go get fresh ones.
        if (AppData.playoffProjections.isEmpty()) {
            AppData.playoffProjections = Prefs.getPlayoffProjections(requireContext())
        }

        binding.rvGames.layoutManager = LinearLayoutManager(requireContext())
        renderGames()

        binding.btnExportAll.setOnClickListener { exportAllAsIcs() }

        suppressToggle = true
        binding.switchLiveSync.isChecked = Prefs.isSyncEnabled(requireContext())
        suppressToggle = false
        renderSyncStatus()

        // Re-arm the background sync on every open: a periodic worker that hit a terminal state on a
        // past run (older builds could return Result.failure) stays dead until it's re-enqueued.
        if (Prefs.isSyncEnabled(requireContext())) {
            SyncWorker.schedule(requireContext())
        }

        binding.switchLiveSync.setOnCheckedChangeListener { _, checked ->
            if (suppressToggle) return@setOnCheckedChangeListener
            if (checked) onSyncToggleOn() else onSyncToggleOff()
        }
        binding.btnSyncNow.setOnClickListener { onSyncNow() }

        initChangesBanner()
        binding.btnDismissChanges.setOnClickListener { dismissChanges() }

        refreshPlayoffProjections()
    }

    // ── Playoff projections ───────────────────────────────────────────────────

    /**
     * Rebuilds the list from [AppData] and the current projections. Cheap enough to redo whenever
     * the projections change, and it keeps the games list and the adapter from drifting apart.
     */
    private fun renderGames() {
        myGames = selectMyGames(AppData.allGames, userTeams, AppData.playoffProjections)

        gameAdapter = GameAdapter(
            games = myGames,
            userTeams = userTeams,
            iceviteMap = IceviteMatcher.match(myGames, AppData.iceviteGames),
            onAddToCalendar = { game -> addGameToCalendar(game) },
            onRsvp = { _, ic, state -> onRsvp(ic, state) }
        )
        binding.rvGames.adapter = gameAdapter

        val empty = myGames.isEmpty()
        binding.tvEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        binding.btnExportAll.isEnabled = !empty
    }

    /**
     * Pulls the current standings and bracket in the background so unseeded playoff slots can show
     * who's in line to play them. Purely additive: if it fails, the schedule stays exactly as it is.
     */
    private fun refreshPlayoffProjections() {
        viewLifecycleOwner.lifecycleScope.launch {
            val slots = gamesInMyDivisions(AppData.allGames)
            if (slots.isEmpty()) return@launch

            val projections = StandingsScraper.fetchProjections(slots).getOrNull() ?: return@launch

            if (_binding == null) return@launch
            AppData.playoffProjections = projections
            Prefs.setPlayoffProjections(requireContext(), projections)
            renderGames()
        }
    }

    /** Only the user's own divisions have brackets worth fetching. */
    private fun gamesInMyDivisions(games: List<Game>): List<Game> {
        val myDivisions = games
            .filter { it.awayTeam in userTeams || it.homeTeam in userTeams }
            .map { it.division }
            .toSet()
        return if (myDivisions.isEmpty()) emptyList()
               else games.filter { it.division in myDivisions }
    }

    override fun onResume() {
        super.onResume()
        renderSyncStatus()
        initChangesBanner()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    // ── Sync toggle ───────────────────────────────────────────────────────────

    private fun onSyncToggleOn() {
        val permissions = buildList {
            add(Manifest.permission.READ_CALENDAR)
            add(Manifest.permission.WRITE_CALENDAR)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val allGranted = permissions.all {
            ContextCompat.checkSelfPermission(requireContext(), it) == PackageManager.PERMISSION_GRANTED
        }

        if (allGranted) {
            onCalendarPermissionGranted()
        } else {
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }

    private fun onCalendarPermissionGranted() {
        viewLifecycleOwner.lifecycleScope.launch {
            setSyncBusy(true, "Connecting to calendar…")
            val ok = performSync()
            setSyncBusy(false)
            if (ok) {
                Prefs.setSyncEnabled(requireContext(), true)
                SyncWorker.schedule(requireContext())
                renderSyncStatus()
            } else {
                suppressToggle = true
                binding.switchLiveSync.isChecked = false
                suppressToggle = false
                renderSyncStatus()
            }
        }
    }

    private fun onSyncToggleOff() {
        Prefs.setSyncEnabled(requireContext(), false)
        SyncWorker.cancel(requireContext())
        renderSyncStatus()
    }

    private fun onSyncNow() {
        viewLifecycleOwner.lifecycleScope.launch {
            setSyncBusy(true, "Syncing…")
            performSync()          // refreshes the projections as part of the sync
            setSyncBusy(false)
            renderSyncStatus()
            if (_binding != null) renderGames()
        }
    }

    private suspend fun performSync(): Boolean {
        val ctx = requireContext()
        val seasonId = withContext(Dispatchers.IO) { SeasonResolver.resolveCurrentSeasonId() }
        Prefs.clearBaselinesIfSeasonChanged(ctx, seasonId)
        val games = withContext(Dispatchers.IO) { ScheduleScraper.fetchSchedule(seasonId) }
            .getOrElse { err ->
                Prefs.setSyncState(ctx, Prefs.getSyncState(ctx).copy(
                    lastError = err.message ?: "Fetch failed"))
                return false
            }

        val myGamesForSync = games.filter { it.awayTeam in userTeams || it.homeTeam in userTeams }

        // Placeholders for the projected opening playoff games ride along with the real ones. On a
        // standings failure the cached projections are used, so a hiccup can't wipe the entry.
        val projections = withContext(Dispatchers.IO) {
            StandingsScraper.fetchProjections(gamesInMyDivisions(games))
                .onSuccess { Prefs.setPlayoffProjections(ctx, it) }
                .getOrElse { Prefs.getPlayoffProjections(ctx) }
        }
        AppData.playoffProjections = projections
        val openers = PlayoffPlaceholders.projectedOpeners(
            StandingsScraper.applyTo(games, projections), userTeams)
        val placeholders = PlayoffPlaceholders.forCalendar(openers)

        return try {
            withContext(Dispatchers.IO) {
                SyncWorker.schedulePostGameSyncs(ctx, myGamesForSync.filter { it.isPlayoff } + placeholders)

                val calendarId = CalendarSync.findGoogleCalendar(ctx)
                    ?: throw IllegalStateException("No Google account calendar found on this device")
                CalendarSync.syncEvents(ctx, calendarId, myGamesForSync + placeholders)

                Prefs.setGameFingerprints(ctx,
                    myGamesForSync.associate { it.gameId to ChangeDetector.fingerprint(it) })
                // Moves the playoff baseline forward without notifying: the user is looking at the
                // refreshed bracket right now, so a notification about it would be noise.
                Prefs.setPlayoffSlotSnapshot(ctx, PlayoffChangeDetector.nextSnapshot(
                    Prefs.getPlayoffSlotSnapshot(ctx), openers, userTeams))
                Prefs.setSyncState(ctx, SyncState(
                    calendarId   = calendarId,
                    lastSyncedAt = System.currentTimeMillis(),
                    lastError    = null,
                    syncedTeams  = userTeams.toList()
                ))
            }
            true
        } catch (e: Exception) {
            Prefs.setSyncState(ctx, Prefs.getSyncState(ctx).copy(
                lastError = e.message ?: "Sync failed"))
            false
        }
    }

    // ── Sync UI ───────────────────────────────────────────────────────────────

    private fun renderSyncStatus() {
        val enabled = Prefs.isSyncEnabled(requireContext())
        val state   = Prefs.getSyncState(requireContext())

        suppressToggle = true
        binding.switchLiveSync.isChecked = enabled
        suppressToggle = false

        if (!enabled) {
            binding.syncStatusRow.visibility = View.GONE
            binding.btnSyncNow.visibility    = View.GONE
            binding.tvSyncHint.visibility    = View.VISIBLE
            binding.tvSyncHint.setText(R.string.sync_hint)
            binding.tvSyncError.visibility   = View.GONE
            return
        }

        binding.tvSyncHint.visibility    = View.GONE
        binding.syncStatusRow.visibility = View.VISIBLE
        binding.btnSyncNow.visibility    = View.VISIBLE

        if (state.lastError != null) {
            binding.tvSyncStatus.text      = getString(R.string.sync_status_failed)
            binding.tvSyncError.text       = state.lastError
            binding.tvSyncError.visibility = View.VISIBLE
        } else if (state.lastSyncedAt > 0L) {
            binding.tvSyncStatus.text      = "${relativeTime(state.lastSyncedAt)} · checks every 6 h"
            binding.tvSyncError.visibility = View.GONE
        } else {
            binding.tvSyncStatus.text      = getString(R.string.sync_status_pending)
            binding.tvSyncError.visibility = View.GONE
        }
    }

    private fun setSyncBusy(busy: Boolean, msg: String = "") {
        binding.switchLiveSync.isEnabled = !busy
        binding.btnSyncNow.isEnabled     = !busy
        if (busy && msg.isNotEmpty()) {
            binding.syncStatusRow.visibility = View.VISIBLE
            binding.tvSyncStatus.text = msg
        }
    }

    private fun relativeTime(ms: Long): String {
        val diff = System.currentTimeMillis() - ms
        val min  = (diff / 60_000).toInt()
        return "Synced " + when {
            min < 1    -> "just now"
            min < 60   -> "${min}m ago"
            min < 1440 -> "${min / 60}h ago"
            else       -> "${min / 1440}d ago"
        }
    }

    // ── Changes banner ────────────────────────────────────────────────────────

    private fun initChangesBanner() {
        val changes = Prefs.getPendingChanges(requireContext()) ?: run {
            binding.changesBanner.visibility = View.GONE
            return
        }
        binding.tvChangesText.text = "Schedule updated: ${changes.summaryParts().joinToString(", ")}"
        binding.changesBanner.visibility = View.VISIBLE
    }

    private fun dismissChanges() {
        Prefs.setPendingChanges(requireContext(), null)
        binding.changesBanner.visibility = View.GONE
    }

    // ── icevite RSVP ────────────────────────────────────────────────────────────

    /** Called by the host activity after the Icevite tab finishes a fresh sync. */
    fun onIceviteSynced() = refreshIceviteMap()

    private fun refreshIceviteMap() {
        if (_binding == null || !::myGames.isInitialized) return
        gameAdapter?.updateIceviteMap(IceviteMatcher.match(myGames, AppData.iceviteGames))
    }

    private fun onRsvp(ic: IceviteGame, state: IceviteRsvpState) {
        val coordinator = activity as? IceviteCoordinator ?: return
        if (state == IceviteRsvpState.MAYBE) {
            // icevite requires a note for "Maybe" — collect one before submitting.
            val input = EditText(requireContext()).apply {
                hint = getString(R.string.rsvp_note_hint)
            }
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.rsvp_note_title)
                .setView(input)
                .setPositiveButton("Submit") { _, _ ->
                    val note = input.text.toString().trim()
                    if (note.isEmpty()) {
                        Toast.makeText(requireContext(),
                            "A note is required for Maybe", Toast.LENGTH_SHORT).show()
                    } else {
                        submitRsvp(coordinator, ic, IceviteRsvpState.MAYBE, note)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            submitRsvp(coordinator, ic, state, "")
        }
    }

    private fun submitRsvp(
        coordinator: IceviteCoordinator,
        ic: IceviteGame,
        state: IceviteRsvpState,
        note: String
    ) {
        Toast.makeText(requireContext(), "Updating RSVP…", Toast.LENGTH_SHORT).show()
        coordinator.submitRsvp(ic.gameId, state, note) cb@{ result ->
            if (!isAdded) return@cb
            if (result != null) {
                Toast.makeText(requireContext(),
                    "RSVP set to ${result.label}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(requireContext(),
                    "Couldn't update RSVP — open the Icevite tab and try there",
                    Toast.LENGTH_LONG).show()
            }
            refreshIceviteMap()
        }
    }

    // ── One-off calendar add ──────────────────────────────────────────────────

    private fun addGameToCalendar(game: Game) {
        if (game.startTimeMs == 0L) {
            Toast.makeText(requireContext(), "Could not parse game time", Toast.LENGTH_SHORT).show()
            return
        }
        val endTimeMs = game.startTimeMs + 90 * 60 * 1000L
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, game.title)
            putExtra(CalendarContract.Events.EVENT_LOCATION, CalendarSync.formatRinkLocation(game.rink))
            putExtra(CalendarContract.Events.DESCRIPTION,
                "Division: ${game.division}\nGame ID: ${game.gameId}\nvia SIAHL Beer League")
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, game.startTimeMs)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endTimeMs)
        }
        if (intent.resolveActivity(requireContext().packageManager) != null) {
            startActivity(intent)
        } else {
            Toast.makeText(requireContext(), "No calendar app found", Toast.LENGTH_SHORT).show()
        }
    }

    // ── ICS export ────────────────────────────────────────────────────────────

    private fun exportAllAsIcs() {
        // Real games, plus the projected opening playoff game — the same set the calendar sync
        // writes. The other unseeded slots stay out: a division runs several on one night and the
        // user plays at most one, so there's nothing specific to export.
        val exportableGames = (
            myGames.filter {
                it.startTimeMs > 0 && (it.awayTeam in userTeams || it.homeTeam in userTeams)
            } + PlayoffPlaceholders.forCalendar(myGames, userTeams)
        ).sortedBy { it.startTimeMs }
        if (exportableGames.isEmpty()) {
            Toast.makeText(requireContext(), "No games with parseable times to export", Toast.LENGTH_SHORT).show()
            return
        }

        val file = File(requireContext().cacheDir, "sharks_hockey_schedule.ics")
        file.writeText(buildIcsContent(exportableGames))

        val uri: Uri = FileProvider.getUriForFile(
            requireContext(), "${requireContext().packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/calendar"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Sharks Hockey Schedule")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent,
            "Export ${exportableGames.size} games to Calendar"))
    }

    private fun buildIcsContent(games: List<Game>): String {
        val utcFmt = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val localFmt = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("America/Los_Angeles")
        }
        val now = utcFmt.format(Date())

        return buildString {
            appendLine("BEGIN:VCALENDAR")
            appendLine("VERSION:2.0")
            appendLine("PRODID:-//Sharks Beer League//Hockey Schedule//EN")
            appendLine("CALSCALE:GREGORIAN")
            appendLine("METHOD:PUBLISH")
            appendLine("X-WR-CALNAME:Sharks Hockey Schedule")
            appendLine("X-WR-TIMEZONE:America/Los_Angeles")
            for (game in games) {
                val start = Date(game.startTimeMs)
                val end   = Date(game.startTimeMs + 90 * 60 * 1000L)
                appendLine("BEGIN:VEVENT")
                appendLine("UID:siahl-game-${game.gameId}@sharks.beerleague")
                appendLine("DTSTAMP:$now")
                appendLine("DTSTART;TZID=America/Los_Angeles:${localFmt.format(start)}")
                appendLine("DTEND;TZID=America/Los_Angeles:${localFmt.format(end)}")
                appendLine("SUMMARY:${game.title}")
                appendLine("LOCATION:${CalendarSync.formatRinkLocation(game.rink)}")
                appendLine("DESCRIPTION:Division: ${game.division}\\nGame ID: ${game.gameId}")
                appendLine("END:VEVENT")
            }
            appendLine("END:VCALENDAR")
        }
    }
}
