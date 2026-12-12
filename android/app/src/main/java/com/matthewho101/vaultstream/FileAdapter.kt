package com.matthewho101.vaultstream

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.matthewho101.vaultstream.databinding.ItemVaultFileBinding
import java.util.Locale

class FileAdapter(
    private val onClick: (VaultItem) -> Unit,
    private val onLongClick: (VaultItem) -> Unit,
) : RecyclerView.Adapter<FileAdapter.ViewHolder>() {

    private val items = mutableListOf<VaultItem>()

    fun submitList(newItems: List<VaultItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemVaultFileBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(private val binding: ItemVaultFileBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: VaultItem) {
            binding.iconText.text = when (item.category) {
                "folder" -> "📁"
                "video" -> "🎬"
                "audio" -> "🎵"
                "image" -> "🖼️"
                "document" -> "📄"
                else -> "📦"
            }
            binding.nameText.text = item.name
            binding.infoText.text = if (item.isDir) {
                "Folder"
            } else {
                val cc = if (item.hasSubtitle) " · CC" else ""
                "${item.category.uppercase(Locale.US)} · ${formatBytes(item.size)}$cc"
            }

            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }
    }

    companion object {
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
