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
import com.sharks.beerleague.network.IceviteMatcher
import com.sharks.beerleague.network.ScheduleScraper
import com.sharks.beerleague.storage.Prefs
import com.sharks.beerleague.storage.SyncState
import com.sharks.beerleague.sync.CalendarSync
import com.sharks.beerleague.sync.ChangeDetector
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

        myGames = AppData.allGames
            .filter { game -> game.awayTeam in userTeams || game.homeTeam in userTeams }
            .sortedBy { it.startTimeMs }

        val initialMap = IceviteMatcher.match(myGames, AppData.iceviteGames)
        gameAdapter = GameAdapter(
            games = myGames,
            userTeams = userTeams,
            iceviteMap = initialMap,
            onAddToCalendar = { game -> addGameToCalendar(game) },
            onRsvp = { _, ic, state -> onRsvp(ic, state) }
        )
        binding.rvGames.layoutManager = LinearLayoutManager(requireContext())
        binding.rvGames.adapter = gameAdapter

        binding.btnExportAll.setOnClickListener { exportAllAsIcs() }

        if (myGames.isEmpty()) {
            binding.tvEmpty.visibility = View.VISIBLE
            binding.btnExportAll.isEnabled = false
        }

        suppressToggle = true
        binding.switchLiveSync.isChecked = Prefs.isSyncEnabled(requireContext())
        suppressToggle = false
        renderSyncStatus()

        binding.switchLiveSync.setOnCheckedChangeListener { _, checked ->
            if (suppressToggle) return@setOnCheckedChangeListener
            if (checked) onSyncToggleOn() else onSyncToggleOff()
        }
        binding.btnSyncNow.setOnClickListener { onSyncNow() }

        initChangesBanner()
        binding.btnDismissChanges.setOnClickListener { dismissChanges() }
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
            performSync()
            setSyncBusy(false)
            renderSyncStatus()
        }
    }

    private suspend fun performSync(): Boolean {
        val ctx = requireContext()
        val games = withContext(Dispatchers.IO) { ScheduleScraper.fetchSchedule() }
            .getOrElse { err ->
                Prefs.setSyncState(ctx, Prefs.getSyncState(ctx).copy(
                    lastError = err.message ?: "Fetch failed"))
                return false
            }

        val myGamesForSync = games.filter { it.awayTeam in userTeams || it.homeTeam in userTeams }

        return try {
            withContext(Dispatchers.IO) {
                val calendarId = CalendarSync.findOrCreateCalendar(ctx)
                CalendarSync.syncEvents(ctx, calendarId, myGamesForSync)

                Prefs.setGameFingerprints(ctx,
                    myGamesForSync.associate { it.gameId to ChangeDetector.fingerprint(it) })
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
        val parts = buildList {
            if (changes.added > 0)
                add("${changes.added} new game${if (changes.added > 1) "s" else ""}")
            if (changes.rescheduled > 0)
                add("${changes.rescheduled} rescheduled")
            if (changes.cancelled > 0)
                add("${changes.cancelled} cancelled")
        }
        binding.tvChangesText.text = "Schedule updated: ${parts.joinToString(", ")}"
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
            putExtra(CalendarContract.Events.TITLE, "${game.awayTeam} @ ${game.homeTeam}")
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
        val exportableGames = myGames.filter { it.startTimeMs > 0 }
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
                appendLine("SUMMARY:${game.awayTeam} @ ${game.homeTeam}")
                appendLine("LOCATION:${CalendarSync.formatRinkLocation(game.rink)}")
                appendLine("DESCRIPTION:Division: ${game.division}\\nGame ID: ${game.gameId}")
                appendLine("END:VEVENT")
            }
            appendLine("END:VCALENDAR")
        }
    }
}
