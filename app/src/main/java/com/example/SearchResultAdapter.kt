package com.example

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemSearchResultBinding

enum class SearchResultType {
    FILE,
    XML,
    STRING,
    METHOD,
    CLASS
}

data class GlobalSearchResult(
    val id: String,
    val type: SearchResultType,
    val title: String,
    val snippet: String,
    val entryPath: String,
    val classDescriptor: String? = null
)

class SearchResultAdapter(
    private val onClick: (GlobalSearchResult) -> Unit
) : ListAdapter<GlobalSearchResult, SearchResultAdapter.ViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemSearchResultBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(
        private val binding: ItemSearchResultBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: GlobalSearchResult) {
            val ctx = binding.root.context
            binding.tvResultBadge.text = item.type.name
            binding.tvResultTitle.text = item.title
            binding.tvResultSnippet.text = item.snippet

            val (bgColorRes, fgColorRes) = when (item.type) {
                SearchResultType.STRING -> R.color.status_warning_bg to R.color.status_warning_fg
                SearchResultType.METHOD -> R.color.status_success_bg to R.color.status_success_fg
                SearchResultType.CLASS -> R.color.status_split_bg to R.color.status_split_fg
                SearchResultType.XML -> R.color.md_theme_primaryContainer to R.color.md_theme_onPrimaryContainer
                SearchResultType.FILE -> R.color.md_theme_secondaryContainer to R.color.md_theme_onSecondaryContainer
            }
            binding.tvResultBadge.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(ctx, bgColorRes))
            binding.tvResultBadge.setTextColor(ContextCompat.getColor(ctx, fgColorRes))

            binding.root.setOnClickListener { onClick(item) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<GlobalSearchResult>() {
            override fun areItemsTheSame(oldItem: GlobalSearchResult, newItem: GlobalSearchResult): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: GlobalSearchResult, newItem: GlobalSearchResult): Boolean =
                oldItem == newItem
        }
    }
}
