package app.vibe.player.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.vibe.player.Resume
import app.vibe.player.databinding.ItemContinueBinding
import app.vibe.player.formatTime

class ContinueAdapter(
    private val onOpen: (Resume) -> Unit,
    private val onClear: (Resume) -> Unit,
) : RecyclerView.Adapter<ContinueAdapter.Holder>() {
    private val items = mutableListOf<Resume>()

    fun submit(list: List<Resume>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemContinueBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        binding.root.vibeFocus(18f)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    inner class Holder(private val binding: ItemContinueBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: Resume) {
            binding.wash.setBackgroundColor(washFor(item.request.title))
            binding.mono.text = monogram(item.request.title)
            binding.title.text = item.request.title
            binding.meta.text = if (item.durationMs > 0) {
                "${formatTime(item.positionMs)}   /   ${formatTime(item.durationMs)}"
            } else {
                formatTime(item.positionMs)
            }
            binding.bar.progress = if (item.durationMs > 0) {
                ((item.positionMs * 1000) / item.durationMs).toInt().coerceIn(0, 1000)
            } else 0
            binding.root.setOnClickListener { onOpen(item) }
            binding.clear.setOnClickListener { onClear(item) }
        }
    }
}
