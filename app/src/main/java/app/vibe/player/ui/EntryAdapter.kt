package app.vibe.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import app.vibe.player.Entry
import app.vibe.player.EntryKind
import app.vibe.player.R
import app.vibe.player.databinding.ItemEntryBinding
import app.vibe.player.databinding.ItemHeaderBinding
import app.vibe.player.databinding.ItemTileBinding
import app.vibe.player.formatTime
import app.vibe.player.prettyTitle

class EntryAdapter(
    private val onClick: (Entry) -> Unit,
    private val onRemove: (Entry) -> Unit,
    private val onOptions: ((Entry) -> Unit)? = null,
    private val onFocus: ((Entry) -> Unit)? = null,
    private val loadThumb: ((Entry, ImageView) -> Unit)? = null,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private val items = mutableListOf<Entry>()
    var grid: Boolean = false

    fun submit(list: List<Entry>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when {
        items[position].kind == EntryKind.HEADER -> HEADER
        grid -> TILE
        else -> ROW
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            HEADER -> Header(ItemHeaderBinding.inflate(inflater, parent, false))
            TILE -> Tile(ItemTileBinding.inflate(inflater, parent, false))
            else -> Row(ItemEntryBinding.inflate(inflater, parent, false))
        }
    }

    fun updateDuration(path: String, durationMs: Long) {
        val index = items.indexOfFirst { it.kind == EntryKind.VIDEO && it.path == path }
        if (index < 0 || items[index].durationMs == durationMs) return
        items[index] = items[index].copy(durationMs = durationMs)
        notifyItemChanged(index, PAYLOAD_WATCH)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && holder is Row) {
            holder.bindWatch(items[position])
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val entry = items[position]
        when (holder) {
            is Header -> holder.binding.label.text = entry.title
            is Row -> holder.bind(entry)
            is Tile -> holder.bind(entry)
        }
    }

    private fun badge(entry: Entry): String = when (entry.kind) {
        EntryKind.DIR -> "DIR"
        EntryKind.VIDEO -> monogram(prettyTitle(entry.title))
        EntryKind.UP -> "UP"
        EntryKind.SERVER -> "SMB"
        EntryKind.HOST -> "LAN"
        EntryKind.DLNA -> "DLNA"
        EntryKind.HEADER -> ""
    }

    private fun paintFrame(frame: View, mark: android.widget.TextView, entry: Entry) {
        val video = entry.kind == EntryKind.VIDEO
        mark.text = badge(entry)
        mark.setTextColor(ContextCompat.getColor(mark.context, if (video) R.color.amber else R.color.mute))
        val wash = entry.kind == EntryKind.VIDEO || entry.kind == EntryKind.DIR
        frame.setBackgroundColor(if (wash) washFor(entry.title) else android.graphics.Color.TRANSPARENT)
    }

    private fun hook(view: View, entry: Entry, options: View?) {
        view.setOnClickListener { onClick(entry) }
        view.setOnFocusChangeListener { _, has ->
            if (has) onFocus?.invoke(entry)
        }
        val menu = onOptions != null && (entry.kind == EntryKind.VIDEO || entry.kind == EntryKind.DIR)
        view.setOnLongClickListener {
            if (!menu) return@setOnLongClickListener false
            onOptions?.invoke(entry)
            true
        }
        options?.visibility = if (menu) View.VISIBLE else View.GONE
        options?.setOnClickListener { onOptions?.invoke(entry) }
        if (view.isFocused) onFocus?.invoke(entry)
    }

    private inner class Header(val binding: ItemHeaderBinding) : RecyclerView.ViewHolder(binding.root)

    private inner class Row(val binding: ItemEntryBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(entry: Entry) {
            val video = entry.kind == EntryKind.VIDEO
            val framed = video || entry.kind == EntryKind.DIR
            binding.mark.visibility = if (framed) View.GONE else View.VISIBLE
            if (!framed) {
                binding.mark.text = badge(entry)
                binding.mark.setTextColor(
                    ContextCompat.getColor(binding.mark.context, R.color.mute),
                )
            }
            binding.frame.visibility = if (framed) View.VISIBLE else View.GONE
            if (framed) {
                binding.still.text = if (video) monogram(prettyTitle(entry.title)) else "DIR"
                binding.still.visibility = View.VISIBLE
                binding.frame.setBackgroundColor(washFor(entry.title))
                binding.shot.setImageDrawable(null)
                binding.shot.visibility = View.GONE
                loadThumb?.invoke(entry, binding.shot)
            }
            binding.title.text = entry.title
            binding.meta.text = entry.meta
            binding.remove.visibility = if (entry.kind == EntryKind.SERVER) View.VISIBLE else View.GONE
            binding.remove.setOnClickListener { onRemove(entry) }
            bindWatch(entry)
            hook(binding.root, entry, binding.options)
            binding.root.isFocusable = true
            binding.root.isClickable = true
        }

        fun bindWatch(entry: Entry) {
            val video = entry.kind == EntryKind.VIDEO
            binding.progress.visibility = if (video) View.VISIBLE else View.GONE
            binding.length.visibility = if (video) View.VISIBLE else View.GONE
            if (!video) return
            val duration = entry.durationMs
            val position = entry.resumeMs.coerceAtLeast(0L)
            if (duration <= 0L) {
                binding.bar.progress = 0
                binding.remain.text = ""
                binding.length.text = "—"
                return
            }
            val watched = position.coerceAtMost(duration)
            val left = ((duration - watched) * 100L / duration).toInt().coerceIn(0, 100)
            val done = duration > 30_000L && position >= duration - 15_000L
            val started = position >= 1_500L
            binding.bar.progress = if (done) 1000 else ((watched * 1000L) / duration).toInt().coerceIn(0, 1000)
            binding.remain.text = when {
                done -> "0% left"
                !started -> "100% left"
                else -> "$left% left"
            }
            binding.length.text = formatTime(duration)
        }
    }

    private inner class Tile(val binding: ItemTileBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(entry: Entry) {
            paintFrame(binding.frame, binding.mark, entry)
            binding.title.text = if (entry.kind == EntryKind.VIDEO) prettyTitle(entry.title) else entry.title
            binding.meta.text = entry.meta
            binding.shot.setImageDrawable(null)
            binding.shot.visibility = View.GONE
            binding.mark.visibility = View.VISIBLE
            binding.root.vibeFocus(16f) { has ->
                if (has) onFocus?.invoke(entry)
            }
            binding.root.setOnClickListener { onClick(entry) }
            binding.root.setOnLongClickListener {
                if (onOptions == null || (entry.kind != EntryKind.VIDEO && entry.kind != EntryKind.DIR)) {
                    return@setOnLongClickListener false
                }
                onOptions.invoke(entry)
                true
            }
            if (binding.root.isFocused) onFocus?.invoke(entry)
            loadThumb?.invoke(entry, binding.shot)
        }
    }

    companion object {
        private const val HEADER = 0
        private const val ROW = 1
        private const val TILE = 2
        private const val PAYLOAD_WATCH = "watch"
    }
}
