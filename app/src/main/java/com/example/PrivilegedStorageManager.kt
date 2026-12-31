package com.example

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File
import java.util.Locale

enum class StorageAccessMode {
    SHIZUKU,
    ROOT,
    STANDARD
}

data class StorageFileEntry(
    val name: String,
    val fullPath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val modifiedText: String = "",
    val permissions: String = "",
    val isParentItem: Boolean = false
)

/**
 * Unified privileged file manager backend:
 * 1. Shizuku (dev.rikka.shizuku:api UserService -> UID 2000 access without root)
 * 2. Root (topjohnwu/libsu Shell -> full system access)
 * 3. Standard (fallback java.io.File access for readable directories)
 */
object PrivilegedStorageManager {

    const val SHIZUKU_PERMISSION_REQUEST_CODE = 2049

    @Volatile
    private var shizukuService: IShellService? = null

    @Volatile
    private var isBound: Boolean = false

    private var onServiceStateChanged: ((Boolean) -> Unit)? = null

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, ShizukuShellService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("shizuku_fs")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                shizukuService = IShellService.Stub.asInterface(binder)
                isBound = true
                onServiceStateChanged?.invoke(true)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shizukuService = null
            isBound = false
            onServiceStateChanged?.invoke(false)
        }
    }

    fun isShizukuRunning(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun hasShizukuPermission(): Boolean {
        return try {
            if (!isShizukuRunning()) return false
            if (Shizuku.isPreV11()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun isShizukuServiceReady(): Boolean {
        val svc = shizukuService ?: return false
        return try {
            svc.asBinder().pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun requestShizukuPermission() {
        try {
            if (isShizukuRunning() && !Shizuku.isPreV11() && !hasShizukuPermission()) {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            }
        } catch (_: Throwable) {
            // Shizuku not installed or binder dead
        }
    }

    fun bindShizukuService(callback: (Boolean) -> Unit) {
        onServiceStateChanged = callback
        if (isShizukuServiceReady()) {
            callback(true)
            return
        }
        try {
            if (isShizukuRunning() && hasShizukuPermission()) {
                Shizuku.bindUserService(userServiceArgs, serviceConnection)
            } else {
                callback(false)
            }
        } catch (_: Throwable) {
            callback(false)
        }
    }

    fun unbindShizukuService() {
        onServiceStateChanged = null
        try {
            if (isBound) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
                isBound = false
                shizukuService = null
            }
        } catch (_: Throwable) {
            isBound = false
            shizukuService = null
        }
    }

    suspend fun checkRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            Shell.getShell().isRoot
        } catch (_: Throwable) {
            false
        }
    }

    fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    internal fun execShizukuRaw(command: String): Result<String> {
        val svc = shizukuService
            ?: return Result.failure(IllegalStateException("Shizuku service is not connected."))
        return runCatching {
            svc.execCommand(command).orEmpty()
        }
    }

    private suspend fun execPrivileged(
        mode: StorageAccessMode,
        command: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            when (mode) {
                StorageAccessMode.SHIZUKU -> {
                    val svc = shizukuService
                        ?: error("Shizuku service is not connected. Grant Shizuku permission first.")
                    val out = svc.execCommand(command)
                    if (out.startsWith("__ERR__:")) error(out.removePrefix("__ERR__:"))
                    out
                }
                StorageAccessMode.ROOT -> {
                    val shell = Shell.getShell()
                    if (!shell.isRoot) error("Root access not granted by su manager.")
                    val res = Shell.cmd(command).exec()
                    val combined = (res.out + res.err).joinToString("\n")
                    if (!res.isSuccess && combined.isBlank()) {
                        error("Root command failed (code ${res.code})")
                    }
                    combined
                }
                StorageAccessMode.STANDARD -> {
                    error("Shell execution requires Shizuku or Root mode.")
                }
            }
        }
    }

    suspend fun listDirectory(
        mode: StorageAccessMode,
        path: String
    ): Result<List<StorageFileEntry>> = withContext(Dispatchers.IO) {
        val cleanPath = path.ifBlank { "/" }
        if (mode == StorageAccessMode.STANDARD) {
            return@withContext runCatching {
                val dir = File(cleanPath)
                if (!dir.exists()) error("Directory does not exist: $cleanPath")
                val children = dir.listFiles()
                    ?: error("Access denied. Enable Shizuku or Root for restricted folders.")
                children.map { f ->
                    StorageFileEntry(
                        name = f.name,
                        fullPath = f.absolutePath,
                        isDirectory = f.isDirectory,
                        sizeBytes = if (f.isDirectory) 0L else f.length(),
                        modifiedText = ApkUtils.formatDate(f.lastModified()),
                        permissions = buildString {
                            append(if (f.isDirectory) 'd' else '-')
                            append(if (f.canRead()) 'r' else '-')
                            append(if (f.canWrite()) 'w' else '-')
                            append(if (f.canExecute()) 'x' else '-')
                        }
                    )
                }.sortedWith(
                    compareByDescending<StorageFileEntry> { it.isDirectory }
                        .thenBy { it.name.lowercase(Locale.ROOT) }
                )
            }
        }

        // Privileged ls -la parsing (works reliably on Android toybox ls)
        val cmd = "ls -la ${shellQuote(cleanPath)} 2>&1"
        execPrivileged(mode, cmd).mapCatching { output ->
            if (output.startsWith("__EXIT__:")) {
                error("Cannot read $cleanPath (${output.trim()})")
            }
            val lines = output.lineSequence()
                .map { it.trimEnd() }
                .filter { it.isNotBlank() && !it.startsWith("total ") }
                .toList()

            if (lines.size == 1 && (lines[0].contains("Permission denied", true) || lines[0].contains("No such file", true))) {
                error(lines[0])
            }

            val parsed = mutableListOf<StorageFileEntry>()
            val regex = Regex(
                """^([dlcbps-][rwxstST-]{9})\s+\d+\s+\S+\s+\S+\s+(\d+)?\s*(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}|[A-Za-z]{3}\s+\d+\s+[\d:]+)\s+(.+)$"""
            )
            val fallbackRegex = Regex(
                """^([dlcbps-][rwxstST-]{9})\s+\d+\s+\S+\s+\S+\s+.*?(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2})\s+(.+)$"""
            )

            for (line in lines) {
                val match = regex.matchEntire(line)
                if (match != null) {
                    val perms = match.groupValues[1]
                    val sizeVal = match.groupValues[2].toLongOrNull() ?: 0L
                    val dateStr = match.groupValues[3]
                    val rawName = match.groupValues[4].substringBefore(" -> ").trim()
                    if (rawName == "." || rawName == ".." || rawName.isEmpty()) continue
                    val isDir = perms.startsWith('d') || perms.startsWith('l')
                    val childPath = if (cleanPath == "/") "/$rawName" else "${cleanPath.trimEnd('/')}/$rawName"
                    parsed.add(
                        StorageFileEntry(
                            name = rawName,
                            fullPath = childPath,
                            isDirectory = isDir,
                            sizeBytes = if (isDir) 0L else sizeVal,
                            modifiedText = dateStr,
                            permissions = perms
                        )
                    )
                    continue
                }
                val fb = fallbackRegex.matchEntire(line)
                if (fb != null) {
                    val perms = fb.groupValues[1]
                    val dateStr = fb.groupValues[2]
                    val rawName = fb.groupValues[3].substringBefore(" -> ").trim()
                    if (rawName == "." || rawName == ".." || rawName.isEmpty()) continue
                    val isDir = perms.startsWith('d') || perms.startsWith('l')
                    val childPath = if (cleanPath == "/") "/$rawName" else "${cleanPath.trimEnd('/')}/$rawName"
                    parsed.add(
                        StorageFileEntry(
                            name = rawName,
                            fullPath = childPath,
                            isDirectory = isDir,
                            sizeBytes = 0L,
                            modifiedText = dateStr,
                            permissions = perms
                        )
                    )
                }
            }

            if (parsed.isEmpty() && lines.any { it.contains("Permission denied", true) }) {
                error(lines.first { it.contains("Permission denied", true) })
            }

            parsed.sortedWith(
                compareByDescending<StorageFileEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
        }
    }

    suspend fun createDirectory(
        mode: StorageAccessMode,
        parentPath: String,
        folderName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val target = "${parentPath.trimEnd('/')}/$folderName"
        if (mode == StorageAccessMode.STANDARD) {
            runCatching {
                val f = File(target)
                if (!f.mkdirs() && !f.exists()) error("Could not create folder.")
                target
            }
        } else {
            execPrivileged(mode, "mkdir -p ${shellQuote(target)}").map { target }
        }
    }

    suspend fun copyOrMove(
        mode: StorageAccessMode,
        srcPath: String,
        destDir: String,
        isMove: Boolean
    ): Result<String> = withContext(Dispatchers.IO) {
        val name = srcPath.trimEnd('/').substringAfterLast('/')
        val destPath = "${destDir.trimEnd('/')}/$name"
        if (mode == StorageAccessMode.STANDARD) {
            runCatching {
                val src = File(srcPath)
                val dst = File(destPath)
                if (isMove) {
                    if (!src.renameTo(dst)) {
                        src.copyRecursively(dst, overwrite = true)
                        src.deleteRecursively()
                    }
                } else {
                    if (src.isDirectory) src.copyRecursively(dst, overwrite = true)
                    else src.copyTo(dst, overwrite = true)
                }
                destPath
            }
        } else {
            val cmd = if (isMove) {
                "mv ${shellQuote(srcPath)} ${shellQuote(destPath)}"
            } else {
                "cp -rf ${shellQuote(srcPath)} ${shellQuote(destPath)}"
            }
            execPrivileged(mode, cmd).map { destPath }
        }
    }

    suspend fun renameEntry(
        mode: StorageAccessMode,
        srcPath: String,
        newName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val parent = srcPath.trimEnd('/').substringBeforeLast('/').ifBlank { "/" }
        val dstPath = "${parent.trimEnd('/')}/$newName"
        if (mode == StorageAccessMode.STANDARD) {
            runCatching {
                if (!File(srcPath).renameTo(File(dstPath))) error("Rename failed.")
                dstPath
            }
        } else {
            execPrivileged(mode, "mv ${shellQuote(srcPath)} ${shellQuote(dstPath)}").map { dstPath }
        }
    }

    suspend fun deleteEntry(
        mode: StorageAccessMode,
        path: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (mode == StorageAccessMode.STANDARD) {
            runCatching {
                val ok = File(path).deleteRecursively()
                if (!ok) error("Failed to delete $path")
            }
        } else {
            execPrivileged(mode, "rm -rf ${shellQuote(path)}").map { }
        }
    }

    /**
     * Copies any privileged file (e.g., /data/app/.../base.apk or /Android/data/.../config.json)
     * into app cache so it can be inspected in ApkViewerActivity or CodeEditorActivity.
     */
    suspend fun copyToCache(
        context: Context,
        mode: StorageAccessMode,
        srcPath: String
    ): Result<File> = withContext(Dispatchers.IO) {
        val cacheDir = File(context.cacheDir, "sys_fs_tmp").apply { mkdirs() }
        val safeName = srcPath.substringAfterLast('/').ifBlank { "file" }
        val destFile = File(cacheDir, "${System.nanoTime()}_$safeName")

        if (mode == StorageAccessMode.STANDARD) {
            runCatching {
                File(srcPath).copyTo(destFile, overwrite = true)
                destFile
            }
        } else {
            val cmd = "cp -f ${shellQuote(srcPath)} ${shellQuote(destFile.absolutePath)} && chmod 644 ${shellQuote(destFile.absolutePath)}"
            execPrivileged(mode, cmd).mapCatching {
                if (!destFile.exists() || destFile.length() == 0L) {
                    // Try cat pipe fallback for restricted SELinux copy scenarios
                    val catRes = execPrivileged(mode, "cat ${shellQuote(srcPath)} > ${shellQuote(destFile.absolutePath)}")
                    catRes.getOrThrow()
                }
                if (!destFile.exists()) error("Could not stage file into cache.")
                destFile
            }
        }
    }

    suspend fun exportToPublicDownloads(
        context: Context,
        mode: StorageAccessMode,
        srcPath: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val targetDir = ApkUtils.getPublicExtractorDir(context)
        targetDir.mkdirs()
        copyOrMove(mode, srcPath, targetDir.absolutePath, isMove = false)
    }

    fun getParentPath(path: String): String {
        val clean = path.trimEnd('/')
        if (clean.isEmpty() || clean == "/") return "/"
        val idx = clean.lastIndexOf('/')
        return if (idx <= 0) "/" else clean.substring(0, idx)
    }
}
