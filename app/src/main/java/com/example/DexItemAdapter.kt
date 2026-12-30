package com.example

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemDexEntryBinding

class DexItemAdapter(
    private val onItemClick: (DexTreeEntry) -> Unit
) : ListAdapter<DexTreeEntry, DexItemAdapter.DexViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DexViewHolder {
        val binding = ItemDexEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return DexViewHolder(binding)
    }

    override fun onBindViewHolder(holder: DexViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class DexViewHolder(
        private val binding: ItemDexEntryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: DexTreeEntry) {
            val ctx = binding.root.context
            binding.tvDexName.text = item.displayName

            when {
                item.isParentItem -> {
                    binding.ivDexIcon.setImageResource(R.drawable.ic_folder_up)
                    binding.ivDexIcon.imageTintList =
                        ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.md_theme_primary))
                    binding.tvDexMeta.text = ctx.getString(R.string.parent_directory_subtitle)
                }
                item.isPackage -> {
                    binding.ivDexIcon.setImageResource(R.drawable.ic_folder)
                    binding.ivDexIcon.imageTintList =
                        ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.file_folder))
                    binding.tvDexMeta.text = ctx.getString(R.string.viewer_folder_items, item.childCount)
                }
                else -> {
                    binding.ivDexIcon.setImageResource(R.drawable.ic_class)
                    binding.ivDexIcon.imageTintList =
                        ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.file_dex))
                    val counts = ctx.getString(R.string.dex_class_meta, item.methodCount, item.fieldCount)
                    binding.tvDexMeta.text = if (item.superClass.isNotEmpty()) {
                        "$counts · ${item.superClass}"
                    } else {
                        counts
                    }
                }
            }

            binding.root.setOnClickListener { onItemClick(item) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<DexTreeEntry>() {
        override fun areItemsTheSame(oldItem: DexTreeEntry, newItem: DexTreeEntry): Boolean =
            oldItem.fullPath == newItem.fullPath && oldItem.isParentItem == newItem.isParentItem

        override fun areContentsTheSame(oldItem: DexTreeEntry, newItem: DexTreeEntry): Boolean =
            oldItem == newItem
    }
}
