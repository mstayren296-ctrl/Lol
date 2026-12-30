package com.example

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemAppBinding

class AppAdapter(
    private val onAppClick: (AppItem) -> Unit
) : ListAdapter<AppItem, AppAdapter.AppViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return AppViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class AppViewHolder(
        private val binding: ItemAppBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: AppItem) {
            binding.ivAppIcon.setImageDrawable(item.icon)
            binding.tvAppName.text = item.appName
            binding.tvPackageName.text = item.packageName
            binding.tvVersionName.text = "v${item.versionName}"
            binding.tvAppSize.text = ApkUtils.formatSizeMb(item.totalSizeBytes)
            binding.tvSplitBadge.visibility = if (item.isSplitApk) View.VISIBLE else View.GONE

            binding.root.contentDescription = "${item.appName}, ${item.packageName}, version ${item.versionName}, ${ApkUtils.formatSizeMb(item.totalSizeBytes)}"
            binding.root.setOnClickListener { onAppClick(item) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<AppItem>() {
        override fun areItemsTheSame(oldItem: AppItem, newItem: AppItem): Boolean =
            oldItem.packageName == newItem.packageName

        override fun areContentsTheSame(oldItem: AppItem, newItem: AppItem): Boolean =
            oldItem.versionCode == newItem.versionCode &&
                oldItem.totalSizeBytes == newItem.totalSizeBytes &&
                oldItem.appName == newItem.appName &&
                oldItem.isSplitApk == newItem.isSplitApk
    }
}
