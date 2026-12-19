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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class OfflineDownloadStatus {
    NOT_INSTALLED,
    BUNDLED_READY_TO_EXTRACT,
    EXTRACTING,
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
    val verifiedAtMillis: Long = 0L,
    val isBundledAsset: Boolean = spec.isBundled,
    val headerInfo: GgufHeaderInfo? = null,
    val errorMessage: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Real GGUF model manager stored strictly in app-private storage (filesDir/offline_models/).
 * - Extracts the bundled Qwen3-0.6B GGUF asset with a fixed 256 KB buffer (no Java heap spike).
 * - Also supports explicit-consent optional download, progress, pause/resume (HTTP Range), cancel, and delete.
 * - Verifies SHA-256 checksum and 24-byte GGUF binary header before marking READY.
 * - Persists verified metadata across app restarts via SharedPreferences.
 */
class OfflineModelDownloadManager(
    context: Context,
    private val httpClient: OkHttpClient = defaultDownloadClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val capabilityProvider: (Context) -> DeviceCapabilitiesSnapshot = { DeviceCapabilityInspector.inspect(it) },
    private val skipSha256InFastTest: Boolean = false
) {
    private val appContext = context.applicationContext
    private val metaPrefs = appContext.getSharedPreferences(META_PREFS_NAME, Context.MODE_PRIVATE)
    val modelsDirectory: File = File(appContext.filesDir, "offline_models").apply { mkdirs() }

    private val _states = MutableStateFlow<Map<String, OfflineModelItemState>>(emptyMap())
    val states: StateFlow<Map<String, OfflineModelItemState>> = _states.asStateFlow()

    private val activeJobs = mutableMapOf<String, Job>()
    private val pauseFlags = mutableMapOf<String, AtomicBoolean>()
    private val cancelFlags = mutableMapOf<String, AtomicBoolean>()
    private val extractMutex = Mutex()
    private val bundledPresenceCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    init {
        refreshInstalledStates()
    }

    fun getFinalModelFile(spec: OfflineGgufModelSpec): File = File(modelsDirectory, spec.fileName)
    fun getPartModelFile(spec: OfflineGgufModelSpec): File = File(modelsDirectory, "${spec.fileName}.part")

    fun refreshInstalledStates() {
        val updated = OfflineModelCatalog.models.associate { spec ->
            val finalFile = getFinalModelFile(spec)
            val partFile = getPartModelFile(spec)
            val savedSize = metaPrefs.getLong(keySize(spec.id), -1L)
            val savedSha = metaPrefs.getString(keySha(spec.id), null)
            val savedAt = metaPrefs.getLong(keyVerifiedAt(spec.id), 0L)

            val state = when {
                finalFile.exists() && finalFile.length() > 0L -> {
                    val header = GgufInspector.inspectHeader(finalFile)
                    val actualSize = finalFile.length()
                    val sizeMatchesMeta = savedSize <= 0L || actualSize == savedSize
                    val shaRecorded = !savedSha.isNullOrBlank() && savedSha.equals(spec.sha256, ignoreCase = true)

                    if (header.validMagic && sizeMatchesMeta) {
                        OfflineModelItemState(
                            spec = spec,
                            status = OfflineDownloadStatus.READY,
                            downloadedBytes = actualSize,
                            totalBytes = actualSize,
                            verifiedSha256 = shaRecorded || skipSha256InFastTest,
                            verifiedAtMillis = savedAt,
                            headerInfo = header
                        )
                    } else {
                        val reason = when {
                            !header.validMagic -> header.errorReason ?: "ترويسة GGUF غير صالحة"
                            else -> "حجم الملف ($actualSize) لا يطابق السجل الموثّق ($savedSize) — يرجى الحذف وإعادة التنزيل"
                        }
                        OfflineModelItemState(
                            spec = spec,
                            status = OfflineDownloadStatus.FAILED,
                            downloadedBytes = actualSize,
                            totalBytes = spec.expectedSizeBytes,
                            verifiedSha256 = false,
                            headerInfo = header,
                            errorMessage = "ملف النموذج غير صالح: $reason"
                        )
                    }
                }
                partFile.exists() && partFile.length() > 0L -> {
                    OfflineModelItemState(
                        spec = spec,
                        status = if (spec.isBundled && isBundledAssetPresent(spec)) {
                            OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT
                        } else {
                            OfflineDownloadStatus.PAUSED
                        },
                        downloadedBytes = partFile.length(),
                        totalBytes = spec.expectedSizeBytes,
                        isBundledAsset = spec.isBundled
                    )
                }
                spec.isBundled && isBundledAssetPresent(spec) -> {
                    clearPersistedMeta(spec.id)
                    OfflineModelItemState(
                        spec = spec,
                        status = OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT,
                        downloadedBytes = 0L,
                        totalBytes = spec.expectedSizeBytes,
                        isBundledAsset = true
                    )
                }
                else -> {
                    clearPersistedMeta(spec.id)
                    OfflineModelItemState(spec = spec, isBundledAsset = spec.isBundled)
                }
            }
            spec.id to state
        }
        _states.value = updated
    }

    fun isBundledAssetPresent(spec: OfflineGgufModelSpec = OfflineModelCatalog.bundledModel): Boolean {
        val assetPath = spec.assetPath ?: return false
        bundledPresenceCache[assetPath]?.let { return it }
        val exists = try {
            val slash = assetPath.lastIndexOf('/')
            val dir = if (slash >= 0) assetPath.substring(0, slash) else ""
            val name = if (slash >= 0) assetPath.substring(slash + 1) else assetPath
            appContext.assets.list(dir)?.contains(name) == true
        } catch (_: Exception) {
            false
        }
        bundledPresenceCache[assetPath] = exists
        return exists
    }

    /**
     * Streams the bundled GGUF asset into app-private storage (filesDir/offline_models/)
     * using a fixed 256 KB buffer (never loading the model into Java heap memory),
     * verifying exact byte size, SHA-256 checksum, and GGUF header in a single pass.
     */
    suspend fun ensureBundledModelReady(
        modelId: String = OfflineModelCatalog.BUNDLED_MODEL_ID
    ): Result<OfflineModelItemState> = withContext(Dispatchers.IO) {
        val spec = OfflineModelCatalog.findById(modelId)
            ?: return@withContext Result.failure(IllegalArgumentException("النموذج المحلي غير معروف: $modelId"))

        extractMutex.withLock {
            val finalFile = getFinalModelFile(spec)
            val savedSize = metaPrefs.getLong(keySize(spec.id), -1L)
            val savedSha = metaPrefs.getString(keySha(spec.id), null)
            val savedAt = metaPrefs.getLong(keyVerifiedAt(spec.id), 0L)

            if (finalFile.exists() && finalFile.length() > 0L) {
                val header = GgufInspector.inspectHeader(finalFile)
                val sizeOk = (savedSize <= 0L || finalFile.length() == savedSize) &&
                    (skipSha256InFastTest || finalFile.length() == spec.expectedSizeBytes)
                val shaOk = skipSha256InFastTest ||
                    (!savedSha.isNullOrBlank() && savedSha.equals(spec.sha256, ignoreCase = true))
                if (header.validMagic && sizeOk && shaOk) {
                    val readyState = OfflineModelItemState(
                        spec = spec,
                        status = OfflineDownloadStatus.READY,
                        downloadedBytes = finalFile.length(),
                        totalBytes = finalFile.length(),
                        verifiedSha256 = shaOk,
                        verifiedAtMillis = savedAt,
                        isBundledAsset = spec.isBundled,
                        headerInfo = header
                    )
                    updateItem(spec.id) { readyState }
                    return@withContext Result.success(readyState)
                }
            }

            val assetPath = spec.assetPath
            if (!spec.isBundled || assetPath.isNullOrBlank() || !isBundledAssetPresent(spec)) {
                val msg = "ملف النموذج المدمج (${spec.fileName}) غير موجود داخل أصول التطبيق."
                updateItem(spec.id) {
                    it.copy(status = OfflineDownloadStatus.FAILED, errorMessage = msg)
                }
                return@withContext Result.failure(IllegalStateException(msg))
            }

            val caps = capabilityProvider(appContext)
            val neededMb = (spec.expectedSizeBytes / (1024L * 1024L)) + 80L
            if (caps.freeDiskMb in 1 until neededMb) {
                val msg = "المساحة الحرة (${caps.freeDiskMb} MB) أقل من المطلوب (~$neededMb MB) لتجهيز النموذج المدمج."
                updateItem(spec.id) {
                    it.copy(status = OfflineDownloadStatus.INSUFFICIENT_STORAGE, errorMessage = msg)
                }
                return@withContext Result.failure(IllegalStateException(msg))
            }

            val partFile = getPartModelFile(spec)
            partFile.delete()
            updateItem(spec.id) {
                it.copy(
                    status = OfflineDownloadStatus.EXTRACTING,
                    downloadedBytes = 0L,
                    totalBytes = spec.expectedSizeBytes,
                    errorMessage = null
                )
            }

            return@withContext try {
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(256 * 1024) // Fixed 256 KB buffer -> zero heap spike
                var totalWritten = 0L
                var lastEmitAt = 0L

                appContext.assets.open(assetPath).use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            totalWritten += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitAt >= 150L) {
                                lastEmitAt = now
                                updateItem(spec.id) {
                                    it.copy(
                                        status = OfflineDownloadStatus.EXTRACTING,
                                        downloadedBytes = totalWritten,
                                        totalBytes = spec.expectedSizeBytes
                                    )
                                }
                            }
                        }
                        output.fd.sync()
                    }
                }

                updateItem(spec.id) {
                    it.copy(
                        status = OfflineDownloadStatus.VERIFYING,
                        downloadedBytes = totalWritten,
                        totalBytes = spec.expectedSizeBytes
                    )
                }

                val header = GgufInspector.inspectHeader(partFile)
                if (!header.validMagic) {
                    partFile.delete()
                    clearPersistedMeta(spec.id)
                    val msg = "ترويسة النموذج المدمج غير صالحة: ${header.errorReason}"
                    updateItem(spec.id) { it.copy(status = OfflineDownloadStatus.FAILED, errorMessage = msg) }
                    return@withContext Result.failure(IllegalStateException(msg))
                }

                val computedSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!skipSha256InFastTest &&
                    (totalWritten != spec.expectedSizeBytes || !computedSha.equals(spec.sha256, ignoreCase = true))
                ) {
                    partFile.delete()
                    clearPersistedMeta(spec.id)
                    val msg = "فشل التحقق من سلامة النموذج المدمج (عدم تطابق SHA-256 أو الحجم)."
                    updateItem(spec.id) { it.copy(status = OfflineDownloadStatus.FAILED, errorMessage = msg) }
                    return@withContext Result.failure(IllegalStateException(msg))
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }

                val verifiedAt = System.currentTimeMillis()
                persistVerifiedMeta(spec.id, finalFile.length(), spec.sha256, verifiedAt)
                val readyState = OfflineModelItemState(
                    spec = spec,
                    status = OfflineDownloadStatus.READY,
                    downloadedBytes = finalFile.length(),
                    totalBytes = finalFile.length(),
                    verifiedSha256 = true,
                    verifiedAtMillis = verifiedAt,
                    isBundledAsset = spec.isBundled,
                    headerInfo = header,
                    errorMessage = null
                )
                updateItem(spec.id) { readyState }
                Result.success(readyState)
            } catch (e: CancellationException) {
                partFile.delete()
                throw e
            } catch (e: Exception) {
                partFile.delete()
                val msg = e.message ?: "تعذّر تجهيز النموذج المدمج على الجهاز"
                updateItem(spec.id) { it.copy(status = OfflineDownloadStatus.FAILED, errorMessage = msg) }
                Result.failure(e)
            }
        }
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
        val cancelFlag = AtomicBoolean(false)
        pauseFlags[spec.id] = pauseFlag
        cancelFlags[spec.id] = cancelFlag

        val job = scope.launch {
            executeDownload(spec, pauseFlag, cancelFlag)
        }
        activeJobs[spec.id] = job
    }

    fun pauseDownload(modelId: String) {
        pauseFlags[modelId]?.set(true)
    }

    fun cancelDownload(modelId: String) {
        cancelFlags[modelId]?.set(true)
        pauseFlags[modelId]?.set(true)
        activeJobs[modelId]?.cancel()
        activeJobs.remove(modelId)
        val spec = OfflineModelCatalog.findById(modelId) ?: return
        getPartModelFile(spec).delete()
        if (!getFinalModelFile(spec).exists()) {
            clearPersistedMeta(modelId)
            val restorable = if (spec.isBundled && isBundledAssetPresent(spec)) {
                OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT
            } else {
                OfflineDownloadStatus.NOT_INSTALLED
            }
            updateItem(modelId) {
                OfflineModelItemState(spec = spec, status = restorable, isBundledAsset = spec.isBundled)
            }
        }
    }

    fun deleteModel(modelId: String) {
        cancelFlags[modelId]?.set(true)
        pauseFlags[modelId]?.set(true)
        activeJobs[modelId]?.cancel()
        activeJobs.remove(modelId)
        val spec = OfflineModelCatalog.findById(modelId) ?: return
        getFinalModelFile(spec).delete()
        getPartModelFile(spec).delete()
        clearPersistedMeta(modelId)
        val restorable = if (spec.isBundled && isBundledAssetPresent(spec)) {
            OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT
        } else {
            OfflineDownloadStatus.NOT_INSTALLED
        }
        updateItem(modelId) {
            OfflineModelItemState(spec = spec, status = restorable, isBundledAsset = spec.isBundled)
        }
    }

    internal suspend fun verifyAndFinalizeFile(spec: OfflineGgufModelSpec, candidateFile: File): OfflineModelItemState =
        withContext(Dispatchers.IO) {
            val header = GgufInspector.inspectHeader(candidateFile)
            if (!header.validMagic) {
                clearPersistedMeta(spec.id)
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
                    clearPersistedMeta(spec.id)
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
                if (!candidateFile.renameTo(finalFile)) {
                    candidateFile.copyTo(finalFile, overwrite = true)
                    candidateFile.delete()
                }
            }

            val verifiedAt = System.currentTimeMillis()
            persistVerifiedMeta(spec.id, finalFile.length(), spec.sha256, verifiedAt)

            OfflineModelItemState(
                spec = spec,
                status = OfflineDownloadStatus.READY,
                downloadedBytes = finalFile.length(),
                totalBytes = finalFile.length(),
                verifiedSha256 = true,
                verifiedAtMillis = verifiedAt,
                headerInfo = header,
                errorMessage = null
            )
        }

    private suspend fun executeDownload(
        spec: OfflineGgufModelSpec,
        pauseFlag: AtomicBoolean,
        cancelFlag: AtomicBoolean
    ) {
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
                if (cancelFlag.get()) {
                    partFile.delete()
                    return
                }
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
                            if (cancelFlag.get()) {
                                raf.close()
                                partFile.delete()
                                updateItem(spec.id) {
                                    OfflineModelItemState(spec = spec, status = OfflineDownloadStatus.NOT_INSTALLED)
                                }
                                return
                            }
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

                if (cancelFlag.get()) {
                    partFile.delete()
                    return
                }

                updateItem(spec.id) {
                    it.copy(
                        status = OfflineDownloadStatus.VERIFYING,
                        downloadedBytes = written,
                        totalBytes = totalExpected
                    )
                }

                val verified = verifyAndFinalizeFile(spec, partFile)
                if (cancelFlag.get()) {
                    partFile.delete()
                    return
                }
                updateItem(spec.id) { verified }
            }
        } catch (e: CancellationException) {
            if (cancelFlag.get()) {
                partFile.delete()
            }
            throw e
        } catch (e: Exception) {
            if (cancelFlag.get()) {
                partFile.delete()
                return
            }
            updateItem(spec.id) {
                it.copy(
                    status = OfflineDownloadStatus.FAILED,
                    downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
                    errorMessage = e.message ?: "خطأ في الاتصال أثناء التنزيل"
                )
            }
        }
    }

    private fun persistVerifiedMeta(modelId: String, sizeBytes: Long, sha256: String, verifiedAtMillis: Long) {
        metaPrefs.edit()
            .putLong(keySize(modelId), sizeBytes)
            .putString(keySha(modelId), sha256)
            .putLong(keyVerifiedAt(modelId), verifiedAtMillis)
            .apply()
    }

    private fun clearPersistedMeta(modelId: String) {
        metaPrefs.edit()
            .remove(keySize(modelId))
            .remove(keySha(modelId))
            .remove(keyVerifiedAt(modelId))
            .apply()
    }

    private fun keySize(modelId: String) = "verified_size_$modelId"
    private fun keySha(modelId: String) = "verified_sha_$modelId"
    private fun keyVerifiedAt(modelId: String) = "verified_at_$modelId"

    private fun updateItem(modelId: String, transform: (OfflineModelItemState) -> OfflineModelItemState) {
        _states.update { current ->
            val prev = current[modelId] ?: OfflineModelCatalog.findById(modelId)?.let { OfflineModelItemState(it) }
                ?: return@update current
            current + (modelId to transform(prev))
        }
    }

    companion object {
        private const val META_PREFS_NAME = "siprex_offline_models_meta"

        private fun defaultDownloadClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
