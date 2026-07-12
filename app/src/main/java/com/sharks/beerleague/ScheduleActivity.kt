package com.sharks.beerleague

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.commit
import com.sharks.beerleague.databinding.ActivityScheduleBinding
import com.sharks.beerleague.model.IceviteRsvpState
import com.sharks.beerleague.ui.IceviteCoordinator
import com.sharks.beerleague.ui.IceviteFragment
import com.sharks.beerleague.ui.IceviteSyncListener
import com.sharks.beerleague.ui.ScheduleFragment

class ScheduleActivity : AppCompatActivity(), IceviteCoordinator, IceviteSyncListener {

    companion object {
        const val EXTRA_TEAMS = "extra_teams"
        private const val TAG_SCHEDULE = "tag_schedule"
        private const val TAG_ICEVITE  = "tag_icevite"
    }

    private lateinit var binding: ActivityScheduleBinding
    private lateinit var scheduleFragment: ScheduleFragment
    private lateinit var iceviteFragment: IceviteFragment

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScheduleBinding.inflate(layoutInflater)
        setContentView(binding.root)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = "My Schedule"

        val userTeams = intent.getStringArrayListExtra(EXTRA_TEAMS)?.toSet() ?: emptySet()
        val myGames   = AppData.allGames
            .filter { it.awayTeam in userTeams || it.homeTeam in userTeams }

        val upcomingCount = myGames.count { it.startTimeMs > System.currentTimeMillis() }
        binding.tvTeamsSummary.text = userTeams.sorted().joinToString(" • ")
        binding.tvGameCount.text    = "$upcomingCount upcoming · ${myGames.size} total games"

        if (savedInstanceState == null) {
            scheduleFragment = ScheduleFragment.newInstance(userTeams)
            iceviteFragment  = IceviteFragment()
            supportFragmentManager.commit {
                add(R.id.fragment_container, scheduleFragment, TAG_SCHEDULE)
                add(R.id.fragment_container, iceviteFragment,  TAG_ICEVITE)
                hide(iceviteFragment)
            }
        } else {
            scheduleFragment = supportFragmentManager.findFragmentByTag(TAG_SCHEDULE) as ScheduleFragment
            iceviteFragment  = supportFragmentManager.findFragmentByTag(TAG_ICEVITE)  as IceviteFragment
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_schedule -> {
                    supportFragmentManager.commit {
                        show(scheduleFragment)
                        hide(iceviteFragment)
                    }
                    true
                }
                R.id.nav_icevite -> {
                    supportFragmentManager.commit {
                        hide(scheduleFragment)
                        show(iceviteFragment)
                    }
                    true
                }
                else -> false
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    // ── IceviteCoordinator (schedule list → icevite WebView) ──────────────────

    override fun submitRsvp(
        iceviteGameId: String,
        state: IceviteRsvpState,
        note: String,
        onResult: (IceviteRsvpState?) -> Unit
    ) {
        iceviteFragment.submitRsvp(iceviteGameId, state, note, onResult)
    }

    // ── IceviteSyncListener (icevite WebView → schedule list) ──────────────────

    override fun onIceviteSynced() {
        if (::scheduleFragment.isInitialized) scheduleFragment.onIceviteSynced()
    }
}
