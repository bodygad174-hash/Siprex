package com.example.offline

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import java.io.File

enum class DeviceThermalLevel {
    NORMAL,
    ELEVATED,
    CRITICAL
}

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
    val suitabilityWarning: String?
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
        val recommendedModelId = when {
            isLowRamDevice || totalRamMb < 2_500L -> null
            totalRamMb >= 6_000L && freeDiskMb >= 2_500L -> OfflineModelCatalog.QWEN_3B_ID
            freeDiskMb >= 1_400L -> OfflineModelCatalog.QWEN_1_5B_ID
            else -> null
        }

        val recommendedThreads = when {
            thermalLevel == DeviceThermalLevel.CRITICAL -> 2
            cpuCores >= 8 -> 4
            cpuCores >= 4 -> 3
            else -> 2
        }.coerceAtMost(cpuCores)

        val recommendedContext = when {
            totalRamMb >= 6_000L && availableRamMb >= 2_000L -> 4096
            totalRamMb >= 3_500L -> 2048
            else -> 1024
        }

        val warning = when {
            thermalLevel == DeviceThermalLevel.CRITICAL ->
                "الجهاز مرتفع الحرارة حالياً — تم تقليل الموارد المحلية لحماية المعالج"
            isLowRamDevice || totalRamMb < 2_500L ->
                "الذاكرة العشوائية (${totalRamMb} MB) منخفضة لتشغيل نماذج GGUF محلياً — يُنصح باستخدام الوضع السحابي المجاني"
            freeDiskMb < 1_400L ->
                "المساحة الحرة (${freeDiskMb} MB) غير كافية لتنزيل نموذج Qwen 1.5B (يتطلب ~1.35 GB)"
            availableRamMb < 900L ->
                "الذاكرة المتاحة حالياً منخفضة (${availableRamMb} MB)؛ سيتم تحرير الموارد فور انتهاء المعالجة"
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
            suitabilityWarning = warning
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

    private fun inspectThermal(context: Context): DeviceThermalLevel {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return DeviceThermalLevel.NORMAL
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return DeviceThermalLevel.NORMAL
            when (pm.currentThermalStatus) {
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
