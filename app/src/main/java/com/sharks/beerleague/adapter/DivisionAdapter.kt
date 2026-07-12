package com.sharks.beerleague.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.sharks.beerleague.databinding.ItemDivisionBinding
import com.sharks.beerleague.databinding.ItemTeamBinding
import com.sharks.beerleague.model.Division

class DivisionAdapter(
    private val divisions: List<Division>,
    private val initialSelection: Set<String> = emptySet(),
    private val onSelectionChanged: (selectedTeams: Set<String>) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_TEAM = 1
    }

    // Tracks selections independently of list expansion state
    private val selectedTeams = mutableSetOf<String>().apply { addAll(initialSelection) }

    // Flat list: either a Division (header) or a Pair<teamName, divisionName> (team row)
    private val flatItems = mutableListOf<Any>()

    init {
        rebuildItems()
    }

    private fun rebuildItems() {
        flatItems.clear()
        for (div in divisions) {
            flatItems.add(div)
            if (div.isExpanded) {
                div.teams.forEach { team -> flatItems.add(Pair(team, div.name)) }
            }
        }
    }

    override fun getItemViewType(position: Int) =
        if (flatItems[position] is Division) TYPE_HEADER else TYPE_TEAM

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == TYPE_HEADER) {
            HeaderViewHolder(
                ItemDivisionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
        } else {
            TeamViewHolder(
                ItemTeamBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
        }
    }

    override fun getItemCount() = flatItems.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = flatItems[position]) {
            is Division -> (holder as HeaderViewHolder).bind(item)
            is Pair<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                (holder as TeamViewHolder).bind(item as Pair<String, String>)
            }
        }
    }

    fun getSelectedTeams(): Set<String> = selectedTeams.toSet()

    fun selectAll() {
        divisions.forEach { div -> div.teams.forEach { selectedTeams.add(it) } }
        notifyDataSetChanged()
        onSelectionChanged(selectedTeams.toSet())
    }

    fun clearAll() {
        selectedTeams.clear()
        notifyDataSetChanged()
        onSelectionChanged(selectedTeams.toSet())
    }

    inner class HeaderViewHolder(private val binding: ItemDivisionBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(division: Division) {
            val selectedCount = division.teams.count { it in selectedTeams }
            binding.tvDivisionName.text = division.name
            binding.tvTeamCount.text = if (selectedCount > 0) {
                "$selectedCount / ${division.teams.size} selected"
            } else {
                "${division.teams.size} teams"
            }
            binding.ivExpand.rotation = if (division.isExpanded) 180f else 0f

            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                division.isExpanded = !division.isExpanded
                binding.ivExpand.animate().rotation(if (division.isExpanded) 180f else 0f).setDuration(200).start()
                rebuildItems()
                notifyDataSetChanged()
            }
        }
    }

    inner class TeamViewHolder(private val binding: ItemTeamBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: Pair<String, String>) {
            val (teamName, _) = item
            binding.tvTeamName.text = teamName
            // Checkbox is non-clickable (set in XML); only the root handles clicks.
            // Clear listener before setting isChecked to avoid spurious callbacks.
            binding.cbTeam.setOnCheckedChangeListener(null)
            binding.cbTeam.isChecked = teamName in selectedTeams

            binding.root.setOnClickListener {
                if (teamName in selectedTeams) {
                    selectedTeams.remove(teamName)
                    binding.cbTeam.isChecked = false
                } else {
                    selectedTeams.add(teamName)
                    binding.cbTeam.isChecked = true
                }
                notifyDataSetChanged()
                onSelectionChanged(selectedTeams.toSet())
            }
        }
    }
}
