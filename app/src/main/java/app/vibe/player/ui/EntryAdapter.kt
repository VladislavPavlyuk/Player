package app.vibe.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import app.vibe.player.Entry
import app.vibe.player.EntryKind
import app.vibe.player.R
import app.vibe.player.databinding.ItemEntryBinding
import app.vibe.player.databinding.ItemHeaderBinding

class EntryAdapter(
    private val onClick: (Entry) -> Unit,
    private val onRemove: (Entry) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private val items = mutableListOf<Entry>()

    fun submit(list: List<Entry>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int =
        if (items[position].kind == EntryKind.HEADER) HEADER else ROW

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == HEADER) {
            Header(ItemHeaderBinding.inflate(inflater, parent, false))
        } else {
            Row(ItemEntryBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val entry = items[position]
        when (holder) {
            is Header -> holder.binding.label.text = entry.title
            is Row -> holder.bind(entry)
        }
    }

    private inner class Header(val binding: ItemHeaderBinding) : RecyclerView.ViewHolder(binding.root)

    private inner class Row(val binding: ItemEntryBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(entry: Entry) {
            val amber = ContextCompat.getColor(binding.root.context, R.color.amber)
            val mute = ContextCompat.getColor(binding.root.context, R.color.mute)
            binding.mark.text = when (entry.kind) {
                EntryKind.DIR -> "DIR"
                EntryKind.VIDEO -> "MOV"
                EntryKind.UP -> "UP"
                EntryKind.SERVER -> "SMB"
                EntryKind.HOST -> "LAN"
                EntryKind.DLNA -> "DLNA"
                EntryKind.HEADER -> ""
            }
            binding.mark.setTextColor(if (entry.kind == EntryKind.VIDEO) amber else mute)
            binding.title.text = entry.title
            binding.meta.text = entry.meta
            binding.remove.visibility = if (entry.kind == EntryKind.SERVER) View.VISIBLE else View.GONE
            binding.remove.setOnClickListener { onRemove(entry) }
            binding.root.setOnClickListener { onClick(entry) }
            binding.root.isFocusable = true
            binding.root.isClickable = true
        }
    }

    companion object {
        private const val HEADER = 0
        private const val ROW = 1
    }
}
