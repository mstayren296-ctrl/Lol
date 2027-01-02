package com.example

import android.content.ContentValues
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.databinding.ActivityWifiShareClientBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Receiver / Viewer screen for local Wi-Fi & Mobile Hotspot sharing.
 * Connects strictly to a private LAN/Hotspot IPv4 host via OkHttp, shows the sender's
 * device info & user apps, and downloads requested .apk backups into Downloads/MT_Extractor/.
 */
class WifiShareClientActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWifiShareClientBinding
    private lateinit var adapter: WifiSharedAppAdapter

    private var connectedBaseUrl: String? = null
    private val activeDownloads = mutableSetOf<String>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityWifiShareClientBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()
        setupToolbar()
        setupRecycler()
        setupActions()
    }

    private fun applyWindowInsets() {
        val initialBottom = binding.recyclerSharedApps.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootWifiClient) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = sysBars.top)
            binding.recyclerSharedApps.updatePadding(bottom = initialBottom + sysBars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            finish()
        }
    }

    private fun setupRecycler() {
        adapter = WifiSharedAppAdapter { app ->
            downloadApkBackup(app)
        }
        binding.recyclerSharedApps.apply {
            layoutManager = LinearLayoutManager(this@WifiShareClientActivity)
            adapter = this@WifiShareClientActivity.adapter
            setHasFixedSize(false)
        }
    }

    private fun setupActions() {
        binding.btnConnect.setOnClickListener {
            connectToHost()
        }
        binding.btnRefreshRemote.setOnClickListener {
            connectedBaseUrl?.let { fetchHostData(it) }
        }
        binding.btnSwitchToHost.setOnClickListener {
            startActivity(Intent(this, WifiShareHostActivity::class.java))
        }
        binding.etHostIp.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                connectToHost()
                true
            } else {
                false
            }
        }
    }

    private fun connectToHost() {
        val raw = binding.etHostIp.text?.toString().orEmpty()
        val parsed = WifiShareUtils.parseHostAndPort(raw)
        if (parsed == null) {
            binding.tilHostIp.error = getString(R.string.wifi_share_invalid_ip)
            return
        }
        binding.tilHostIp.error = null
        val (host, port) = parsed
        val baseUrl = "http://$host:$port"
        connectedBaseUrl = baseUrl
        fetchHostData(baseUrl)
    }

    private fun fetchHostData(baseUrl: String) {
        binding.btnConnect.isEnabled = false
        binding.layoutLoading.visibility = View.VISIBLE
        binding.layoutEmpty.visibility = View.GONE
        binding.recyclerSharedApps.visibility = View.GONE
        binding.layoutAppsHeader.visibility = View.GONE

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val infoJson = httpGetString("$baseUrl/info")
                    val appsJson = httpGetString("$baseUrl/apps")
                    parseDeviceInfo(infoJson) to parseAppsList(appsJson)
                }
            }

            binding.btnConnect.isEnabled = true
            binding.layoutLoading.visibility = View.GONE

            result.onSuccess { (info, apps) ->
                binding.cardDeviceInfo.visibility = View.VISIBLE
                binding.tvConnectedDeviceTitle.text = "${info.manufacturer} ${info.model}"
                val batteryStr = if (info.batteryPercent >= 0) {
                    "${info.batteryPercent}%${if (info.isCharging) " (Charging)" else ""}"
                } else {
                    "Unknown"
                }
                binding.tvConnectedDeviceMeta.text = getString(
                    R.string.wifi_share_connected_meta_fmt,
                    info.androidVersion,
                    info.sdkInt,
                    batteryStr,
                    apps.size
                )

                adapter.clearStatuses()
                adapter.submitList(apps)
                binding.layoutAppsHeader.visibility = View.VISIBLE
                binding.tvRemoteAppsCount.text = getString(R.string.wifi_share_remote_apps_count, apps.size)

                if (apps.isEmpty()) {
                    binding.recyclerSharedApps.visibility = View.GONE
                    binding.layoutEmpty.visibility = View.VISIBLE
                    binding.tvEmptyTitle.text = getString(R.string.wifi_share_no_remote_apps_title)
                    binding.tvEmptySubtitle.text = getString(R.string.wifi_share_no_remote_apps_subtitle)
                } else {
                    binding.layoutEmpty.visibility = View.GONE
                    binding.recyclerSharedApps.visibility = View.VISIBLE
                }
            }.onFailure { err ->
                binding.cardDeviceInfo.visibility = View.GONE
                binding.layoutAppsHeader.visibility = View.GONE
                binding.recyclerSharedApps.visibility = View.GONE
                binding.layoutEmpty.visibility = View.VISIBLE
                binding.tvEmptyTitle.text = getString(R.string.wifi_share_connect_failed_title)
                binding.tvEmptySubtitle.text = err.message ?: getString(R.string.wifi_share_connect_failed_hint)
            }
        }
    }

    private fun downloadApkBackup(app: SharedAppItem) {
        val baseUrl = connectedBaseUrl ?: return
        if (!activeDownloads.add(app.packageName)) return

        adapter.updateStatus(app.packageName, BackupStatus.Downloading(0))

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val encodedPkg = URLEncoder.encode(app.packageName, "UTF-8")
                    val url = "$baseUrl/download?pkg=$encodedPkg"
                    val request = Request.Builder().url(url).get().build()

                    val safeName = ApkUtils.sanitizeFileName(app.appName)
                    val safeVer = ApkUtils.sanitizeFileName(app.versionName)
                    val fileName = "${safeName}_${safeVer}.apk"

                    httpClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            throw IOException("HTTP ${response.code}: ${response.message}")
                        }
                        val body = response.body ?: throw IOException("Empty APK response")
                        val totalBytes = body.contentLength().takeIf { it > 0L } ?: app.sizeBytes

                        var lastReportTime = 0L
                        var lastPct = -1
                        val onProgress: (Long) -> Unit = { downloaded ->
                            val now = System.currentTimeMillis()
                            val pct = if (totalBytes > 0L) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            if (pct != lastPct && (now - lastReportTime > 120L || pct == 100)) {
                                lastReportTime = now
                                lastPct = pct
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        adapter.updateStatus(app.packageName, BackupStatus.Downloading(pct))
                                    }
                                }
                            }
                        }

                        body.byteStream().use { input ->
                            saveStreamToDownloads(input, fileName, onProgress)
                        }
                    }
                }
            }

            activeDownloads.remove(app.packageName)
            result.onSuccess { displayPath ->
                adapter.updateStatus(app.packageName, BackupStatus.Saved(displayPath))
                Toast.makeText(
                    this@WifiShareClientActivity,
                    getString(R.string.wifi_share_backup_done, displayPath),
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                val msg = err.message ?: getString(R.string.wifi_share_backup_failed)
                adapter.updateStatus(app.packageName, BackupStatus.Failed(msg))
                Toast.makeText(this@WifiShareClientActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveStreamToDownloads(
        input: InputStream,
        fileName: String,
        onProgress: (Long) -> Unit
    ): String {
        val publicDir = ApkUtils.getPublicExtractorDir(this)
        val directTarget = File(publicDir, fileName)
        val buffer = ByteArray(64 * 1024)

        // 1. Open direct public target first (Scoped Storage fails here before consuming input stream)
        val directTempAndStream: Pair<File, FileOutputStream>? = try {
            if (!publicDir.exists()) publicDir.mkdirs()
            val tempFile = File(publicDir, ".$fileName.tmp")
            tempFile to FileOutputStream(tempFile)
        } catch (_: Exception) {
            null
        }

        if (directTempAndStream != null) {
            val (tempFile, rawOut) = directTempAndStream
            var total = 0L
            BufferedOutputStream(rawOut, 64 * 1024).use { out ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    total += read
                    onProgress(total)
                }
                out.flush()
            }
            if (directTarget.exists()) directTarget.delete()
            if (!tempFile.renameTo(directTarget)) {
                tempFile.copyTo(directTarget, overwrite = true)
                tempFile.delete()
            }
            runCatching {
                MediaScannerConnection.scanFile(
                    this,
                    arrayOf(directTarget.absolutePath),
                    arrayOf("application/vnd.android.package-archive"),
                    null
                )
            }
            return directTarget.absolutePath
        }

        // 2. Scoped storage fallback using MediaStore.Downloads (API 29+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/MT_Extractor")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Unable to create Downloads entry")
            try {
                var total = 0L
                resolver.openOutputStream(uri)?.use { out ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        total += read
                        onProgress(total)
                    }
                    out.flush()
                } ?: throw IOException("Unable to open Downloads output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return "Downloads/MT_Extractor/$fileName"
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }

        // 3. Final fallback to app-specific Downloads folder (API 24-28)
        val fallbackDir = File(
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir,
            "MT_Extractor"
        ).apply { mkdirs() }
        val fallbackFile = File(fallbackDir, fileName)
        var total = 0L
        BufferedOutputStream(FileOutputStream(fallbackFile), 64 * 1024).use { out ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
                onProgress(total)
            }
            out.flush()
        }
        return fallbackFile.absolutePath
    }

    private fun httpGetString(url: String): String {
        val request = Request.Builder().url(url).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Host returned HTTP ${response.code}")
            }
            return response.body?.string() ?: throw IOException("Empty response from host")
        }
    }

    private fun parseDeviceInfo(rawJson: String): SharedDeviceInfo {
        val obj = JSONObject(rawJson)
        return SharedDeviceInfo(
            model = obj.optString("model", "Android Device"),
            manufacturer = obj.optString("manufacturer", "Unknown"),
            androidVersion = obj.optString("androidVersion", "?"),
            sdkInt = obj.optInt("sdkInt", 0),
            batteryPercent = obj.optInt("batteryPercent", -1),
            isCharging = obj.optBoolean("isCharging", false),
            appCount = obj.optInt("appCount", 0),
            port = obj.optInt("port", WifiShareUtils.DEFAULT_PORT)
        )
    }

    private fun parseAppsList(rawJson: String): List<SharedAppItem> {
        val obj = JSONObject(rawJson)
        val arr = obj.optJSONArray("apps") ?: return emptyList()
        val list = ArrayList<SharedAppItem>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val pkg = item.optString("packageName").trim()
            if (pkg.isEmpty()) continue
            list.add(
                SharedAppItem(
                    appName = item.optString("appName", pkg),
                    packageName = pkg,
                    versionName = item.optString("versionName", "1.0"),
                    versionCode = item.optLong("versionCode", 1L),
                    sizeBytes = item.optLong("sizeBytes", 0L)
                )
            )
        }
        return list
    }
}
