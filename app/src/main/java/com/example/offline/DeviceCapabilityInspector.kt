package com.example.offline

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.StatFs
import java.io.File

enum class DeviceThermalLevel(val labelArabic: String) {
    NORMAL("طبيعية"),
    ELEVATED("مرتفعة (تقليل الأنوية)"),
    CRITICAL("حرجة (إيقاف مؤقت للحماية)")
}

enum class DeviceCompatibilityTier(val labelArabic: String) {
    UNSUPPORTED_ABI("معمارية غير مدعومة (يتطلب arm64-v8a)"),
    UNSUPPORTED_LOW_RAM("ذاكرة منخفضة (السحابة متاحة)"),
    LIMITED_3GB("مناسب محدود (3 GB • سياق 1024)"),
    BALANCED_4GB("متوازن (4 GB • سياق 2048)"),
    RECOMMENDED_6GB_PLUS("موصى به (6 GB+ • سياق 2048–4096)")
}

data class RuntimeMemorySnapshot(
    val availableRamMb: Long,
    val totalRamMb: Long,
    val nativeHeapAllocatedMb: Long,
    val javaHeapUsedMb: Long
)

data class DeviceCapabilitiesSnapshot(
    val totalRamMb: Long,
    val availableRamMb: Long,
    val isLowRamDevice: Boolean,
    val freeDiskMb: Long,
    val cpuCores: Int,
    val primaryAbi: String,
    val isArm64: Boolean,
    val isUnmeteredNetwork: Boolean,
    val isConnected: Boolean,
    val thermalLevel: DeviceThermalLevel,
    val batteryPercent: Int,
    val isCharging: Boolean,
    val recommendedModelId: String?,
    val recommendedThreads: Int,
    val recommendedContextLength: Int,
    val suitabilityWarning: String?,
    val compatibilityTier: DeviceCompatibilityTier = DeviceCompatibilityTier.BALANCED_4GB,
    val canRunLocalSafely: Boolean = true
)

object DeviceCapabilityInspector {

    fun inspect(context: Context): DeviceCapabilitiesSnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val totalRamMb = (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(0L)
        val availRamMb = (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L)
        val lowMem = memInfo.lowMemory || am?.isLowRamDevice == true

        val modelDir = File(context.filesDir, "offline_models").apply { mkdirs() }
        val stat = StatFs(modelDir.absolutePath)
        val freeDiskMb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L)

        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val abis = Build.SUPPORTED_ABIS ?: emptyArray()
        val primaryAbi = abis.firstOrNull().orEmpty()
        val isArm64 = abis.any { it.contains("arm64", ignoreCase = true) }

        val (connected, unmetered) = inspectNetwork(context)
        val thermal = inspectThermal(context)
        val (batteryPct, charging) = inspectBattery(context)

