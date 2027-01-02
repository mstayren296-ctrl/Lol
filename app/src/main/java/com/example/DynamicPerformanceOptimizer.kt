package com.example

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import java.io.File
import java.util.Locale

enum class PerformanceMode(val label: String) {
    AUTO("Auto"),
    ULTRA_FPS("Ultra FPS"),
    LOW_RAM_SAFE("Low-RAM Safe")
}

enum class RamTier(val label: String) {
    LOW_RAM("Low-RAM (<=4GB)"),
    MID_RAM("Balanced (5–7GB)"),
    HIGH_RAM("High-RAM (8GB+)")
}

enum class VulkanPresentMode(val mesaValue: String, val label: String) {
    MAILBOX("mailbox", "Mailbox (Low Lag)"),
    IMMEDIATE("immediate", "Immediate (Max FPS)")
}

data class MemorySnapshot(
    val totalRamMb: Long,
    val availableRamMb: Long,
    val usedRamMb: Long,
    val thresholdMb: Long,
    val isLowMemory: Boolean
) {
    val usedPercent: Int
        get() = if (totalRamMb > 0L) ((usedRamMb * 100L) / totalRamMb).toInt().coerceIn(0, 100) else 0
}

data class OptimizationProfile(
    val selectedMode: PerformanceMode,
    val detectedTier: RamTier,
    val effectiveTier: RamTier,
    val presentMode: VulkanPresentMode,
    val memory: MemorySnapshot,
    val resolution: String,
    val maxDeviceMemoryMb: Int,
    val maxSharedMemoryMb: Int,
    val bigBlock: Int,
    val safeFlags: Int,
    val strongMem: Int,
    val fastRound: Int,
    val asyncShaderThreads: Int,
    val compilerThreads: Int,
    val maxTessFactor: Int,
    val anisotropyLevel: Int,
    val precacheShadersInRam: Boolean,
    val mesaCacheMaxSize: String,
    val summary: String
)

data class PurgeBoostResult(
    val beforeAvailMb: Long,
    val afterAvailMb: Long,
    val cacheBytesCleared: Long,
    val threadPriorityBoosted: Boolean
) {
    val deltaRamMb: Long get() = (afterAvailMb - beforeAvailMb).coerceAtLeast(0L)
}

/**
 * Tiered RAM & CPU/GPU performance profiler that auto-tunes Box64/Box86 Dynarec flags,
 * DXVK VRAM caps, smart viewport upscaling, and Mesa shader caching to maximize FPS
 * without triggering Android LMKD kills on 3GB/4GB devices.
 */
object DynamicPerformanceOptimizer {

