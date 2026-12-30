package com.example

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemZipEntryBinding
import java.util.Locale

class ZipItemAdapter(
    private val onEntryClick: (ZipItemEntry) -> Unit,
    private val onEntryLongClick: (ZipItemEntry) -> Unit
) : ListAdapter<ZipItemEntry, ZipItemAdapter.ZipViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ZipViewHolder {
        val binding = ItemZipEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ZipViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ZipViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ZipViewHolder(
        private val binding: ItemZipEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ZipItemEntry) {
            val ctx = binding.root.context
            binding.tvEntryName.text = item.name

            val (iconRes, tintRes) = resolveIconAndTint(item)
            binding.ivEntryIcon.setImageResource(iconRes)
            binding.ivEntryIcon.imageTintList =
                ColorStateList.valueOf(ContextCompat.getColor(ctx, tintRes))

            if (item.isParentItem) {
                binding.tvEntryMeta.text = ctx.getString(R.string.parent_directory_subtitle)
                binding.tvEntryDot.visibility = View.GONE
                binding.tvEntryDate.visibility = View.GONE
                binding.btnEntryMenu.visibility = View.GONE
            } else {
                binding.tvEntryMeta.text = if (item.isDirectory) {
                    ctx.getString(R.string.viewer_folder_items, item.childCount)
                } else {
                    ApkUtils.formatEntrySize(item.size)
                }
                val dateText = ApkUtils.formatDate(item.lastModified)
                if (dateText == "—") {
                    binding.tvEntryDot.visibility = View.GONE
                    binding.tvEntryDate.visibility = View.GONE
                } else {
                    binding.tvEntryDot.visibility = View.VISIBLE
                    binding.tvEntryDate.visibility = View.VISIBLE
                    binding.tvEntryDate.text = dateText
                }
                binding.btnEntryMenu.visibility = View.VISIBLE
                binding.btnEntryMenu.setOnClickListener { onEntryLongClick(item) }
            }

            binding.root.setOnClickListener { onEntryClick(item) }
            binding.root.setOnLongClickListener {
                if (!item.isParentItem) {
                    onEntryLongClick(item)
                    true
                } else {
                    false
                }
            }
        }
    }

    companion object {
        fun resolveIconAndTint(item: ZipItemEntry): Pair<Int, Int> {
            if (item.isParentItem) return R.drawable.ic_folder_up to R.color.md_theme_primary
            if (item.isDirectory) return R.drawable.ic_folder to R.color.file_folder

            val ext = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return when (ext) {
                "dex", "odex", "vdex", "class" -> R.drawable.ic_file_dex to R.color.file_dex
                "xml", "arsc", "json", "yaml", "yml" -> R.drawable.ic_file_xml to R.color.file_xml
                "png", "jpg", "jpeg", "webp", "gif", "svg", "ico", "bmp" ->
                    R.drawable.ic_file_image to R.color.file_image
                "so", "a", "o" -> R.drawable.ic_file_native to R.color.file_native
                "zip", "apk", "apks", "xapk", "jar", "gz", "tar", "7z" ->
                    R.drawable.ic_file_archive to R.color.file_archive
                "rsa", "dsa", "ec", "sf", "mf", "pem", "crt", "cer" ->
                    R.drawable.ic_file_cert to R.color.file_cert
                "txt", "md", "properties", "cfg", "ini", "pro", "kotlin_builtins", "version" ->
                    R.drawable.ic_file_text to R.color.file_text
                else -> R.drawable.ic_file_binary to R.color.file_binary
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ZipItemEntry>() {
        override fun areItemsTheSame(oldItem: ZipItemEntry, newItem: ZipItemEntry): Boolean =
            oldItem.fullPath == newItem.fullPath && oldItem.isParentItem == newItem.isParentItem

        override fun areContentsTheSame(oldItem: ZipItemEntry, newItem: ZipItemEntry): Boolean =
            oldItem == newItem
    }
}
