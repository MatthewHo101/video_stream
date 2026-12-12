package com.matthewho101.vaultstream

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import java.util.Locale

class FileAdapter(
    private val scope: CoroutineScope,
    private val onClick: (VaultItem) -> Unit,
    private val onLongClick: (VaultItem) -> Unit,
) : RecyclerView.Adapter<FileAdapter.ViewHolder>() {

    private val items = mutableListOf<VaultItem>()

    var viewMode: String = "grid2"
    var baseUrl: String = ""

    fun submitList(newItems: List<VaultItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int {
        return when (viewMode) {
            "list" -> VIEW_TYPE_LIST
            "icons" -> VIEW_TYPE_ICONS
            "grid3", "grid4" -> VIEW_TYPE_GRID_COMPACT
            "large" -> VIEW_TYPE_LARGE
            else -> VIEW_TYPE_GRID
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val layoutRes = when (viewType) {
            VIEW_TYPE_LIST -> R.layout.item_vault_file_list
            VIEW_TYPE_ICONS -> R.layout.item_vault_file_icon
            VIEW_TYPE_GRID_COMPACT -> R.layout.item_vault_file_grid_compact
            VIEW_TYPE_LARGE -> R.layout.item_vault_file_large
            else -> R.layout.item_vault_file_grid
        }
        val view = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val iconText: TextView = itemView.findViewById(R.id.iconText)
        private val thumbImage: ImageView = itemView.findViewById(R.id.thumbImage)
        private val nameText: TextView = itemView.findViewById(R.id.nameText)
        private val infoText: TextView = itemView.findViewById(R.id.infoText)

        fun bind(item: VaultItem) {
            iconText.text = when (item.category) {
                "folder" -> "📁"
                "video" -> "🎬"
                "audio" -> "🎵"
                "image" -> "🖼️"
                "document" -> "📄"
                else -> "📦"
            }
            nameText.text = item.name

            if (viewMode == "icons") {
                infoText.visibility = View.GONE
            } else {
                infoText.visibility = View.VISIBLE
                infoText.text = if (item.isDir) {
                    "Folder"
                } else {
                    val cc = if (item.hasSubtitle) " · CC" else ""
                    if (viewMode == "grid4") {
                        formatBytes(item.size)
                    } else {
                        "${item.category.uppercase(Locale.US)} · ${formatBytes(item.size)}$cc"
                    }
                }
            }

            if (item.hasThumbnail && baseUrl.isNotEmpty()) {
                val width = when (viewMode) {
                    "large" -> 560
                    "icons", "grid4" -> 180
                    "grid3" -> 240
                    else -> 360
                }
                val thumbUrl = ApiClient.buildThumbnailUrl(baseUrl, item.path, width)
                ThumbnailLoader.load(thumbUrl, thumbImage, iconText, scope)
            } else {
                thumbImage.tag = null
                thumbImage.setImageDrawable(null)
                thumbImage.visibility = View.GONE
                iconText.visibility = View.VISIBLE
            }

            itemView.setOnClickListener { onClick(item) }
            itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }
    }

    companion object {
        private const val VIEW_TYPE_LIST = 0
        private const val VIEW_TYPE_ICONS = 1
        private const val VIEW_TYPE_GRID = 2
        private const val VIEW_TYPE_GRID_COMPACT = 3
        private const val VIEW_TYPE_LARGE = 4

        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "0 B"
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var idx = 0
            while (value >= 1024.0 && idx < units.lastIndex) {
                value /= 1024.0
                idx++
            }
            return if (idx == 0) {
                "${value.toLong()} B"
            } else {
                String.format(Locale.US, "%.1f %s", value, units[idx])
            }
        }
    }
}
