package com.sharks.beerleague.adapter

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableString
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.sharks.beerleague.R
import com.sharks.beerleague.databinding.ItemGameBinding
import com.sharks.beerleague.model.Game
import com.sharks.beerleague.model.IceviteGame
import com.sharks.beerleague.model.IceviteRsvpState
import java.text.SimpleDateFormat
import java.util.*

class GameAdapter(
    private val games: List<Game>,
    private val userTeams: Set<String>,
    private var iceviteMap: Map<String, IceviteGame>,
    private val onAddToCalendar: (Game) -> Unit,
    private val onRsvp: (Game, IceviteGame, IceviteRsvpState) -> Unit
) : RecyclerView.Adapter<GameAdapter.GameViewHolder>() {

    private val displayDateFormat = SimpleDateFormat("EEE, MMM d yyyy", Locale.US)
    private val parsedDateFormat = SimpleDateFormat("EEE MMM d h:mm a", Locale.US)

    /** Refresh the SIAHL↔icevite mapping (e.g. after a sync or a successful RSVP). */
    fun updateIceviteMap(map: Map<String, IceviteGame>) {
        iceviteMap = map
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        GameViewHolder(
            ItemGameBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )

    override fun getItemCount() = games.size

    override fun onBindViewHolder(holder: GameViewHolder, position: Int) {
        holder.bind(games[position])
    }

    inner class GameViewHolder(private val binding: ItemGameBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(game: Game) {
            val isUserHome = game.homeTeam in userTeams
            val isUserAway = game.awayTeam in userTeams

            // Format date with year if we have a valid timestamp
            val dateDisplay = if (game.startTimeMs > 0) {
                val cal = Calendar.getInstance(TimeZone.getTimeZone("America/Los_Angeles"))
                cal.timeInMillis = game.startTimeMs
                "${game.date}, ${cal.get(Calendar.YEAR)}"
            } else {
                game.date
            }
            binding.tvDate.text = dateDisplay
            binding.tvTime.text = game.time
            binding.tvRink.text = game.rink
            binding.tvDivision.text = game.division

            // Matchup — an unseeded playoff row has no teams to show at all
            if (game.isPlayoff && game.isUnseeded) {
                val ctx = binding.root.context
                binding.tvMatchup.text = if (game.playoffSlotCount > 1) {
                    ctx.resources.getQuantityString(
                        R.plurals.playoff_night_tbd,
                        game.playoffSlotCount,
                        game.playoffSlotCount
                    )
                } else {
                    ctx.getString(R.string.playoff_slot_tbd)
                }
            } else {
                // Bold the user's team in the matchup
                val matchupText = "${game.awayLabel}  vs  ${game.homeLabel}"
                val spannable = SpannableString(matchupText)
                if (isUserAway) {
                    spannable.setSpan(StyleSpan(Typeface.BOLD), 0, game.awayLabel.length, 0)
                }
                if (isUserHome) {
                    val start = matchupText.lastIndexOf(game.homeLabel)
                    if (start >= 0) {
                        spannable.setSpan(StyleSpan(Typeface.BOLD), start, start + game.homeLabel.length, 0)
                    }
                }
                binding.tvMatchup.text = spannable
            }

            binding.tvPlayoff.visibility = if (game.isPlayoff) View.VISIBLE else View.GONE

            // Home/Away badge
            when {
                isUserHome -> {
                    binding.tvHomeAway.visibility = View.VISIBLE
                    binding.tvHomeAway.text = "HOME"
                    binding.tvHomeAway.setBackgroundResource(R.drawable.bg_badge_home)
                }
                isUserAway -> {
                    binding.tvHomeAway.visibility = View.VISIBLE
                    binding.tvHomeAway.text = "AWAY"
                    binding.tvHomeAway.setBackgroundResource(R.drawable.bg_badge_away)
                }
                else -> binding.tvHomeAway.visibility = View.GONE
            }

            // Only offer add-to-calendar for a single dated slot — a collapsed playoff night
            // spans several ice times and there's nothing concrete to put on the calendar yet.
            binding.btnAddToCalendar.isEnabled = game.startTimeMs > 0 && game.playoffSlotCount == 1
            binding.btnAddToCalendar.setOnClickListener { onAddToCalendar(game) }

            bindRsvp(game)
        }

        private fun bindRsvp(game: Game) {
            val ic = iceviteMap[game.gameId]
            if (ic == null) {
                binding.layoutRsvp.visibility = View.GONE
                return
            }
            binding.layoutRsvp.visibility = View.VISIBLE
            binding.tvRsvpStatus.text = "icevite RSVP: ${ic.state.label}"

            styleRsvpButton(binding.btnRsvpIn,    ic.state == IceviteRsvpState.IN)
            styleRsvpButton(binding.btnRsvpMaybe, ic.state == IceviteRsvpState.MAYBE)
            styleRsvpButton(binding.btnRsvpOut,   ic.state == IceviteRsvpState.OUT)

            binding.btnRsvpIn.setOnClickListener    { onRsvp(game, ic, IceviteRsvpState.IN) }
            binding.btnRsvpMaybe.setOnClickListener { onRsvp(game, ic, IceviteRsvpState.MAYBE) }
            binding.btnRsvpOut.setOnClickListener   { onRsvp(game, ic, IceviteRsvpState.OUT) }
        }

        private fun styleRsvpButton(btn: MaterialButton, active: Boolean) {
            val teal = ContextCompat.getColor(btn.context, R.color.sharks_teal)
            if (active) {
                btn.backgroundTintList = ColorStateList.valueOf(teal)
                btn.setTextColor(ContextCompat.getColor(btn.context, R.color.white))
            } else {
                btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                btn.setTextColor(teal)
            }
        }
    }
}
