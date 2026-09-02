package com.sharks.beerleague

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.sharks.beerleague.adapter.DivisionAdapter
import com.sharks.beerleague.databinding.ActivityMainBinding
import com.sharks.beerleague.network.ScheduleScraper
import com.sharks.beerleague.network.SeasonResolver
import com.sharks.beerleague.storage.Prefs
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_SCHEDULE = "open_schedule"
    }

    private lateinit var binding: ActivityMainBinding
    private var divisionAdapter: DivisionAdapter? = null
    private var selectedTeams = emptySet<String>()

    /**
     * Set once per launch when we intend to skip the picker and go straight to the schedule.
     * Cleared after the jump so backing out of the schedule (or rotating) leaves the user on
     * the picker instead of bouncing them forward again.
     */
    private var autoOpenSchedule = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.rvTeams.layoutManager = LinearLayoutManager(this)

        // Restore last-used selection so the user doesn't have to re-pick every launch
        selectedTeams = Prefs.getSelectedTeams(this)

        // Teams are already chosen (or a notification asked for the schedule): open the schedule
        // as soon as the feed lands. Only on a fresh start — never on a config-change recreate.
        autoOpenSchedule = savedInstanceState == null &&
            (selectedTeams.isNotEmpty() || intent.getBooleanExtra(EXTRA_OPEN_SCHEDULE, false))

        bindViewScheduleButton()

        binding.btnSelectAll.setOnClickListener { divisionAdapter?.selectAll() }
        binding.btnClearAll.setOnClickListener { divisionAdapter?.clearAll() }

        fetchSchedule()
    }

    // Called when the activity is already running and receives a new intent
    // (e.g. user taps a notification while MainActivity is in the back stack).
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!intent.getBooleanExtra(EXTRA_OPEN_SCHEDULE, false) || selectedTeams.isEmpty()) return
        if (AppData.allGames.isEmpty()) {
            // The initial fetch is still in flight — jump as soon as it lands.
            autoOpenSchedule = true
        } else {
            openScheduleActivity()
        }
    }

    private fun bindViewScheduleButton() {
        binding.btnViewSchedule.setOnClickListener {
            if (selectedTeams.isEmpty()) {
                Toast.makeText(this, "Please select at least one team", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            openScheduleActivity()
        }
    }

    private fun openScheduleActivity() {
        autoOpenSchedule = false
        val intent = Intent(this, ScheduleActivity::class.java).apply {
            putStringArrayListExtra(ScheduleActivity.EXTRA_TEAMS, ArrayList(selectedTeams))
        }
        startActivity(intent)
    }

    private fun fetchSchedule() {
        binding.progressBar.visibility = View.VISIBLE
        binding.tvStatus.text = if (autoOpenSchedule) {
            "Loading your schedule from SIAHL..."
        } else {
            "Fetching schedule from SIAHL..."
        }
        binding.tvStatus.visibility = View.VISIBLE
        binding.btnViewSchedule.isEnabled = false
        binding.layoutActions.visibility = View.GONE

        lifecycleScope.launch {
            val result = ScheduleScraper.fetchSchedule(SeasonResolver.resolveCurrentSeasonId())

            binding.progressBar.visibility = View.GONE

            result.onSuccess { games ->
                AppData.allGames = games
                val divisions = ScheduleScraper.extractDivisions(games)

                binding.tvStatus.text = "Select your team(s) — ${divisions.size} divisions, ${games.size} games"
                binding.layoutActions.visibility = View.VISIBLE
                bindViewScheduleButton()   // undo the "Retry" listener if this was a retry

                divisionAdapter = DivisionAdapter(
                    divisions        = divisions,
                    initialSelection = selectedTeams,
                ) { teams ->
                    selectedTeams = teams
                    Prefs.setSelectedTeams(this@MainActivity, teams)
                    val count = teams.size
                    binding.btnViewSchedule.isEnabled = count > 0
                    binding.btnViewSchedule.text = if (count > 0) {
                        "View Schedule ($count team${if (count > 1) "s" else ""} selected)"
                    } else {
                        "View My Schedule"
                    }
                }
                binding.rvTeams.adapter = divisionAdapter

                // Restore button label for a pre-existing saved selection
                val count = selectedTeams.size
                binding.btnViewSchedule.isEnabled = count > 0
                binding.btnViewSchedule.text = if (count > 0) {
                    "View Schedule ($count team${if (count > 1) "s" else ""} selected)"
                } else {
                    getString(R.string.view_schedule)
                }

                // Teams already picked (or launched from a notification): skip the picker
                if (autoOpenSchedule && selectedTeams.isNotEmpty()) {
                    openScheduleActivity()
                }

            }.onFailure { error ->
                binding.tvStatus.text = "Failed to load schedule. Check your connection and try again."
                binding.btnViewSchedule.isEnabled = true
                binding.btnViewSchedule.text = "Retry"
                binding.btnViewSchedule.setOnClickListener { fetchSchedule() }
                Toast.makeText(this@MainActivity, "Error: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
    }
}
