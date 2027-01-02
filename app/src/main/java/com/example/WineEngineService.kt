package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class WineEnginePhase {
    IDLE,
    PREPARING,
    RUNNING_NATIVE,
    BRIDGE_ONLY_STANDBY,
    STOPPING,
    ERROR
}

data class WineEngineState(
    val phase: WineEnginePhase = WineEnginePhase.IDLE,
    val activeGameName: String = "",
    val translator: String = "",
    val graphicsStack: String = "",
    val resolution: String = "",
    val statusDetail: String = "Engine idle",
    val rootfsPresent: Boolean = false,
    val logs: List<String> = emptyList()
)

/**
 * Foreground Service managing the PRoot + Box86/Box64 + Wine + DXVK process lifecycle.
 *
 * Automatically initializes runtime directories (wine_rootfs, prefix, dxvk_cache, x11_runtime),
 * writes the auto-generated environment profile & shell launcher script, invokes ProcessBuilder
 * when native runtime binaries are installed, and cleanly terminates the entire child process
 * tree on stop/exit to free RAM.
 */
class WineEngineService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runnerJob: Job? = null

    @Volatile
    private var activeProcess: Process? = null

    private val logBuffer = ArrayDeque<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEngine()
                return START_NOT_STICKY
            }

            ACTION_LAUNCH -> {
                val exePath = intent.getStringExtra(EXTRA_EXE_PATH).orEmpty()
                val gameName = intent.getStringExtra(EXTRA_GAME_NAME).orEmpty().ifBlank { "PC Game" }
                val translator = intent.getStringExtra(EXTRA_TRANSLATOR).orEmpty().ifBlank { "box64" }
                val graphicsStack = intent.getStringExtra(EXTRA_GRAPHICS_STACK).orEmpty()
                val resolution = intent.getStringExtra(EXTRA_RESOLUTION).orEmpty().ifBlank { "1280x720" }
                val envKeys = intent.getStringArrayListExtra(EXTRA_ENV_KEYS).orEmpty()
                val envVals = intent.getStringArrayListExtra(EXTRA_ENV_VALUES).orEmpty()
                val extraArgs = intent.getStringArrayListExtra(EXTRA_GAME_ARGS).orEmpty()

                val envMap = LinkedHashMap<String, String>()
                for (i in envKeys.indices) {
                    if (i < envVals.size) {
                        envMap[envKeys[i]] = envVals[i]
                    }
                }

                startAsForeground(gameName, "$translator · $resolution")
                launchSession(exePath, gameName, translator, graphicsStack, resolution, envMap, extraArgs)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        terminateChildProcesses()
        scope.cancel()
        super.onDestroy()
    }

    private fun startAsForeground(gameName: String, subtitle: String) {
        val notification = buildNotification(gameName, subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun launchSession(
        exePath: String,
        gameName: String,
        translator: String,
        graphicsStack: String,
        resolution: String,
        envMap: LinkedHashMap<String, String>,
        extraArgs: List<String>
    ) {
        terminateChildProcesses()
        runnerJob?.cancel()
        logBuffer.clear()

        updateState(
            WineEngineState(
                phase = WineEnginePhase.PREPARING,
                activeGameName = gameName,
                translator = translator,
                graphicsStack = graphicsStack,
                resolution = resolution,
                statusDetail = "Initializing runtime directories & DXVK cache…"
            )
        )

        runnerJob = scope.launch {
            try {
                val dirs = ensureRuntimeDirectories(applicationContext)
                appendLog("Runtime directories verified:")
                appendLog("  rootfs     : ${dirs.rootfsDir.absolutePath}")
                appendLog("  prefix     : ${dirs.prefixDir.absolutePath}")
                appendLog("  dxvk_cache : ${dirs.dxvkCacheDir.absolutePath}")
                appendLog("  x11_socket : ${dirs.x11RuntimeDir.absolutePath}")

                val dxvkConf = DxvkConfigGenerator.getDxvkConfigFile(applicationContext)
                val box64Env = DxvkConfigGenerator.getBox64EnvFile(applicationContext)
                val mesaCache = DxvkConfigGenerator.getMesaShaderCacheDir(applicationContext)

                val finalEnv = LinkedHashMap<String, String>(envMap).apply {
                    putIfAbsent("WINEPREFIX", dirs.prefixDir.absolutePath)
                    putIfAbsent("DXVK_CONFIG_FILE", dxvkConf.absolutePath)
                    putIfAbsent("DXVK_STATE_CACHE_PATH", dirs.dxvkCacheDir.absolutePath)
                    putIfAbsent("MESA_SHADER_CACHE_DIR", mesaCache.absolutePath)
                    putIfAbsent("MESA_GLSL_CACHE_DIR", mesaCache.absolutePath)
                    putIfAbsent("MESA_VK_WSI_PRESENT_MODE", VulkanPresentMode.MAILBOX.mesaValue)
                    putIfAbsent("XDG_RUNTIME_DIR", dirs.x11RuntimeDir.absolutePath)
                    putIfAbsent("PROOT_TMP_DIR", dirs.prootTmpDir.absolutePath)
                    putIfAbsent("DISPLAY", ":0")
                    putIfAbsent("APK_EXTRA_XINPUT_HOST", XInputBridgeManager.DEFAULT_HOST)
                    putIfAbsent("APK_EXTRA_XINPUT_PORT", XInputBridgeManager.INPUT_UDP_PORT.toString())
                    putIfAbsent("APK_EXTRA_RUMBLE_PORT", XInputBridgeManager.RUMBLE_UDP_PORT.toString())
                }

                // Persist generated launcher config & runnable shell script
                val envFile = File(dirs.runtimeDir, "launch_profile.env")
                val scriptFile = File(dirs.runtimeDir, "run_game.sh")
                writeLaunchArtifacts(envFile, scriptFile, translator, exePath, extraArgs, finalEnv)
                appendLog("Saved launch profile -> ${envFile.name} & ${scriptFile.name}")
                appendLog("Configs: ${dxvkConf.name} (exists=${dxvkConf.exists()}) · ${box64Env.name} (exists=${box64Env.exists()})")
                appendLog("Graphics stack: $graphicsStack · Resolution: $resolution · WSI=${finalEnv["MESA_VK_WSI_PRESENT_MODE"]}")
                appendLog("DXVK_ASYNC=${finalEnv["DXVK_ASYNC"] ?: "1"} · DXVK_STATE_CACHE=${finalEnv["DXVK_STATE_CACHE"] ?: "1"} · MESA_CACHE=${finalEnv["MESA_SHADER_CACHE_MAX_SIZE"] ?: "512M"}")
                appendLog("XInput UDP Bridge: ${finalEnv["APK_EXTRA_XINPUT_HOST"]}:${finalEnv["APK_EXTRA_XINPUT_PORT"]} (rumble :${finalEnv["APK_EXTRA_RUMBLE_PORT"]})")

                val prootBin = findExecutableBinary(dirs.rootfsDir, "proot")
                val translatorBin = findExecutableBinary(dirs.rootfsDir, translator)
                val wineBin = findExecutableBinary(dirs.rootfsDir, "wine")

                val allBinariesReady = prootBin != null && translatorBin != null && wineBin != null
                if (!allBinariesReady) {
                    val missing = mutableListOf<String>()
                    if (prootBin == null) missing.add("proot")
                    if (translatorBin == null) missing.add(translator)
                    if (wineBin == null) missing.add("wine")

                    appendLog("Runtime rootfs check: missing [${missing.joinToString(", ")}]")
                    appendLog("Place ARM64 Linux binaries inside: ${File(dirs.rootfsDir, "usr/bin").absolutePath}")
                    appendLog("XInput UDP Bridge & Virtual Gamepad remain LIVE for controller testing.")

                    updateState(
                        _engineState.value.copy(
                            phase = WineEnginePhase.BRIDGE_ONLY_STANDBY,
                            rootfsPresent = false,
                            statusDetail = "Rootfs not installed (${missing.joinToString(", ")}) · XInput Bridge live",
                            logs = logBuffer.toList()
                        )
                    )
                    updateNotification(gameName, "Bridge active · awaiting rootfs")
                    return@launch
                }

                if (exePath.isBlank() || !File(exePath).exists()) {
                    appendLog("ERROR: Target executable is unavailable at: $exePath")
                    updateState(
                        _engineState.value.copy(
                            phase = WineEnginePhase.ERROR,
                            rootfsPresent = true,
                            statusDetail = "Executable file missing",
                            logs = logBuffer.toList()
                        )
                    )
                    return@launch
                }

                val command = buildProotCommand(
                    dirs = dirs,
                    prootBin = prootBin!!,
                    translatorBin = translatorBin!!,
                    wineBin = wineBin!!,
                    exePath = exePath,
                    extraArgs = extraArgs
                )
                appendLog("Exec: ${command.joinToString(" ")}")

                val pb = ProcessBuilder(command).apply {
                    directory(File(exePath).parentFile ?: dirs.gamesDir)
                    redirectErrorStream(true)
                    environment().putAll(finalEnv)
                }

                val process = pb.start()
                activeProcess = process

                updateState(
                    _engineState.value.copy(
                        phase = WineEnginePhase.RUNNING_NATIVE,
                        rootfsPresent = true,
                        statusDetail = "Running $gameName via $translator",
                        logs = logBuffer.toList()
                    )
                )
                updateNotification(gameName, "Running · $translator · $resolution")

                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val content = line.orEmpty()
                        if (content.isNotBlank()) {
                            appendLog(content)
                        }
                    }
                }

                val exitCode = process.waitFor()
                activeProcess = null
                appendLog("Game process exited with code $exitCode")
                stopEngineInternal("Exited (code $exitCode)")
            } catch (e: Exception) {
                activeProcess = null
                val msg = e.message ?: "Unknown engine error"
                appendLog("ERROR: $msg")
                updateState(
                    _engineState.value.copy(
                        phase = WineEnginePhase.ERROR,
                        statusDetail = msg,
                        logs = logBuffer.toList()
                    )
                )
            }
        }
    }

    private fun buildProotCommand(
        dirs: RuntimeDirs,
        prootBin: File,
        translatorBin: File,
        wineBin: File,
        exePath: String,
        extraArgs: List<String>
    ): List<String> {
        val gameDir = File(exePath).parentFile?.absolutePath ?: dirs.gamesDir.absolutePath
        return buildList {
            add(prootBin.absolutePath)
            add("--kill-on-exit")
            add("-0")
            add("-r")
            add(dirs.rootfsDir.absolutePath)
            add("-b")
            add("/dev")
            add("-b")
            add("/proc")
            add("-b")
            add("/sys")
            add("-b")
            add("${dirs.prefixDir.absolutePath}:/root/.wine")
            add("-b")
            add("${dirs.dxvkCacheDir.absolutePath}:/root/.cache/dxvk")
            add("-b")
            add("${dirs.x11RuntimeDir.absolutePath}:/tmp/.X11-unix")
            add("-b")
            add("$gameDir:/mnt/game")
            add("-w")
            add("/mnt/game")
            add(translatorBin.absolutePath)
            add(wineBin.absolutePath)
            add("/mnt/game/${File(exePath).name}")
            addAll(extraArgs)
        }
    }

    private fun findExecutableBinary(rootfsDir: File, binaryName: String): File? {
        val candidates = listOf(
            File(rootfsDir, "usr/bin/$binaryName"),
            File(rootfsDir, "usr/local/bin/$binaryName"),
            File(rootfsDir, "bin/$binaryName"),
            File(applicationInfo.nativeLibraryDir, "lib${binaryName}.so"),
            File("/system/bin/$binaryName")
        )
        return candidates.firstOrNull { it.exists() && it.isFile && it.canExecute() }
    }

    private fun writeLaunchArtifacts(
        envFile: File,
        scriptFile: File,
        translator: String,
        exePath: String,
        extraArgs: List<String>,
        envMap: LinkedHashMap<String, String>
    ) {
        val envText = buildString {
            appendLine("# Auto-generated by APK Extra WineEngineService")
            for ((k, v) in envMap) {
                appendLine("$k=$v")
            }
        }
        envFile.writeText(envText)

        val scriptText = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("set -e")
            for ((k, v) in envMap) {
                val escaped = v.replace("'", "'\\''")
                appendLine("export $k='$escaped'")
            }
            val safeExe = exePath.replace("'", "'\\''")
            val argsStr = extraArgs.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
            appendLine("exec $translator wine '$safeExe' $argsStr")
        }
        scriptFile.writeText(scriptText)
        scriptFile.setExecutable(true, true)
    }

    private fun stopEngine() {
        updateState(
            _engineState.value.copy(
                phase = WineEnginePhase.STOPPING,
                statusDetail = "Terminating child processes & freeing RAM…"
            )
        )
        appendLog("Stopping WineEngineService & cleaning up processes…")
        stopEngineInternal("Stopped cleanly")
    }

    private fun stopEngineInternal(detail: String) {
        terminateChildProcesses()
        runnerJob?.cancel()
        runnerJob = null

        val runtimeDir = File(cacheDir, "x11_runtime")
        runtimeDir.listFiles()?.forEach { runCatching { it.delete() } }

        updateState(
            _engineState.value.copy(
                phase = WineEnginePhase.IDLE,
                statusDetail = detail,
                logs = logBuffer.toList()
            )
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun terminateChildProcesses() {
        val proc = activeProcess
        activeProcess = null
        if (proc != null) {
            runCatching {
                proc.destroy()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (!proc.waitFor(450, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                    }
                } else {
                    proc.destroy()
                }
            }
        }
        // Best-effort cleanup of stale wine/box binaries scoped inside our app runtime
        runCatching {
            val killer = ProcessBuilder("sh", "-c", "pkill -f wine_rootfs 2>/dev/null || true").start()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                killer.waitFor(250, TimeUnit.MILLISECONDS)
            }
            killer.destroy()
        }
    }

    private fun appendLog(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        synchronized(logBuffer) {
            logBuffer.addLast("[$stamp] $line")
            while (logBuffer.size > MAX_LOG_LINES) {
                logBuffer.removeFirst()
            }
            _engineState.value = _engineState.value.copy(logs = logBuffer.toList())
        }
    }

    private fun updateState(state: WineEngineState) {
        _engineState.value = state
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.game_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.game_notif_channel_desc)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(gameName: String, subtitle: String): Notification {
        val openIntent = Intent(this, GameLauncherActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, WineEngineService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_gamepad)
            .setContentTitle(gameName)
            .setContentText(subtitle)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(R.drawable.ic_close, getString(R.string.game_stop_btn), stopPi)
            .build()
    }

    private fun updateNotification(gameName: String, subtitle: String) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        mgr.notify(NOTIFICATION_ID, buildNotification(gameName, subtitle))
    }

    data class RuntimeDirs(
        val rootfsDir: File,
        val runtimeDir: File,
        val prefixDir: File,
        val dxvkCacheDir: File,
        val prootTmpDir: File,
        val x11RuntimeDir: File,
        val gamesDir: File
    )

    companion object {
        const val CHANNEL_ID = "wine_engine_channel"
        const val NOTIFICATION_ID = 4401

        const val ACTION_LAUNCH = "com.example.action.WINE_LAUNCH"
        const val ACTION_STOP = "com.example.action.WINE_STOP"

        const val EXTRA_EXE_PATH = "extra_exe_path"
        const val EXTRA_GAME_NAME = "extra_game_name"
        const val EXTRA_TRANSLATOR = "extra_translator"
        const val EXTRA_GRAPHICS_STACK = "extra_graphics_stack"
        const val EXTRA_RESOLUTION = "extra_resolution"
        const val EXTRA_ENV_KEYS = "extra_env_keys"
        const val EXTRA_ENV_VALUES = "extra_env_values"
        const val EXTRA_GAME_ARGS = "extra_game_args"

        private const val MAX_LOG_LINES = 140

        private val _engineState = MutableStateFlow(WineEngineState())
        val engineState: StateFlow<WineEngineState> = _engineState.asStateFlow()

        fun ensureRuntimeDirectories(context: Context): RuntimeDirs {
            val rootfs = File(context.filesDir, "wine_rootfs").apply {
                mkdirs()
                File(this, "usr/bin").mkdirs()
                File(this, "usr/lib").mkdirs()
                File(this, "tmp").mkdirs()
            }
            val runtime = File(context.filesDir, "wine_runtime").apply { mkdirs() }
            val prefix = File(runtime, "prefix").apply { mkdirs() }
            val dxvkCache = File(runtime, "dxvk_cache").apply { mkdirs() }
            val prootTmp = File(context.cacheDir, "proot_tmp").apply { mkdirs() }
            val x11Runtime = File(context.cacheDir, "x11_runtime").apply { mkdirs() }
            val games = File(context.filesDir, "games").apply { mkdirs() }

            return RuntimeDirs(
                rootfsDir = rootfs,
                runtimeDir = runtime,
                prefixDir = prefix,
                dxvkCacheDir = dxvkCache,
                prootTmpDir = prootTmp,
                x11RuntimeDir = x11Runtime,
                gamesDir = games
            )
        }

        fun hasInstalledRootfs(context: Context): Boolean {
            val rootfs = File(context.filesDir, "wine_rootfs")
            val proot = File(rootfs, "usr/bin/proot")
            val wine = File(rootfs, "usr/bin/wine")
            val box64 = File(rootfs, "usr/bin/box64")
            return proot.canExecute() && wine.canExecute() && box64.canExecute()
        }

        fun buildLaunchIntent(context: Context, preset: GameLaunchPreset, localExePath: String): Intent {
            return Intent(context, WineEngineService::class.java).apply {
                action = ACTION_LAUNCH
                putExtra(EXTRA_EXE_PATH, localExePath)
                putExtra(EXTRA_GAME_NAME, preset.peScan.fileName.removeSuffix(".exe"))
                putExtra(EXTRA_TRANSLATOR, preset.translatorBinary)
                putExtra(EXTRA_GRAPHICS_STACK, preset.graphicsStack)
                putExtra(EXTRA_RESOLUTION, preset.resolution)
                putStringArrayListExtra(EXTRA_ENV_KEYS, ArrayList(preset.envVars.keys))
                putStringArrayListExtra(EXTRA_ENV_VALUES, ArrayList(preset.envVars.values))
                putStringArrayListExtra(EXTRA_GAME_ARGS, ArrayList(preset.extraArgs))
            }
        }
    }
}
