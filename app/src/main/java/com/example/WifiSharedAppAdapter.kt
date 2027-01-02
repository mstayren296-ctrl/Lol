package com.example

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemWifiSharedAppBinding

class WifiSharedAppAdapter(
    private val onBackupClick: (SharedAppItem) -> Unit
) : ListAdapter<SharedAppItem, WifiSharedAppAdapter.AppViewHolder>(DiffCallback) {

    private val statusMap = mutableMapOf<String, BackupStatus>()

    fun updateStatus(packageName: String, status: BackupStatus) {
        statusMap[packageName] = status
        val index = currentList.indexOfFirst { it.packageName == packageName }
        if (index >= 0) {
            notifyItemChanged(index)
        }
    }

    fun clearStatuses() {
        statusMap.clear()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemWifiSharedAppBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return AppViewHolder(binding, onBackupClick)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        val item = getItem(position)
        holder.bind(item, statusMap[item.packageName] ?: BackupStatus.Idle)
    }

    class AppViewHolder(
        private val binding: ItemWifiSharedAppBinding,
        private val onBackupClick: (SharedAppItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SharedAppItem, status: BackupStatus) {
            val ctx = binding.root.context
            binding.tvSharedAppName.text = item.appName
            binding.tvSharedPackage.text = item.packageName
            binding.tvSharedVersion.text = "v${item.versionName}"
            binding.tvSharedSize.text = ApkUtils.formatEntrySize(item.sizeBytes)

            when (status) {
                BackupStatus.Idle -> {
                    binding.tvBackupState.visibility = View.GONE
                    binding.btnBackupApk.isEnabled = true
                    binding.btnBackupApk.text = ctx.getString(R.string.wifi_share_backup_btn)
                    binding.btnBackupApk.setIconResource(R.drawable.ic_download)
                }

                is BackupStatus.Downloading -> {
                    binding.tvBackupState.visibility = View.VISIBLE
                    binding.tvBackupState.setTextColor(
                        ContextCompat.getColor(ctx, R.color.md_theme_primary)
                    )
                    binding.tvBackupState.text = if (status.progressPercent > 0) {
                        ctx.getString(R.string.wifi_share_downloading_pct, status.progressPercent)
                    } else {
                        ctx.getString(R.string.wifi_share_downloading)
                    }
                    binding.btnBackupApk.isEnabled = false
                    binding.btnBackupApk.text = if (status.progressPercent > 0) {
                        "${status.progressPercent}%"
                    } else {
                        "..."
                    }
                    binding.btnBackupApk.setIconResource(R.drawable.ic_download)
                }

                is BackupStatus.Saved -> {
                    binding.tvBackupState.visibility = View.VISIBLE
                    binding.tvBackupState.setTextColor(
                        ContextCompat.getColor(ctx, R.color.status_success_fg)
                    )
                    binding.tvBackupState.text = ctx.getString(R.string.wifi_share_saved_state, status.displayPath)
                    binding.btnBackupApk.isEnabled = true
                    binding.btnBackupApk.text = ctx.getString(R.string.wifi_share_saved_btn)
                    binding.btnBackupApk.setIconResource(R.drawable.ic_check_circle)
                }

                is BackupStatus.Failed -> {
                    binding.tvBackupState.visibility = View.VISIBLE
                    binding.tvBackupState.setTextColor(
                        ContextCompat.getColor(ctx, R.color.http_delete_fg)
                    )
                    binding.tvBackupState.text = status.message
                    binding.btnBackupApk.isEnabled = true
                    binding.btnBackupApk.text = ctx.getString(R.string.wifi_share_retry_btn)
                    binding.btnBackupApk.setIconResource(R.drawable.ic_refresh)
                }
            }

            binding.btnBackupApk.setOnClickListener {
                onBackupClick(item)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<SharedAppItem>() {
        override fun areItemsTheSame(oldItem: SharedAppItem, newItem: SharedAppItem): Boolean {
            return oldItem.packageName == newItem.packageName
        }

        override fun areContentsTheSame(oldItem: SharedAppItem, newItem: SharedAppItem): Boolean {
            return oldItem == newItem
        }
    }
}
