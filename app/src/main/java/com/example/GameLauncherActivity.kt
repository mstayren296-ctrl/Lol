package com.example

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityGameLauncherBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * PC Offline Horror Game Launcher & XInput Joystick Bridge screen.
 *
 * Lets the user pick a Windows .exe via the zero-permission Storage Access Framework,
 * parses PE headers & device GPU/RAM to auto-generate Wine + Box86/Box64 + DXVK settings,
 * launches WineEngineService, and bridges Bluetooth/OTG or on-screen Virtual Gamepad
 * input over local UDP 127.0.0.1:7949.
 */
class GameLauncherActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityGameLauncherBinding
    private lateinit var controllerBridge: XInputControllerBridge

    private var hardwareProfile: DeviceHardwareProfile? = null
    private var selectedPeScan: PeScanResult? = null
    private var activePreset: GameLaunchPreset? = null
    private var activeOptProfile: OptimizationProfile? = null
    private var stagedExeFile: File? = null
    private var isSurfaceMode = false
    private var manualVirtualPadEnabled = true
    private var selectedPerfMode = PerformanceMode.AUTO
    private var selectedPresentMode = VulkanPresentMode.MAILBOX
    private var fpsHudEnabled = true

    private val exePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onExeSelected(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityGameLauncherBinding.inflate(layoutInflater)
        setContentView(binding.root)

        controllerBridge = XInputControllerBridge(
            context = this,
            onConnectionChanged = { isHardwareConnected, names ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        updateControllerUi(isHardwareConnected, names)
                    }
                }
            }
        )

        applyWindowInsets()
        setupToolbarAndBack()
        setupActions()
        binding.x11SurfaceView.holder.addCallback(this)
        binding.virtualGamepadOverlay.onStateChanged = { state ->
            controllerBridge.sendVirtualState(state)
        }
        binding.virtualGamepadOverlay.onLookDelta = { dx, dy, keyFlags ->
            controllerBridge.sendTouchLookEvent(dx, dy, keyFlags)
        }

        probeDeviceHardware()
        observeFlows()
    }

    override fun onStart() {
        super.onStart()
        controllerBridge.start()
    }

    override fun onStop() {
        controllerBridge.stop()
        super.onStop()
    }

    override fun onDestroy() {
        controllerBridge.release()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (controllerBridge.handleKeyDown(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (controllerBridge.handleKeyUp(keyCode, event)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (controllerBridge.handleGenericMotionEvent(event)) return true
        return super.onGenericMotionEvent(event)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        // X11 surface handle is ready for native Wayland/XServer framebuffer binding
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Surface dimensions updated for dynamic resolution scaling
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // Surface released cleanly
    }

    private fun applyWindowInsets() {
        val initialBottom = binding.scrollDashboard.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootGameLauncher) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.toolbar.updatePadding(top = sysBars.top)
            binding.scrollDashboard.updatePadding(bottom = initialBottom + sysBars.bottom)
            binding.layoutSurfaceControls.updatePadding(top = if (isSurfaceMode) sysBars.top / 2 else 0)
            val hudLp = binding.vulkanFpsOverlay.layoutParams as? android.widget.FrameLayout.LayoutParams
            if (hudLp != null) {
                hudLp.topMargin = (108 * resources.displayMetrics.density).toInt() + sysBars.top / 2
                hudLp.marginStart = (14 * resources.displayMetrics.density).toInt() + sysBars.left
                binding.vulkanFpsOverlay.layoutParams = hudLp
            }
            insets
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun setupToolbarAndBack() {
        binding.toolbar.setNavigationOnClickListener {
            finish()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSurfaceMode) {
                    setSurfaceMode(false)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun setupActions() {
        binding.btnPickExe.setOnClickListener {
            exePickerLauncher.launch(
                arrayOf(
                    "application/octet-stream",
                    "application/x-msdownload",
                    "application/x-dosexec",
                    "*/*"
                )
            )
        }
        binding.btnOpenSurface.setOnClickListener {
            setSurfaceMode(true)
        }
        binding.btnExitSurface.setOnClickListener {
            setSurfaceMode(false)
        }
        binding.btnLaunchGame.setOnClickListener {
            launchSelectedGame()
        }
        binding.btnStopEngine.setOnClickListener {
            stopEngine()
        }
        binding.btnSurfaceStop.setOnClickListener {
            stopEngine()
            setSurfaceMode(false)
        }
        binding.btnTestRumble.setOnClickListener {
            controllerBridge.triggerRumbleTest()
            Toast.makeText(this, getString(R.string.game_rumble_sent), Toast.LENGTH_SHORT).show()
        }
        binding.switchVirtualPad.setOnCheckedChangeListener { _, isChecked ->
            manualVirtualPadEnabled = isChecked
            applyVirtualPadVisibility()
        }
        binding.btnSurfaceTogglePad.setOnClickListener {
            manualVirtualPadEnabled = !manualVirtualPadEnabled
            binding.switchVirtualPad.isChecked = manualVirtualPadEnabled
            applyVirtualPadVisibility()
        }
        binding.togglePerfMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedPerfMode = when (checkedId) {
                R.id.btnModeUltra -> PerformanceMode.ULTRA_FPS
                R.id.btnModeLowRam -> PerformanceMode.LOW_RAM_SAFE
                else -> PerformanceMode.AUTO
            }
            refreshOptimizationProfile()
        }
        binding.switchImmediateMode.setOnCheckedChangeListener { _, isChecked ->
            selectedPresentMode = if (isChecked) {
                VulkanPresentMode.IMMEDIATE
            } else {
                VulkanPresentMode.MAILBOX
            }
            binding.vulkanFpsOverlay.setPresentMode(selectedPresentMode)
            refreshOptimizationProfile()
        }
        binding.switchFpsHud.setOnCheckedChangeListener { _, isChecked ->
            fpsHudEnabled = isChecked
            applyFpsHudVisibility()
        }
        binding.btnSurfaceToggleHud.setOnClickListener {
            fpsHudEnabled = !fpsHudEnabled
            binding.switchFpsHud.isChecked = fpsHudEnabled
            applyFpsHudVisibility()
        }
        binding.btnPurgeRam.setOnClickListener {
            runRamPurger()
        }

        // Real-time Camera Look Sensitivity slider: progress 0..45 -> 0.5f..5.0f
        val initSensProgress = ((VirtualGamepadOverlay.DEFAULT_SENSITIVITY - VirtualGamepadOverlay.MIN_SENSITIVITY) * 10f).toInt().coerceIn(0, 45)
        binding.seekSensitivity.progress = initSensProgress
        binding.tvSensLabel.text = getString(R.string.game_sens_label, VirtualGamepadOverlay.DEFAULT_SENSITIVITY)
        binding.virtualGamepadOverlay.setSensitivity(VirtualGamepadOverlay.DEFAULT_SENSITIVITY)
        binding.seekSensitivity.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                val sens = VirtualGamepadOverlay.MIN_SENSITIVITY + (progress / 10f)
                binding.virtualGamepadOverlay.setSensitivity(sens)
                binding.tvSensLabel.text = getString(R.string.game_sens_label, sens)
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
        })

        // Real-time Virtual Pad Opacity slider: progress 0..80 -> 0.2f..1.0f
        val initAlphaProgress = ((VirtualGamepadOverlay.DEFAULT_ALPHA - VirtualGamepadOverlay.MIN_ALPHA) * 100f).toInt().coerceIn(0, 80)
        binding.seekOpacity.progress = initAlphaProgress
        binding.tvOpacityLabel.text = getString(R.string.game_opacity_label, (VirtualGamepadOverlay.DEFAULT_ALPHA * 100f).toInt())
        binding.virtualGamepadOverlay.setOverlayAlpha(VirtualGamepadOverlay.DEFAULT_ALPHA)
        binding.seekOpacity.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                val alpha = VirtualGamepadOverlay.MIN_ALPHA + (progress / 100f)
                binding.virtualGamepadOverlay.setOverlayAlpha(alpha)
                binding.tvOpacityLabel.text = getString(R.string.game_opacity_label, (alpha * 100f).toInt())
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
        })
    }

    private fun probeDeviceHardware() {
        lifecycleScope.launch {
            val (hw, rootfsReady) = withContext(Dispatchers.IO) {
                WineEngineService.ensureRuntimeDirectories(this@GameLauncherActivity)
                PeHeaderScanner.detectHardware(this@GameLauncherActivity) to
                    WineEngineService.hasInstalledRootfs(this@GameLauncherActivity)
            }
            hardwareProfile = hw
            val ramGb = String.format("%.1f GB", hw.totalRamMb / 1024.0)
            binding.tvHardwarePreset.text = buildString {
                appendLine("SoC / GPU  : ${hw.socName} · ${hw.gpuFamily.label}")
                appendLine("Renderer   : ${hw.gpuRenderer}")
                appendLine("Driver     : ${hw.gpuFamily.recommendedDriver} (${hw.gpuFamily.recommendedDxBackend})")
                append("Memory     : $ramGb RAM · ${hw.cpuCores} CPU cores")
            }
            binding.tvRootfsBadge.text = if (rootfsReady) {
                getString(R.string.game_rootfs_ready)
            } else {
                getString(R.string.game_rootfs_missing)
            }
            binding.tvRootfsBadge.setTextColor(
                ContextCompat.getColor(
                    this@GameLauncherActivity,
                    if (rootfsReady) R.color.game_status_ok else R.color.game_status_warn
                )
            )
            // Rebuild preset and write dxvk.conf + box64_env for active RAM tier
            refreshOptimizationProfile()
        }
    }

    private fun refreshOptimizationProfile() {
        val hw = hardwareProfile ?: return
        lifecycleScope.launch {
            val (profile, updatedPreset) = withContext(Dispatchers.IO) {
                val scan = selectedPeScan
                if (scan != null && scan.isValidPe) {
                    val base = PeHeaderScanner.buildAutoPreset(this@GameLauncherActivity, scan, hw)
                    val (merged, opt) = DynamicPerformanceOptimizer.applyToPreset(
                        this@GameLauncherActivity,
                        base,
                        selectedPerfMode,
                        selectedPresentMode
                    )
                    opt to merged
                } else {
                    val opt = DynamicPerformanceOptimizer.buildProfile(
                        this@GameLauncherActivity,
                        selectedPerfMode,
                        selectedPresentMode,
                        hw.gpuFamily
                    )
                    DxvkConfigGenerator.writeConfigs(this@GameLauncherActivity, opt, emptyMap())
                    opt to null
                }
            }

            activeOptProfile = profile
            binding.vulkanFpsOverlay.updateProfile(profile)
            val vramLabel = if (profile.maxDeviceMemoryMb > 0) "${profile.maxDeviceMemoryMb}MB cap" else "Unlocked"
            binding.tvPerfProfileSummary.text = buildString {
                appendLine("Tier    : ${profile.effectiveTier.label} (detected: ${profile.detectedTier.label})")
                appendLine("VRAM    : $vramLabel · Viewport: ${profile.resolution} · WSI: ${profile.presentMode.mesaValue}")
                appendLine("Dynarec : BIGBLOCK=${profile.bigBlock} SAFEFLAGS=${profile.safeFlags} STRONGMEM=${profile.strongMem} FASTROUND=${profile.fastRound}")
                append("Configs : dxvk.conf + box64_env ready · Avail RAM ${profile.memory.availableRamMb}/${profile.memory.totalRamMb} MB")
            }
            if (updatedPreset != null) {
                activePreset = updatedPreset
                renderPresetDetails(updatedPreset)
            }
        }
    }

    private fun runRamPurger() {
        binding.btnPurgeRam.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                DynamicPerformanceOptimizer.purgeMemoryAndBoost(this@GameLauncherActivity)
            }
            binding.btnPurgeRam.isEnabled = true
            val boostTag = if (result.threadPriorityBoosted) " · Thread boosted" else ""
            val clearedText = ApkUtils.formatEntrySize(result.cacheBytesCleared)
            val msg = getString(
                R.string.game_purge_result,
                clearedText,
                result.beforeAvailMb,
                result.afterAvailMb,
                result.deltaRamMb,
                boostTag
            )
            binding.tvPurgeStatus.visibility = View.VISIBLE
            binding.tvPurgeStatus.text = msg
            Toast.makeText(this@GameLauncherActivity, msg, Toast.LENGTH_SHORT).show()
            refreshOptimizationProfile()
        }
    }

    private fun onExeSelected(uri: Uri) {
        binding.tvSelectedExeName.text = getString(R.string.game_scanning_exe)
        lifecycleScope.launch {
            val (scan, stagedFile, hw) = withContext(Dispatchers.IO) {
                val peScan = PeHeaderScanner.scanUri(this@GameLauncherActivity, uri)
                val profile = hardwareProfile ?: PeHeaderScanner.detectHardware(this@GameLauncherActivity)
                val copied = if (peScan.isValidPe) {
                    stageExeToInternalStorage(uri, peScan.fileName)
                } else {
                    null
                }
                Triple(peScan, copied, profile)
            }

            hardwareProfile = hw
            selectedPeScan = scan
            stagedExeFile = stagedFile
            binding.tvSelectedExeName.text = scan.fileName
            binding.tvSelectedExeMeta.text = "${ApkUtils.formatEntrySize(scan.fileSizeBytes)} · ${scan.note}"

            if (scan.isValidPe) {
                val basePreset = PeHeaderScanner.buildAutoPreset(this@GameLauncherActivity, scan, hw)
                val (mergedPreset, optProfile) = withContext(Dispatchers.IO) {
                    DynamicPerformanceOptimizer.applyToPreset(
                        this@GameLauncherActivity,
                        basePreset,
                        selectedPerfMode,
                        selectedPresentMode
                    )
                }
                activePreset = mergedPreset
                activeOptProfile = optProfile
                binding.vulkanFpsOverlay.updateProfile(optProfile)
                renderPresetDetails(mergedPreset)
                refreshOptimizationProfile()
            } else {
                activePreset = null
                binding.tvPeDetails.text = scan.note
                Toast.makeText(this@GameLauncherActivity, scan.note, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stageExeToInternalStorage(uri: Uri, rawName: String): File? {
        return try {
            val dirs = WineEngineService.ensureRuntimeDirectories(this)
            val safeName = ApkUtils.sanitizeFileName(rawName).let {
                if (it.lowercase().endsWith(".exe")) it else "$it.exe"
            }
            val dest = File(dirs.gamesDir, safeName)
            contentResolver.openInputStream(uri)?.use { input ->
                BufferedOutputStream(FileOutputStream(dest), 64 * 1024).use { out ->
                    input.copyTo(out, 64 * 1024)
                    out.flush()
                }
            }
            dest
        } catch (_: Exception) {
            null
        }
    }

    private fun renderPresetDetails(preset: GameLaunchPreset) {
        val pe = preset.peScan
        binding.tvPeDetails.text = buildString {
            appendLine("Arch / Bin : ${pe.architecture.label} (${pe.machineHex}) → ${preset.translatorBinary}")
            appendLine("Subsystem  : ${pe.subsystem} · Sections: ${pe.numberOfSections}")
            appendLine("Graphics   : ${preset.graphicsStack}")
            appendLine("Resolution : ${preset.resolution} · Args: ${preset.extraArgs.joinToString(" ")}")
            append("Env Flags  : DXVK_ASYNC=${preset.envVars["DXVK_ASYNC"]} · DXVK_STATE_CACHE=${preset.envVars["DXVK_STATE_CACHE"]} · XInput:${XInputBridgeManager.INPUT_UDP_PORT}")
        }
    }

    private fun launchSelectedGame() {
        val hw = hardwareProfile ?: PeHeaderScanner.detectHardware(this).also { hardwareProfile = it }
        val basePreset = activePreset ?: run {
            // Allow launching into diagnostic XInput/Surface bridge mode even before picking an .exe
            val placeholderScan = PeScanResult(
                fileName = "XInput_Bridge_Session.exe",
                filePathOrUri = "",
                fileSizeBytes = 0L,
                architecture = PeArchitecture.X64,
                machineHex = "0x8664",
                isPe32Plus = true,
                subsystem = "Diagnostic Session",
                numberOfSections = 0,
                isValidPe = false,
                note = "No .exe selected — starting runtime check & XInput bridge"
            )
            PeHeaderScanner.buildAutoPreset(this, placeholderScan, hw)
        }

        lifecycleScope.launch {
            val (finalPreset, optProfile) = withContext(Dispatchers.IO) {
                DynamicPerformanceOptimizer.applyToPreset(
                    this@GameLauncherActivity,
                    basePreset,
                    selectedPerfMode,
                    selectedPresentMode
                )
            }
            activePreset = finalPreset
            activeOptProfile = optProfile
            binding.vulkanFpsOverlay.updateProfile(optProfile)
            renderPresetDetails(finalPreset)

            val exePath = stagedExeFile?.absolutePath.orEmpty()
            val intent = WineEngineService.buildLaunchIntent(this@GameLauncherActivity, finalPreset, exePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            setSurfaceMode(true)
        }
    }

    private fun stopEngine() {
        val intent = Intent(this, WineEngineService::class.java).apply {
            action = WineEngineService.ACTION_STOP
        }
        startService(intent)
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    controllerBridge.status.collect { st ->
                        val connText = if (st.isHardwareConnected) {
                            st.connectedNames.joinToString(", ")
                        } else {
                            "No physical gamepad (Virtual Overlay active)"
                        }
                        binding.tvControllerDetails.text = buildString {
                            appendLine("Device : $connText")
                            appendLine("UDP Tx : ${st.packetsSent} pkts → ${XInputBridgeManager.DEFAULT_HOST}:${XInputBridgeManager.INPUT_UDP_PORT}")
                            appendLine("State  : ${st.lastPacketSummary}")
                            append("Rumble : ${st.lastRumbleLabel} (UDP :${XInputBridgeManager.RUMBLE_UDP_PORT})")
                        }
                        binding.tvSurfacePacketHud.text = "XInput UDP :${XInputBridgeManager.INPUT_UDP_PORT} · ${st.packetsSent} pkts · ${st.lastPacketSummary}"
                    }
                }
                launch {
                    WineEngineService.engineState.collect { st ->
                        binding.tvEnginePhase.text = st.phase.name
                        val running = st.phase != WineEnginePhase.IDLE && st.phase != WineEnginePhase.ERROR
                        binding.btnStopEngine.isEnabled = running
                        binding.tvEngineLogs.text = if (st.logs.isEmpty()) {
                            getString(R.string.game_console_idle)
                        } else {
                            st.logs.joinToString("\n")
                        }
                        binding.layoutSurfaceStatus.visibility =
                            if (st.phase == WineEnginePhase.RUNNING_NATIVE) View.GONE else View.VISIBLE
                        binding.tvSurfaceDetail.text = st.statusDetail
                    }
                }
            }
        }
    }

    private fun updateControllerUi(isHardwareConnected: Boolean, names: List<String>) {
        if (isHardwareConnected) {
            binding.tvControllerBadge.text = "BT/OTG: ${names.first()}"
            binding.tvControllerBadge.setTextColor(ContextCompat.getColor(this, R.color.game_status_ok))
        } else {
            binding.tvControllerBadge.text = getString(R.string.game_controller_virtual)
            binding.tvControllerBadge.setTextColor(ContextCompat.getColor(this, R.color.game_status_warn))
        }
        applyVirtualPadVisibility()
    }

    private fun applyVirtualPadVisibility() {
        val visible = manualVirtualPadEnabled
        binding.virtualGamepadOverlay.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun applyFpsHudVisibility() {
        val show = isSurfaceMode && fpsHudEnabled
        binding.vulkanFpsOverlay.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun setSurfaceMode(enable: Boolean) {
        isSurfaceMode = enable
        binding.layoutDashboard.visibility = if (enable) View.GONE else View.VISIBLE
        binding.layoutX11Container.visibility = if (enable) View.VISIBLE else View.GONE

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (enable) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        applyVirtualPadVisibility()
        applyFpsHudVisibility()
    }
}
