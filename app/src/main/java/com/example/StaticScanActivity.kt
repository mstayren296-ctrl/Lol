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
import com.example.databinding.ActivityStaticScanBinding
import com.example.databinding.ItemStaticScanBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class StaticScanActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStaticScanBinding
    private lateinit var adapter: ScanAdapter

    private var allItems: List<StaticScanItem> = emptyList()
    private var filterQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityStaticScanBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val apkPath = intent.getStringExtra(EXTRA_APK_PATH).orEmpty()
        applyWindowInsets()
        setupUi()
        runScan(apkPath)
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.toolbarStaticScan.updatePadding(top = sysBars.top)
            binding.recyclerStaticScan.updatePadding(bottom = sysBars.bottom + 24)
            insets
        }
    }

    private fun setupUi() {
        binding.toolbarStaticScan.setNavigationOnClickListener { finish() }

        adapter = ScanAdapter { item ->
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Scan Item", item.value))
            Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }
        binding.recyclerStaticScan.layoutManager = LinearLayoutManager(this)
        binding.recyclerStaticScan.adapter = adapter

        binding.etFilterStaticScan.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterQuery = s?.toString().orEmpty().trim()
                renderList()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun runScan(apkPath: String) {
        binding.pbStaticScan.visibility = View.VISIBLE
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                val f = File(apkPath)
                if (f.exists()) StaticEndpointScanner.scanApk(f) else emptyList()
            }
            allItems = list
            binding.pbStaticScan.visibility = View.GONE
            renderList()
            binding.toolbarStaticScan.subtitle = "Found ${list.size} endpoints & secrets"
        }
    }

    private fun renderList() {
        val q = filterQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            allItems
        } else {
            allItems.filter {
                it.value.lowercase(Locale.ROOT).contains(q) ||
                    it.category.lowercase(Locale.ROOT).contains(q) ||
                    it.sourceFile.lowercase(Locale.ROOT).contains(q)
            }
        }
        adapter.submit(filtered)
    }

    private inner class ScanAdapter(
        private val onClick: (StaticScanItem) -> Unit
    ) : RecyclerView.Adapter<ScanAdapter.ViewHolder>() {

        private var items: List<StaticScanItem> = emptyList()

        fun submit(newItems: List<StaticScanItem>) {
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
            fun bind(item: StaticScanItem) {
                b.tvScanCategory.text = item.category
                b.tvScanSource.text = item.sourceFile
                b.tvScanValue.text = item.value
                b.btnCopyScanItem.setOnClickListener { onClick(item) }
                b.root.setOnClickListener { onClick(item) }
            }
        }
    }

    companion object {
        const val EXTRA_APK_PATH = "extra_apk_path"
    }
}