        return evaluateCapabilities(
            totalRamMb = totalRamMb,
            availableRamMb = availRamMb,
            isLowRamDevice = lowMem,
            freeDiskMb = freeDiskMb,
            cpuCores = cores,
            primaryAbi = primaryAbi,
            isArm64 = isArm64,
            isConnected = connected,
            isUnmeteredNetwork = unmetered,
            thermalLevel = thermal,
            batteryPercent = batteryPct,
            isCharging = charging
        )
    }

    /**
     * Lightweight real-time memory snapshot measured directly from ActivityManager,
     * native heap allocator, and JVM runtime (never theoretical estimates alone).
     */
    fun readMemorySnapshot(context: Context): RuntimeMemorySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val nativeMb = runCatching { Debug.getNativeHeapAllocatedSize() / (1024L * 1024L) }.getOrDefault(0L)
        val rt = Runtime.getRuntime()
        val javaUsedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).coerceAtLeast(0L)
        return RuntimeMemorySnapshot(
            availableRamMb = (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L),
            totalRamMb = (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(0L),
            nativeHeapAllocatedMb = nativeMb.coerceAtLeast(0L),
            javaHeapUsedMb = javaUsedMb
        )
    }

    /**
     * Fast connectivity check used by AIOrchestrator to avoid dead network calls when offline.
     */
    fun isInternetConnected(context: Context): Boolean = inspectNetwork(context).first

    internal fun evaluateCapabilities(
        totalRamMb: Long,
        availableRamMb: Long,
        isLowRamDevice: Boolean,
        freeDiskMb: Long,
        cpuCores: Int,
        primaryAbi: String,
        isArm64: Boolean,
        isConnected: Boolean,
        isUnmeteredNetwork: Boolean,
        thermalLevel: DeviceThermalLevel,
        batteryPercent: Int,
        isCharging: Boolean
    ): DeviceCapabilitiesSnapshot {
        val tier = when {
            !isArm64 -> DeviceCompatibilityTier.UNSUPPORTED_ABI
            isLowRamDevice || totalRamMb < 1_800L -> DeviceCompatibilityTier.UNSUPPORTED_LOW_RAM
            totalRamMb < 3_500L -> DeviceCompatibilityTier.LIMITED_3GB
            totalRamMb < 5_500L -> DeviceCompatibilityTier.BALANCED_4GB
            else -> DeviceCompatibilityTier.RECOMMENDED_6GB_PLUS
        }

        val canRunSafely = tier != DeviceCompatibilityTier.UNSUPPORTED_ABI &&
            tier != DeviceCompatibilityTier.UNSUPPORTED_LOW_RAM &&
            thermalLevel != DeviceThermalLevel.CRITICAL &&
            (freeDiskMb == 0L || freeDiskMb >= 400L)

        val recommendedModelId = if (canRunSafely && freeDiskMb >= 400L) {
            OfflineModelCatalog.BUNDLED_MODEL_ID
        } else {
            null
        }

        val recommendedThreads = when {
            thermalLevel == DeviceThermalLevel.CRITICAL -> 2
            thermalLevel == DeviceThermalLevel.ELEVATED -> 2
            cpuCores >= 8 -> 4
            cpuCores >= 4 -> 3
            else -> 2
        }.coerceAtMost(cpuCores)

        val recommendedContext = when (tier) {
            DeviceCompatibilityTier.RECOMMENDED_6GB_PLUS ->
                if (availableRamMb >= 1_800L) 4096 else 2048
            DeviceCompatibilityTier.BALANCED_4GB ->
                if (availableRamMb >= 1_000L) 2048 else 1024
            else -> 1024
        }

        val warning = when {
            !isArm64 ->
                "معمارية المعالج (${primaryAbi.ifBlank { "غير معروفة" }}) غير مدعومة للتشغيل المحلي (يتطلب arm64-v8a) — تبقى خدمات Gemini و OpenRouter متاحة عند الاتصال."
            thermalLevel == DeviceThermalLevel.CRITICAL ->
                "الجهاز مرتفع الحرارة حالياً — تم تأجيل التشغيل المحلي لحماية المعالج وتبقى الخدمات السحابية متاحة."
            isLowRamDevice || totalRamMb < 1_800L ->
                "الذاكرة العشوائية (${totalRamMb} MB) منخفضة لتشغيل النموذج المحلي المدمج بأمان — تبقى الخدمات السحابية متاحة عند توفر الإنترنت."
            freeDiskMb in 1 until 400L ->
                "المساحة الحرة (${freeDiskMb} MB) أقل من المطلوب (~400 MB) لتجهيز النموذج المدمج على الجهاز."
            availableRamMb in 1 until 650L ->
                "الذاكرة المتاحة حالياً منخفضة (${availableRamMb} MB)؛ يُفضّل إغلاق تطبيقات الخلفية أو استخدام الوضع السحابي."
            tier == DeviceCompatibilityTier.LIMITED_3GB ->
                "جهاز بذاكرة 3 GB: تم ضبط السياق الافتراضي على 1024 لتقليل استهلاك الرام وتجنّب إغلاق التطبيق."
            else -> null
        }

        return DeviceCapabilitiesSnapshot(
            totalRamMb = totalRamMb,
            availableRamMb = availableRamMb,
            isLowRamDevice = isLowRamDevice,
            freeDiskMb = freeDiskMb,
            cpuCores = cpuCores,
            primaryAbi = primaryAbi,
            isArm64 = isArm64,
            isUnmeteredNetwork = isUnmeteredNetwork,
            isConnected = isConnected,
            thermalLevel = thermalLevel,
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            recommendedModelId = recommendedModelId,
            recommendedThreads = recommendedThreads,
            recommendedContextLength = recommendedContext,
            suitabilityWarning = warning,
            compatibilityTier = tier,
            canRunLocalSafely = canRunSafely
        )
    }

    private fun inspectNetwork(context: Context): Pair<Boolean, Boolean> {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false to false
            val active = cm.activeNetwork ?: return false to false
            val caps = cm.getNetworkCapabilities(active) ?: return false to false
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            hasInternet to unmetered
        } catch (_: Exception) {
            false to false
        }
    }

    internal fun evaluateBatteryTemperatureCelsius(tempTenthsC: Int): DeviceThermalLevel = when {
        tempTenthsC >= 430 -> DeviceThermalLevel.CRITICAL
        tempTenthsC >= 390 -> DeviceThermalLevel.ELEVATED
        else -> DeviceThermalLevel.NORMAL
    }

    private fun inspectThermal(context: Context): DeviceThermalLevel {
        var level = DeviceThermalLevel.NORMAL
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            level = try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                when (pm?.currentThermalStatus) {
                    PowerManager.THERMAL_STATUS_SEVERE,
                    PowerManager.THERMAL_STATUS_CRITICAL,
                    PowerManager.THERMAL_STATUS_EMERGENCY,
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> DeviceThermalLevel.CRITICAL
                    PowerManager.THERMAL_STATUS_MODERATE -> DeviceThermalLevel.ELEVATED
                    else -> DeviceThermalLevel.NORMAL
                }
            } catch (_: Exception) {
                DeviceThermalLevel.NORMAL
            }
        }
        // Real hardware fallback for API 24-28 (and extra guard on newer devices)
        val batteryLevel = try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            if (tempTenths > 0) evaluateBatteryTemperatureCelsius(tempTenths) else DeviceThermalLevel.NORMAL
        } catch (_: Exception) {
            DeviceThermalLevel.NORMAL
        }
        return if (batteryLevel.ordinal > level.ordinal) batteryLevel else level
    }

    private fun inspectBattery(context: Context): Pair<Int, Boolean> {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return 100 to false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = if (level >= 0) (level * 100) / scale else 100
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            pct to charging
        } catch (_: Exception) {
            100 to false
        }
    }
}
