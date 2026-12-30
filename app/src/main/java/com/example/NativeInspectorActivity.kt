package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ActivityNativeInspectorBinding
import com.example.databinding.ItemStaticScanBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class NativeInspectorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNativeInspectorBinding
    private lateinit var adapter: NativeAdapter

    private var allSymbols: List<NativeSymbolItem> = emptyList()
    private var filterQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityNativeInspectorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val soPath = intent.getStringExtra(EXTRA_SO_PATH).orEmpty()
        applyWindowInsets()
        setupUi()
        loadSoFile(soPath)
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.toolbarNative.updatePadding(top = sysBars.top)
            binding.recyclerNative.updatePadding(bottom = sysBars.bottom + 24)
            insets
        }
    }

    private fun setupUi() {
        binding.toolbarNative.setNavigationOnClickListener { finish() }

        adapter = NativeAdapter { item ->
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Native Symbol", item.name))
            Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }
        binding.recyclerNative.layoutManager = LinearLayoutManager(this)
        binding.recyclerNative.adapter = adapter

        binding.etFilterNative.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterQuery = s?.toString().orEmpty().trim()
                renderList()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun loadSoFile(path: String) {
        binding.pbNative.visibility = View.VISIBLE
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                val f = File(path)
                if (f.exists()) NativeLibraryInspector.inspectSoFile(f) else emptyList()
            }
            allSymbols = list
            binding.pbNative.visibility = View.GONE
            renderList()
            binding.toolbarNative.subtitle = "Found ${list.size} symbols & strings"
        }
    }

    private fun renderList() {
        val q = filterQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            allSymbols
        } else {
            allSymbols.filter {
                it.name.lowercase(Locale.ROOT).contains(q) ||
                    it.type.lowercase(Locale.ROOT).contains(q)
            }
        }
        adapter.submit(filtered)
    }

    private inner class NativeAdapter(
        private val onClick: (NativeSymbolItem) -> Unit
    ) : RecyclerView.Adapter<NativeAdapter.ViewHolder>() {

        private var items: List<NativeSymbolItem> = emptyList()

        fun submit(newItems: List<NativeSymbolItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemStaticScanBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        inner class ViewHolder(private val b: ItemStaticScanBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: NativeSymbolItem) {
                b.tvScanCategory.text = item.type
                b.tvScanSource.text = String.format("Offset: 0x%X", item.offset)
                b.tvScanValue.text = item.name
                b.btnCopyScanItem.setOnClickListener { onClick(item) }
                b.root.setOnClickListener { onClick(item) }
            }
        }
    }

    companion object {
        const val EXTRA_SO_PATH = "extra_so_path"
    }
}
