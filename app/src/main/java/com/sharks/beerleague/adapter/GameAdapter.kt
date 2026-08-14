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

            // Matchup — an unseeded playoff row has no teams of its own, but the bracket and the
            // current standings can usually say who's in line to play it.
            val projection = game.projection
            binding.tvProjectionNote.visibility = View.GONE
            if (game.isPlayoff && game.isUnseeded) {
                val ctx = binding.root.context
                when {
                    projection != null && game.playoffSlotCount == 1 -> {
                        binding.tvMatchup.text = matchupText(
                            away      = projection.away.label,
                            home      = projection.home.label,
                            boldAway  = projection.away.isTeam(userTeams),
                            boldHome  = projection.home.isTeam(userTeams)
                        )
                        binding.tvProjectionNote.text = ctx.getString(
                            if (projection.isProjected) R.string.playoff_round_projected
                            else R.string.playoff_round_seeded,
                            projection.roundLabel
                        )
                        binding.tvProjectionNote.visibility = View.VISIBLE
                    }
                    game.playoffSlotCount > 1 -> {
                        binding.tvMatchup.text = ctx.resources.getQuantityString(
                            R.plurals.playoff_night_tbd,
                            game.playoffSlotCount,
                            game.playoffSlotCount
                        )
                    }
                    else -> binding.tvMatchup.text = ctx.getString(R.string.playoff_slot_tbd)
                }
            } else {
                binding.tvMatchup.text = matchupText(
                    away     = game.awayLabel,
                    home     = game.homeLabel,
                    boldAway = isUserAway,
                    boldHome = isUserHome
                )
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

        /**
         * "{away}  vs  {home}", with the user's own side in bold. Spans are taken from the ends of
         * the string rather than by searching for the name — one team's name can contain another's
         * ("Bandits" and "Bandits 2"), and a projected side reads "#3 Bandits".
         */
        private fun matchupText(
            away: String, home: String, boldAway: Boolean, boldHome: Boolean
        ): SpannableString {
            val text = "$away  vs  $home"
            val spannable = SpannableString(text)
            if (boldAway && away.isNotEmpty()) {
                spannable.setSpan(StyleSpan(Typeface.BOLD), 0, away.length, 0)
            }
            if (boldHome && home.isNotEmpty()) {
                spannable.setSpan(StyleSpan(Typeface.BOLD), text.length - home.length, text.length, 0)
            }
            return spannable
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
