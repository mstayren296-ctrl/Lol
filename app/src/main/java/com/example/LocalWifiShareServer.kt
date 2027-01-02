package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale

/**
 * Lightweight, strictly read-only local HTTP server for LAN/Hotspot app info & APK backup sharing.
 *
 * Security invariants:
 * - Only accepts HTTP GET requests.
 * - Only exposes installed non-system (user) applications.
 * - Never accepts file paths from clients; /download only streams sourceDir resolved via PackageManager.
 * - Intended to run exclusively while the user has explicitly started sharing on the Host screen.
 */
class LocalWifiShareServer(
    private val context: Context,
    port: Int,
    private val onRequestEvent: (WifiShareLogEntry) -> Unit
) : NanoHTTPD(port) {

    @Volatile
    private var cachedUserApps: List<SharedAppItem> = emptyList()

    fun refreshUserAppCache(): List<SharedAppItem> {
        val list = queryUserApps(context)
        cachedUserApps = list
        return list
    }

    override fun serve(session: IHTTPSession): Response {
        val method = session.method?.name ?: "UNKNOWN"
        val uri = session.uri ?: "/"
        val remoteIp = session.remoteIpAddress ?: "local"

        if (session.method != Method.GET) {
            emitLog(method, uri, 405, "Rejected non-GET from $remoteIp")
            return jsonError(Response.Status.METHOD_NOT_ALLOWED, "Only GET requests are allowed")
        }

        return try {
            when (uri) {
                "/" -> {
                    val body = JSONObject().apply {
                        put("service", "APK Extractor Local Wi-Fi Share")
                        put("mode", "read-only")
                        put("endpoints", JSONArray(listOf("/info", "/apps", "/download?pkg=<package_name>")))
                    }.toString()
                    emitLog(method, uri, 200, "Service info sent to $remoteIp")
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
                }

                "/info" -> {
                    val apps = cachedUserApps.ifEmpty { refreshUserAppCache() }
                    val info = WifiShareUtils.buildDeviceInfo(context, apps.size, listeningPort)
                    val body = JSONObject().apply {
                        put("model", info.model)
                        put("manufacturer", info.manufacturer)
                        put("androidVersion", info.androidVersion)
                        put("sdkInt", info.sdkInt)
                        put("batteryPercent", info.batteryPercent)
                        put("isCharging", info.isCharging)
                        put("appCount", info.appCount)
                        put("port", info.port)
                    }.toString()
                    emitLog(method, uri, 200, "Device info sent to $remoteIp")
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
                }

                "/apps" -> {
                    val apps = refreshUserAppCache()
                    val jsonApps = JSONArray()
                    for (app in apps) {
                        jsonApps.put(
                            JSONObject().apply {
                                put("appName", app.appName)
                                put("packageName", app.packageName)
                                put("versionName", app.versionName)
                                put("versionCode", app.versionCode)
                                put("sizeBytes", app.sizeBytes)
                            }
                        )
                    }
                    val body = JSONObject().apply {
                        put("count", apps.size)
                        put("apps", jsonApps)
                    }.toString()
                    emitLog(method, uri, 200, "Sent ${apps.size} user apps to $remoteIp")
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
                }

                "/download" -> handleDownload(session, method, remoteIp)

                else -> {
                    emitLog(method, uri, 404, "Not found for $remoteIp")
                    jsonError(Response.Status.NOT_FOUND, "Unknown endpoint: $uri")
                }
            }
        } catch (e: Exception) {
            emitLog(method, uri, 500, "Error: ${e.message ?: "internal"}")
            jsonError(Response.Status.INTERNAL_ERROR, "Server error while handling request")
        }
    }

    private fun handleDownload(session: IHTTPSession, method: String, remoteIp: String): Response {
        val pkgName = session.parameters["pkg"]?.firstOrNull()?.trim().orEmpty()
        if (pkgName.isEmpty() || !PACKAGE_NAME_REGEX.matches(pkgName)) {
            emitLog(method, "/download", 400, "Invalid package param from $remoteIp")
            return jsonError(Response.Status.BAD_REQUEST, "Missing or invalid 'pkg' parameter")
        }

        val pm = context.packageManager
        val pkgInfo: PackageInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkgName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkgName, 0)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            emitLog(method, "/download?pkg=$pkgName", 404, "Package not found ($remoteIp)")
            return jsonError(Response.Status.NOT_FOUND, "App not installed: $pkgName")
        }

        val appInfo = pkgInfo.applicationInfo
            ?: return jsonError(Response.Status.NOT_FOUND, "Application info unavailable")

        // Strictly allow user-installed apps only
        if ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0) {
            emitLog(method, "/download?pkg=$pkgName", 403, "Blocked system app ($remoteIp)")
            return jsonError(Response.Status.FORBIDDEN, "Only user-installed apps can be shared")
        }

        val sourcePath = appInfo.sourceDir?.takeIf { File(it).exists() }
            ?: appInfo.publicSourceDir?.takeIf { File(it).exists() }
        if (sourcePath.isNullOrBlank()) {
            emitLog(method, "/download?pkg=$pkgName", 404, "APK source missing ($remoteIp)")
            return jsonError(Response.Status.NOT_FOUND, "APK file is not accessible")
        }

        val apkFile = File(sourcePath)
        if (!apkFile.isFile || !apkFile.canRead() || !apkFile.name.lowercase(Locale.ROOT).endsWith(".apk")) {
            emitLog(method, "/download?pkg=$pkgName", 403, "Unreadable APK ($remoteIp)")
            return jsonError(Response.Status.FORBIDDEN, "APK file cannot be streamed")
        }

        val label = try {
            pm.getApplicationLabel(appInfo).toString().ifBlank { pkgName }
        } catch (_: Exception) {
            pkgName
        }
        val safeBase = ApkUtils.sanitizeFileName(label)
        val safeVer = ApkUtils.sanitizeFileName(pkgInfo.versionName ?: "1.0")
        val downloadName = "${safeBase}_${safeVer}.apk"

        val inputStream = try {
            FileInputStream(apkFile)
        } catch (_: Exception) {
            emitLog(method, "/download?pkg=$pkgName", 500, "Failed opening stream ($remoteIp)")
            return jsonError(Response.Status.INTERNAL_ERROR, "Unable to open APK file")
        }

        val response = newFixedLengthResponse(
            Response.Status.OK,
            "application/vnd.android.package-archive",
            inputStream,
            apkFile.length()
        )
        response.addHeader("Content-Disposition", "attachment; filename=\"$downloadName\"")
        response.addHeader("X-App-Package", pkgName)
        response.addHeader("Cache-Control", "no-store")
        emitLog(
            method,
            "/download?pkg=$pkgName",
            200,
            "Streaming $downloadName (${ApkUtils.formatEntrySize(apkFile.length())}) to $remoteIp"
        )
        return response
    }

    private fun jsonError(status: Response.IStatus, message: String): Response {
        val body = JSONObject().put("error", message).toString()
        return newFixedLengthResponse(status, "application/json; charset=utf-8", body)
    }

    private fun emitLog(method: String, endpoint: String, statusCode: Int, detail: String) {
        onRequestEvent(
            WifiShareLogEntry(
                timestamp = WifiShareUtils.nowTimestamp(),
                method = method,
                endpoint = endpoint,
                statusCode = statusCode,
                detail = detail
            )
        )
    }

    companion object {
        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

        fun queryUserApps(context: Context): List<SharedAppItem> {
            val pm = context.packageManager
            val packages: List<PackageInfo> = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledPackages(0)
                }
            } catch (_: Exception) {
                emptyList()
            }

            return packages.mapNotNull { pkgInfo ->
                val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
                if ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0) return@mapNotNull null

                val sourcePath = appInfo.sourceDir?.takeIf { File(it).exists() }
                    ?: appInfo.publicSourceDir?.takeIf { File(it).exists() }
                    ?: return@mapNotNull null
                val baseFile = File(sourcePath)
                if (!baseFile.canRead()) return@mapNotNull null

                val label = try {
                    pm.getApplicationLabel(appInfo).toString().ifBlank { pkgInfo.packageName }
                } catch (_: Exception) {
                    pkgInfo.packageName
                }
                val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pkgInfo.versionCode.toLong()
                }

                SharedAppItem(
                    appName = label,
                    packageName = pkgInfo.packageName,
                    versionName = pkgInfo.versionName ?: "1.0",
                    versionCode = versionCode,
                    sizeBytes = baseFile.length()
                )
            }.sortedBy { it.appName.lowercase(Locale.getDefault()) }
        }

        fun startOnAvailablePort(
            context: Context,
            onRequestEvent: (WifiShareLogEntry) -> Unit
        ): Result<LocalWifiShareServer> = runCatching {
            var lastError: Exception? = null
            for (port in WifiShareUtils.FALLBACK_PORTS) {
                val server = LocalWifiShareServer(context.applicationContext, port, onRequestEvent)
                try {
                    server.refreshUserAppCache()
                    server.start(SOCKET_READ_TIMEOUT, false)
                    return@runCatching server
                } catch (e: Exception) {
                    lastError = e
                    runCatching { server.stop() }
                }
            }
            throw (lastError ?: IllegalStateException("Unable to bind local HTTP port"))
        }
    }
}