    fun snapshotMemory(context: Context): MemorySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)

        val totalMb = (info.totalMem / (1024L * 1024L)).coerceAtLeast(512L)
        val availMb = (info.availMem / (1024L * 1024L)).coerceAtLeast(0L)
        val usedMb = (totalMb - availMb).coerceAtLeast(0L)
        val thresholdMb = (info.threshold / (1024L * 1024L)).coerceAtLeast(0L)

        return MemorySnapshot(
            totalRamMb = totalMb,
            availableRamMb = availMb,
            usedRamMb = usedMb,
            thresholdMb = thresholdMb,
            isLowMemory = info.lowMemory
        )
    }

    fun detectRamTier(snapshot: MemorySnapshot): RamTier {
        return when {
            snapshot.totalRamMb <= 4_608L || snapshot.isLowMemory -> RamTier.LOW_RAM
            snapshot.totalRamMb >= 7_680L -> RamTier.HIGH_RAM
            else -> RamTier.MID_RAM
        }
    }

    fun buildProfile(
        context: Context,
        mode: PerformanceMode,
        presentMode: VulkanPresentMode,
        gpuFamily: GpuFamily = GpuFamily.ADRENO
    ): OptimizationProfile {
        val mem = snapshotMemory(context)
        val detected = detectRamTier(mem)
        val effective = when (mode) {
            PerformanceMode.AUTO -> detected
            PerformanceMode.LOW_RAM_SAFE -> RamTier.LOW_RAM
            PerformanceMode.ULTRA_FPS -> if (detected == RamTier.LOW_RAM) RamTier.MID_RAM else RamTier.HIGH_RAM
        }

        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val useHighRes = mem.totalRamMb >= 12_000L && mode != PerformanceMode.LOW_RAM_SAFE

        return when (effective) {
            RamTier.LOW_RAM -> {
                val res = "960x540"
                OptimizationProfile(
                    selectedMode = mode,
                    detectedTier = detected,
                    effectiveTier = effective,
                    presentMode = presentMode,
                    memory = mem,
                    resolution = res,
                    maxDeviceMemoryMb = 1280,
                    maxSharedMemoryMb = 512,
                    bigBlock = 0,
                    safeFlags = 0,
                    strongMem = 0,
                    fastRound = 1,
                    asyncShaderThreads = 2.coerceAtMost(cpuCores),
                    compilerThreads = 1,
                    maxTessFactor = 8,
                    anisotropyLevel = 2,
                    precacheShadersInRam = false,
                    mesaCacheMaxSize = "256M",
                    summary = "Low-RAM Safe · VRAM cap 1280MB · $res · BIGBLOCK=0 · ${presentMode.mesaValue}"
                )
            }

            RamTier.MID_RAM -> {
                val res = "1280x720"
                val asyncThreads = (cpuCores / 2).coerceIn(2, 4)
                OptimizationProfile(
                    selectedMode = mode,
                    detectedTier = detected,
                    effectiveTier = effective,
                    presentMode = presentMode,
                    memory = mem,
                    resolution = res,
                    maxDeviceMemoryMb = 2560,
                    maxSharedMemoryMb = 1024,
                    bigBlock = 2,
                    safeFlags = 0,
                    strongMem = 1,
                    fastRound = 1,
                    asyncShaderThreads = asyncThreads,
                    compilerThreads = 2,
                    maxTessFactor = 16,
                    anisotropyLevel = 4,
                    precacheShadersInRam = false,
                    mesaCacheMaxSize = "512M",
                    summary = "Balanced · VRAM cap 2560MB · $res · BIGBLOCK=2 · ${presentMode.mesaValue}"
                )
            }

            RamTier.HIGH_RAM -> {
                val res = when {
                    useHighRes && (gpuFamily == GpuFamily.ADRENO || gpuFamily == GpuFamily.XCLIPSE) -> "1920x1080"
                    mode == PerformanceMode.ULTRA_FPS -> "1600x720"
                    else -> "1600x720"
                }
                val asyncThreads = (cpuCores / 2).coerceIn(3, 6)
                OptimizationProfile(
                    selectedMode = mode,
                    detectedTier = detected,
                    effectiveTier = effective,
                    presentMode = presentMode,
                    memory = mem,
                    resolution = res,
                    maxDeviceMemoryMb = 0, // Unlocked full VRAM
                    maxSharedMemoryMb = 0,
                    bigBlock = 3,
                    safeFlags = 0,
                    strongMem = 1,
                    fastRound = 1,
                    asyncShaderThreads = asyncThreads,
                    compilerThreads = (cpuCores / 2).coerceIn(2, 4),
                    maxTessFactor = 64,
                    anisotropyLevel = 8,
                    precacheShadersInRam = true,
                    mesaCacheMaxSize = "2G",
                    summary = "High-RAM Turbo · Full VRAM · $res · BIGBLOCK=3 · RAM Shader Cache · ${presentMode.mesaValue}"
                )
            }
        }
    }

    /**
     * Merges tiered Box64/Box86 Dynarec, DXVK, Mesa shader cache, and viewport scaling
     * directly into a PeHeaderScanner GameLaunchPreset and writes dxvk.conf + box64_env.
     */
    fun applyToPreset(
        context: Context,
        basePreset: GameLaunchPreset,
        mode: PerformanceMode,
        presentMode: VulkanPresentMode
    ): Pair<GameLaunchPreset, OptimizationProfile> {
        val profile = buildProfile(context, mode, presentMode, basePreset.hardware.gpuFamily)
        val mesaCacheDir = DxvkConfigGenerator.getMesaShaderCacheDir(context)
        val dxvkConfFile = DxvkConfigGenerator.getDxvkConfigFile(context)

        val updatedEnv = LinkedHashMap<String, String>(basePreset.envVars).apply {
            put("DXVK_ASYNC", "1")
            put("DXVK_STATE_CACHE", "1")
            put("DXVK_STATE_CACHE_PATH", DxvkConfigGenerator.getDxvkStateCacheDir(context).absolutePath)
            put("DXVK_CONFIG_FILE", dxvkConfFile.absolutePath)
            put("MESA_VK_WSI_PRESENT_MODE", profile.presentMode.mesaValue)
            put("MESA_SHADER_CACHE_DIR", mesaCacheDir.absolutePath)
            put("MESA_GLSL_CACHE_DIR", mesaCacheDir.absolutePath)
            put("MESA_SHADER_CACHE_DISABLE", "false")
            put("MESA_SHADER_CACHE_MAX_SIZE", profile.mesaCacheMaxSize)

            if (profile.precacheShadersInRam) {
                put("DXVK_STATE_CACHE_PRELOAD", "1")
                put("RADV_PERFTEST", "gpl")
            } else {
                remove("DXVK_STATE_CACHE_PRELOAD")
            }

            if (basePreset.peScan.architecture == PeArchitecture.X86) {
                put("BOX86_DYNAREC", "1")
                put("BOX86_DYNAREC_BIGBLOCK", profile.bigBlock.toString())
                put("BOX86_DYNAREC_SAFEFLAGS", profile.safeFlags.toString())
                put("BOX86_DYNAREC_STRONGMEM", profile.strongMem.toString())
                put("BOX86_DYNAREC_FASTROUND", profile.fastRound.toString())
                if (profile.effectiveTier == RamTier.LOW_RAM) {
                    put("BOX86_DYNAREC_WAIT", "0")
                }
            } else {
                put("BOX64_DYNAREC", "1")
                put("BOX64_DYNAREC_BIGBLOCK", profile.bigBlock.toString())
                put("BOX64_DYNAREC_SAFEFLAGS", profile.safeFlags.toString())
                put("BOX64_DYNAREC_STRONGMEM", profile.strongMem.toString())
                put("BOX64_DYNAREC_FASTROUND", profile.fastRound.toString())
                put("BOX64_DYNAREC_FASTNAN", if (profile.effectiveTier == RamTier.HIGH_RAM) "1" else "0")
                if (profile.effectiveTier == RamTier.LOW_RAM) {
                    put("BOX64_DYNAREC_WAIT", "0")
                }
            }
        }

        val w = profile.resolution.substringBefore("x")
        val h = profile.resolution.substringAfter("x")
        val updatedArgs = listOf(
            "-dx11",
            "-screen-width", w,
            "-screen-height", h,
            "-window-mode", "borderless"
        )

        DxvkConfigGenerator.writeConfigs(context, profile, updatedEnv)

        val ramGb = String.format(Locale.ROOT, "%.1f GB", profile.memory.totalRamMb / 1024.0)
        val mergedSummary = "${basePreset.translatorBinary} · ${profile.effectiveTier.label} ($ramGb) · ${profile.resolution} · ${profile.presentMode.mesaValue}"

        val updatedPreset = basePreset.copy(
            resolution = profile.resolution,
            extraArgs = updatedArgs,
            envVars = updatedEnv,
            profileSummary = mergedSummary
        )
        return updatedPreset to profile
    }

    /**
     * One-tap RAM Purger & Thread Priority Booster run before launching a heavy PC game.
     * Clears disposable temp cache files (preserving active runtime & shader caches),
     * invokes GC/finalization, and boosts the caller thread priority for smoother frame pacing.
     */
    fun purgeMemoryAndBoost(context: Context): PurgeBoostResult {
        val before = snapshotMemory(context)
        var clearedBytes = 0L

        // Clear disposable temporary cache files (keep x11_runtime and proot_tmp directories intact)
        val cacheDir = context.cacheDir
        cacheDir.listFiles()?.forEach { child ->
            if (child.name == "x11_runtime" || child.name == "proot_tmp") return@forEach
            clearedBytes += deleteRecursivelyCountingBytes(child)
        }

        // Request JVM garbage collection & release idle allocations
        runCatching {
            System.gc()
            Runtime.getRuntime().runFinalization()
            System.gc()
        }

        // Boost current thread scheduling priority toward foreground interactive graphics
        val boosted = try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            true
        } catch (_: Exception) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                true
            } catch (_: Exception) {
                false
            }
        }

        val after = snapshotMemory(context)
        return PurgeBoostResult(
            beforeAvailMb = before.availableRamMb,
            afterAvailMb = after.availableRamMb,
            cacheBytesCleared = clearedBytes,
            threadPriorityBoosted = boosted
        )
    }

    private fun deleteRecursivelyCountingBytes(target: File): Long {
        if (!target.exists()) return 0L
        if (target.isFile) {
            val len = target.length()
            return if (runCatching { target.delete() }.getOrDefault(false)) len else 0L
        }
        var sum = 0L
        target.listFiles()?.forEach { child ->
            sum += deleteRecursivelyCountingBytes(child)
        }
        runCatching { target.delete() }
        return sum
    }
}
