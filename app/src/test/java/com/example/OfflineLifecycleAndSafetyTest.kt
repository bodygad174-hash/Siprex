package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.ai.OpenRouterMessage
import com.example.ai.ProviderCompletionRequest
import com.example.offline.DeviceCapabilitiesSnapshot
import com.example.offline.DeviceCapabilityInspector
import com.example.offline.DeviceCompatibilityTier
import com.example.offline.DeviceThermalLevel
import com.example.offline.LocalLlamaInferenceDriver
import com.example.offline.LocalOfflineProgrammingProvider
import com.example.offline.OfflineDownloadStatus
import com.example.offline.OfflineModelCatalog
import com.example.offline.OfflineModelDownloadManager
import com.example.offline.OfflineModelItemState
import com.example.offline.TokenStreamCallback
import com.example.ui.screens.OfflineAiManagerScreen
import com.example.ui.theme.TrainingBubbleTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xxhdpi")
class OfflineLifecycleAndSafetyTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeLlamaDriver : LocalLlamaInferenceDriver {
        var freeCalls = 0
        var generateCalls = 0
        var stopCalls = 0
        var nextHandle = 123L
        override fun isNativeAvailable(): Boolean = true
        override fun initBackend(): Boolean = true
        override fun getRevisionInfo(): String = "llama.cpp v1.2.0 (fake)"
        override fun getLastError(): String = ""
        override fun loadModel(modelFile: File, contextLength: Int, threads: Int): Long = nextHandle
        override fun getModelSummary(handle: Long): String = "Qwen3-0.6B fake"
        override fun requestStop(handle: Long) { stopCalls++ }
        override fun clearContext(handle: Long) = Unit
        override fun generateStream(
            handle: Long,
            systemPrompt: String,
            userPrompt: String,
            maxTokens: Int,
            temperature: Float,
            topP: Float,
            topK: Int,
            callback: TokenStreamCallback?
        ): String {
            generateCalls++
            return "ok"
        }
        override fun freeModel(handle: Long) { freeCalls++ }
    }

    private fun healthyCaps(thermal: DeviceThermalLevel = DeviceThermalLevel.NORMAL) =
        DeviceCapabilitiesSnapshot(
            totalRamMb = 6_144L,
            availableRamMb = 3_000L,
            isLowRamDevice = false,
            freeDiskMb = 4_000L,
            cpuCores = 8,
            primaryAbi = "arm64-v8a",
            isArm64 = true,
            isUnmeteredNetwork = true,
            isConnected = false,
            thermalLevel = thermal,
            batteryPercent = 80,
            isCharging = false,
            recommendedModelId = OfflineModelCatalog.BUNDLED_MODEL_ID,
            recommendedThreads = 4,
            recommendedContextLength = 1024,
            suitabilityWarning = null,
            compatibilityTier = DeviceCompatibilityTier.RECOMMENDED_6GB_PLUS,
            canRunLocalSafely = thermal != DeviceThermalLevel.CRITICAL
        )

    private fun writeFakeGgufFile(file: File) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.put('G'.code.toByte()).put('G'.code.toByte()).put('U'.code.toByte()).put('F'.code.toByte())
        header.putInt(3)
        header.putLong(10L)
        header.putLong(5L)
        file.parentFile?.mkdirs()
        file.writeBytes(header.array())
    }

    @Test
    fun batteryTemperatureFallback_classifiesNormalElevatedCritical() {
        assertEquals(DeviceThermalLevel.NORMAL, DeviceCapabilityInspector.evaluateBatteryTemperatureCelsius(340))
        assertEquals(DeviceThermalLevel.ELEVATED, DeviceCapabilityInspector.evaluateBatteryTemperatureCelsius(395))
        assertEquals(DeviceThermalLevel.CRITICAL, DeviceCapabilityInspector.evaluateBatteryTemperatureCelsius(435))

        val elevated = DeviceCapabilityInspector.evaluateCapabilities(
            totalRamMb = 6_144L,
            availableRamMb = 3_000L,
            isLowRamDevice = false,
            freeDiskMb = 4_000L,
            cpuCores = 8,
            primaryAbi = "arm64-v8a",
            isArm64 = true,
            isConnected = true,
            isUnmeteredNetwork = true,
            thermalLevel = DeviceThermalLevel.ELEVATED,
            batteryPercent = 70,
            isCharging = false
        )
        assertEquals(2, elevated.recommendedThreads)
        assertTrue(elevated.canRunLocalSafely)
    }

    @Test
    fun trimMemoryAndLowMemory_unloadLoadedNativeModelSafely() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dm = OfflineModelDownloadManager(
            context = context,
            capabilityProvider = { healthyCaps() },
            skipSha256InFastTest = true
        )
        val modelFile = dm.getFinalModelFile(OfflineModelCatalog.bundledModel)
        writeFakeGgufFile(modelFile)
        dm.refreshInstalledStates()

        val fakeDriver = FakeLlamaDriver()
        val provider = LocalOfflineProgrammingProvider(
            context = context,
            downloadManager = dm,
            nativeDriver = fakeDriver,
            capabilityProvider = { healthyCaps() }
        )

        val loadRes = provider.loadModel(contextLength = 1024, threads = 2)
        assertTrue(loadRes.isSuccess)
        assertTrue(provider.loadedModel.value != null)

        @Suppress("DEPRECATION")
        val trimmed = provider.handleTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertTrue(trimmed)
        assertEquals(1, fakeDriver.freeCalls)
        assertNull(provider.loadedModel.value)
        assertTrue(provider.lastError.value?.contains("ذاكرة") == true)

        assertTrue(provider.loadModel(contextLength = 1024, threads = 2).isSuccess)
        assertTrue(provider.handleLowMemory())
        assertEquals(2, fakeDriver.freeCalls)
        assertNull(provider.loadedModel.value)

        modelFile.delete()
    }

    @Test
    fun thermalCritical_blocksNewGenerationWithoutCallingNativeDriver() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dm = OfflineModelDownloadManager(
            context = context,
            capabilityProvider = { healthyCaps(DeviceThermalLevel.CRITICAL) },
            skipSha256InFastTest = true
        )
        val fakeDriver = FakeLlamaDriver()
        val provider = LocalOfflineProgrammingProvider(
            context = context,
            downloadManager = dm,
            nativeDriver = fakeDriver,
            capabilityProvider = { healthyCaps(DeviceThermalLevel.CRITICAL) }
        )

        val resp = provider.generateResponse(
            ProviderCompletionRequest(
                modelId = OfflineModelCatalog.BUNDLED_MODEL_ID,
                messages = listOf(OpenRouterMessage("user", "hello"))
            )
        )
        assertFalse(resp.ok)
        assertEquals(0, fakeDriver.generateCalls)
        assertTrue(provider.lastError.value?.contains("حرارة") == true)

        val streamErr = runCatching { provider.streamChat("hello").first() }.exceptionOrNull()
        assertTrue(streamErr?.message?.contains("حرارة") == true)
        assertEquals(0, fakeDriver.generateCalls)
    }

    @Test
    fun deleteExtractedBundledModel_restoresBundledReadyToExtractWhenAssetExists() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dm = OfflineModelDownloadManager(
            context = context,
            capabilityProvider = { healthyCaps() },
            skipSha256InFastTest = true
        )
        val modelFile = dm.getFinalModelFile(OfflineModelCatalog.bundledModel)
        writeFakeGgufFile(modelFile)
        dm.refreshInstalledStates()
        assertEquals(
            OfflineDownloadStatus.READY,
            dm.states.value[OfflineModelCatalog.BUNDLED_MODEL_ID]?.status
        )

        dm.deleteModel(OfflineModelCatalog.BUNDLED_MODEL_ID)
        val expected = if (dm.isBundledAssetPresent(OfflineModelCatalog.bundledModel)) {
            OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT
        } else {
            OfflineDownloadStatus.NOT_INSTALLED
        }
        assertEquals(expected, dm.states.value[OfflineModelCatalog.BUNDLED_MODEL_ID]?.status)
    }

    @Test
    fun backupRules_excludeExtractedOfflineModelDirectory() {
        val backupXml = File("src/main/res/xml/backup_rules.xml").readText()
        val extractionXml = File("src/main/res/xml/data_extraction_rules.xml").readText()
        assertTrue(backupXml.contains("offline_models"))
        assertTrue(backupXml.contains("siprex_offline_models_meta.xml"))
        assertTrue(extractionXml.contains("offline_models"))
        assertTrue(extractionXml.contains("<cloud-backup>"))
        assertTrue(extractionXml.contains("<device-transfer>"))
    }

    @Test
    fun offlineAiManagerScreen_rendersArabicThermalLabelAndLicenseNotice() {
        val caps = healthyCaps(DeviceThermalLevel.NORMAL)
        val states = mapOf(
            OfflineModelCatalog.BUNDLED_MODEL_ID to OfflineModelItemState(
                spec = OfflineModelCatalog.bundledModel,
                status = OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT,
                isBundledAsset = true
            )
        )

        composeRule.setContent {
            TrainingBubbleTheme(darkTheme = true) {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    OfflineAiManagerScreen(
                        deviceCaps = caps,
                        modelStates = states,
                        nativeEngineAvailable = true,
                        onRefreshDeviceCaps = {}
                    )
                }
            }
        }

        composeRule.onNodeWithTag("offline_engine_status_card").assertIsDisplayed()
        composeRule.onNodeWithTag("device_capabilities_card").assertIsDisplayed()
        composeRule.onNodeWithText("طبيعية", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("offline_bundled_model_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("THIRD_PARTY_NOTICES.txt", substring = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("offline_load_button_${OfflineModelCatalog.BUNDLED_MODEL_ID}")
            .performScrollTo()
            .assertIsDisplayed()
    }
}
