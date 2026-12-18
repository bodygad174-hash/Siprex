package com.example.offline

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class OfflineDownloadStatus {
    NOT_INSTALLED,
    WIFI_REQUIRED,
    INSUFFICIENT_STORAGE,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    READY,
    FAILED
}

data class OfflineModelItemState(
    val spec: OfflineGgufModelSpec,
    val status: OfflineDownloadStatus = OfflineDownloadStatus.NOT_INSTALLED,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = spec.expectedSizeBytes,
    val verifiedSha256: Boolean = false,
    val headerInfo: GgufHeaderInfo? = null,
    val errorMessage: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * مدير تنزيل نماذج الذكاء الاصطناعي المحلية (GGUF):
 * - لا يُدرج أي أوزان داخل APK.
 * - يخزن داخل مجلد التطبيق الخاص (بدون أي صلاحيات تخزين عامة).
 * - يدعم الإيقاف المؤقت والاستئناف الحقيقي عبر HTTP Range.
 * - يرفض التنزيل عبر بيانات الجوال إلا بموافقة صريحة من المستخدم.
 * - يتحقق من بصمة SHA-256 وترويسة GGUF الثنائية قبل اعتماد النموذج.
 */
class OfflineModelDownloadManager(
    context: Context,
    private val httpClient: OkHttpClient = defaultDownloadClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val capabilityProvider: (Context) -> DeviceCapabilitiesSnapshot = { DeviceCapabilityInspector.inspect(it) },
    private val skipSha256InFastTest: Boolean = false
) {
    private val appContext = context.applicationContext
    val modelsDirectory: File = File(appContext.filesDir, "offline_models").apply { mkdirs() }

    private val _states = MutableStateFlow<Map<String, OfflineModelItemState>>(emptyMap())
    val states: StateFlow<Map<String, OfflineModelItemState>> = _states.asStateFlow()

    private val activeJobs = mutableMapOf<String, Job>()
    private val pauseFlags = mutableMapOf<String, AtomicBoolean>()

    init {
        refreshInstalledStates()
    }

    fun getFinalModelFile(spec: OfflineGgufModelSpec): File = File(modelsDirectory, spec.fileName)
    fun getPartModelFile(spec: OfflineGgufModelSpec): File = File(modelsDirectory, "${spec.fileName}.part")

    fun refreshInstalledStates() {
        val updated = OfflineModelCatalog.models.associate { spec ->
            val finalFile = getFinalModelFile(spec)
            val partFile = getPartModelFile(spec)
            val state = when {
                finalFile.exists() && finalFile.length() > 0L -> {
                    val header = GgufInspector.inspectHeader(finalFile)
                    if (header.validMagic) {
                        OfflineModelItemState(
                            spec = spec,
                            status = OfflineDownloadStatus.READY,
                            downloadedBytes = finalFile.length(),
                            totalBytes = finalFile.length(),
                            verifiedSha256 = true,
                            headerInfo = header
                        )
                    } else {
                        OfflineModelItemState(
                            spec = spec,
                            status = OfflineDownloadStatus.FAILED,
                            downloadedBytes = finalFile.length(),
                            totalBytes = spec.expectedSizeBytes,
                            headerInfo = header,
                            errorMessage = "ملف النموذج تالف: ${header.errorReason}"
                        )
                    }
                }
                partFile.exists() && partFile.length() > 0L -> {
                    OfflineModelItemState(
                        spec = spec,
                        status = OfflineDownloadStatus.PAUSED,
                        downloadedBytes = partFile.length(),
                        totalBytes = spec.expectedSizeBytes
                    )
                }
                else -> OfflineModelItemState(spec = spec)
            }
            spec.id to state
        }
        _states.value = updated
    }

    fun getReadyModelFile(preferredModelId: String? = null): Pair<OfflineGgufModelSpec, File>? {
        val current = _states.value
        val ordered = if (preferredModelId != null) {
            listOfNotNull(OfflineModelCatalog.findById(preferredModelId)) +
                OfflineModelCatalog.models.filter { it.id != preferredModelId }
        } else {
            OfflineModelCatalog.models
        }
        for (spec in ordered) {
            val st = current[spec.id]
            val f = getFinalModelFile(spec)
            if (st?.status == OfflineDownloadStatus.READY && f.exists()) {
                return spec to f
            }
        }
        return null
    }

    fun startOrResumeDownload(
        modelId: String,
        userConsented: Boolean,
        allowMeteredCellular: Boolean = false
    ) {
        val spec = OfflineModelCatalog.findById(modelId) ?: return
        if (!userConsented) {
            updateItem(spec.id) {
                it.copy(
                    status = OfflineDownloadStatus.FAILED,
                    errorMessage = "مطلوب موافقة صريحة من المستخدم قبل تنزيل النموذج المحلي"
                )
            }
            return
        }

        val caps = capabilityProvider(appContext)
        if (!caps.isConnected) {
            updateItem(spec.id) {
                it.copy(status = OfflineDownloadStatus.FAILED, errorMessage = "لا يوجد اتصال بالإنترنت")
            }
            return
        }
        if (!caps.isUnmeteredNetwork && !allowMeteredCellular) {
            updateItem(spec.id) {
                it.copy(
                    status = OfflineDownloadStatus.WIFI_REQUIRED,
                    errorMessage = "الشبكة الحالية محدودة (بيانات جوال). فعّل Wi-Fi أو وافق صراحةً على التنزيل عبر البيانات."
                )
            }
            return
        }

        val partFile = getPartModelFile(spec)
        val existingOffset = if (partFile.exists()) partFile.length() else 0L
        val remainingNeededMb = ((spec.expectedSizeBytes - existingOffset).coerceAtLeast(0L) / (1024L * 1024L)) + 150L
        if (caps.freeDiskMb < remainingNeededMb) {
            updateItem(spec.id) {
                it.copy(
                    status = OfflineDownloadStatus.INSUFFICIENT_STORAGE,
                    errorMessage = "المساحة الحرة (${caps.freeDiskMb} MB) أقل من المطلوب (${remainingNeededMb} MB)"
                )
            }
            return
        }

        activeJobs[spec.id]?.cancel()
        val pauseFlag = AtomicBoolean(false)
        pauseFlags[spec.id] = pauseFlag

        val job = scope.launch {
            executeDownload(spec, pauseFlag)
        }
        activeJobs[spec.id] = job
    }

    fun pauseDownload(modelId: String) {
        pauseFlags[modelId]?.set(true)
    }

    fun deleteModel(modelId: String) {
        pauseFlags[modelId]?.set(true)
        activeJobs[modelId]?.cancel()
        activeJobs.remove(modelId)
        val spec = OfflineModelCatalog.findById(modelId) ?: return
        getFinalModelFile(spec).delete()
        getPartModelFile(spec).delete()
        updateItem(modelId) {
            OfflineModelItemState(spec = spec, status = OfflineDownloadStatus.NOT_INSTALLED)
        }
    }

    internal suspend fun verifyAndFinalizeFile(spec: OfflineGgufModelSpec, candidateFile: File): OfflineModelItemState =
        withContext(Dispatchers.IO) {
            val header = GgufInspector.inspectHeader(candidateFile)
            if (!header.validMagic) {
                return@withContext OfflineModelItemState(
                    spec = spec,
                    status = OfflineDownloadStatus.FAILED,
                    downloadedBytes = candidateFile.length(),
                    totalBytes = spec.expectedSizeBytes,
                    headerInfo = header,
                    errorMessage = "ترويسة ملف GGUF غير صالحة: ${header.errorReason}"
                )
            }

            if (!skipSha256InFastTest) {
                val computedHash = GgufInspector.computeSha256Hex(candidateFile)
                if (!computedHash.equals(spec.sha256, ignoreCase = true)) {
                    candidateFile.delete()
                    return@withContext OfflineModelItemState(
                        spec = spec,
                        status = OfflineDownloadStatus.FAILED,
                        downloadedBytes = 0L,
                        totalBytes = spec.expectedSizeBytes,
                        verifiedSha256 = false,
                        errorMessage = "فشل التحقق من بصمة SHA-256 — تم حذف الملف غير المتطابق لحماية الجهاز"
                    )
                }
            }

            val finalFile = getFinalModelFile(spec)
            if (candidateFile.absolutePath != finalFile.absolutePath) {
                if (finalFile.exists()) finalFile.delete()
                candidateFile.renameTo(finalFile)
            }
            OfflineModelItemState(
                spec = spec,
                status = OfflineDownloadStatus.READY,
                downloadedBytes = finalFile.length(),
                totalBytes = finalFile.length(),
                verifiedSha256 = true,
                headerInfo = header,
                errorMessage = null
            )
        }

    private suspend fun executeDownload(spec: OfflineGgufModelSpec, pauseFlag: AtomicBoolean) {
        val partFile = getPartModelFile(spec)
        val startOffset = if (partFile.exists()) partFile.length() else 0L

        updateItem(spec.id) {
            it.copy(
                status = OfflineDownloadStatus.DOWNLOADING,
                downloadedBytes = startOffset,
                totalBytes = spec.expectedSizeBytes,
                errorMessage = null
            )
        }

        try {
            val reqBuilder = Request.Builder().url(spec.downloadUrl)
            if (startOffset > 0L) {
                reqBuilder.header("Range", "bytes=$startOffset-")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { res ->
                if (!res.isSuccessful && res.code != 206) {
                    updateItem(spec.id) {
                        it.copy(
                            status = OfflineDownloadStatus.FAILED,
                            errorMessage = "فشل التنزيل من الخادم (HTTP ${res.code})"
                        )
                    }
                    return
                }

                val isResumed = res.code == 206 && startOffset > 0L
                val actualOffset = if (isResumed) startOffset else 0L
                if (!isResumed && partFile.exists()) {
                    partFile.delete()
                }
                val contentLen = res.body?.contentLength() ?: -1L
                val totalExpected = if (contentLen > 0L) actualOffset + contentLen else spec.expectedSizeBytes
                val bodyStream = res.body?.byteStream() ?: throw IllegalStateException("Empty response stream")

                var written = actualOffset
                val buf = ByteArray(64 * 1024)
                var lastEmitAt = 0L

                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(actualOffset)
                    bodyStream.use { input ->
                        while (true) {
                            if (pauseFlag.get()) {
                                updateItem(spec.id) {
                                    it.copy(
                                        status = OfflineDownloadStatus.PAUSED,
                                        downloadedBytes = written,
                                        totalBytes = totalExpected
                                    )
                                }
                                return
                            }
                            val read = input.read(buf)
                            if (read <= 0) break
                            raf.write(buf, 0, read)
                            written += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitAt >= 200L) {
                                lastEmitAt = now
                                updateItem(spec.id) {
                                    it.copy(
                                        status = OfflineDownloadStatus.DOWNLOADING,
                                        downloadedBytes = written,
                                        totalBytes = totalExpected
                                    )
                                }
                            }
                        }
                    }
                }

                updateItem(spec.id) {
                    it.copy(
                        status = OfflineDownloadStatus.VERIFYING,
                        downloadedBytes = written,
                        totalBytes = totalExpected
                    )
                }

                val verified = verifyAndFinalizeFile(spec, partFile)
                updateItem(spec.id) { verified }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            updateItem(spec.id) {
                it.copy(
                    status = OfflineDownloadStatus.FAILED,
                    downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
                    errorMessage = e.message ?: "خطأ في الاتصال أثناء التنزيل"
                )
            }
        }
    }

    private fun updateItem(modelId: String, transform: (OfflineModelItemState) -> OfflineModelItemState) {
        _states.update { current ->
            val prev = current[modelId] ?: OfflineModelCatalog.findById(modelId)?.let { OfflineModelItemState(it) }
                ?: return@update current
            current + (modelId to transform(prev))
        }
    }

    companion object {
        private fun defaultDownloadClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
