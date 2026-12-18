package com.example.ai

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.service.SessionPreferences
import com.google.firebase.appcheck.FirebaseAppCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val BACKEND_TAG = "SiprexBackendClient"

/**
 * عميل بوابة Siprex السحابية المجانية (Cloudflare Workers Free + Durable Objects SQLite):
 * - لا يحتوي مطلقاً على أي مفاتيح API خاصة بمزودي الذكاء الاصطناعي (Gemini / OpenRouter).
 * - يدير جلسة الجهاز الموقّعة (/api/v1/auth/session) والحصص اليومية (20/50) واكتشاف النماذج المجانية ($0 فقط).
 * - يدعم لوحة المالك عبر رمز إدخال فوري في الذاكرة فقط دون تخزينه داخل APK.
 */
class SiprexBackendClient(
    private val context: Context? = null,
    private val baseUrlProvider: () -> String = {
        val fromPrefs = context?.let { SessionPreferences.loadBackendBaseUrl(it) }.orEmpty()
        fromPrefs.ifBlank { BuildConfig.OPENROUTER_PROXY_URL.trim() }
    },
    private val appCheckTokenProvider: suspend () -> String? = ::defaultAppCheckToken,
    private val client: OkHttpClient = defaultClient()
) {
    @Volatile
    private var inMemoryDeviceId: String = ""

    @Volatile
    private var inMemorySessionToken: String = ""

    fun resolveBaseRootUrl(): String? {
        val raw = baseUrlProvider().trim()
        if (raw.isEmpty()) return null
        // Security check: never allow raw API secrets inside backend URL
        if (raw.contains("sk-or-") || raw.contains("AIza")) return null
        val normalized = raw
            .removeSuffix("/api/v1/chat/completions")
            .removeSuffix("/api/v1/ai/solve")
            .removeSuffix("/api/v1/status")
            .removeSuffix("/")
        val valid = normalized.startsWith("https://") ||
            normalized.startsWith("http://127.0.0.1") ||
            normalized.startsWith("http://localhost") ||
            normalized.startsWith("http://10.0.2.2")
        return if (valid) normalized else null
    }

    fun isConfigured(): Boolean = resolveBaseRootUrl() != null

    internal fun resolveOrCreateDeviceId(): String {
        if (inMemoryDeviceId.isNotBlank()) return inMemoryDeviceId
        val fromPrefs = context?.let { SessionPreferences.loadOrCreateDeviceInstallId(it) }
        val resolved = fromPrefs?.takeIf { it.isNotBlank() } ?: "dev-${UUID.randomUUID()}"
        inMemoryDeviceId = resolved
        return resolved
    }

    private fun getCachedSessionToken(): String? {
        if (inMemorySessionToken.isNotBlank()) return inMemorySessionToken
        val fromPrefs = context?.let { SessionPreferences.loadDeviceSessionToken(it) }
        if (!fromPrefs.isNullOrBlank()) {
            inMemorySessionToken = fromPrefs
            return fromPrefs
        }
        return null
    }

    private fun saveSessionToken(token: String) {
        inMemorySessionToken = token
        context?.let { SessionPreferences.saveDeviceSessionToken(it, token) }
    }

    suspend fun ensureSessionToken(forceRefresh: Boolean = false, timeoutMs: Long = 8_000L): String? {
        val root = resolveBaseRootUrl() ?: return null
        if (!forceRefresh) {
            getCachedSessionToken()?.let { return it }
        }
        val deviceId = resolveOrCreateDeviceId()
        return withContext(Dispatchers.IO) {
            try {
                val payload = JSONObject().apply {
                    put("deviceId", deviceId)
                    put("appInstallHash", "siprex_android_client")
                }.toString()
                val req = Request.Builder()
                    .url("$root/api/v1/auth/session")
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("X-Siprex-Device-Id", deviceId)
                    .build()
                timedClient(timeoutMs).newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        Log.w(BACKEND_TAG, "Session handshake returned HTTP ${res.code}")
                        return@withContext null
                    }
                    val json = JSONObject(raw)
                    val token = json.optString("sessionToken", "").trim()
                    if (token.isNotBlank()) {
                        saveSessionToken(token)
                        token
                    } else null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(BACKEND_TAG, "Session handshake failed: ${OpenRouterProvider.redactSecrets(e.message.orEmpty())}")
                null
            }
        }
    }

    suspend fun fetchStatus(timeoutMs: Long = 8_000L): CloudBackendStatusResponse {
        val root = resolveBaseRootUrl() ?: return CloudBackendStatusResponse(
            ok = false,
            configured = false,
            errorMessage = "عنوان الخادم المجاني (Backend URL) غير مُعدّ بعد"
        )
        return withContext(Dispatchers.IO) {
            val sessionToken = ensureSessionToken(timeoutMs = timeoutMs)
            val appCheck = runCatching { appCheckTokenProvider() }.getOrNull()
            val reqBuilder = Request.Builder()
                .url("$root/api/v1/status")
                .get()
                .header("Accept", "application/json")
                .header("X-Siprex-Device-Id", resolveOrCreateDeviceId())
            if (!sessionToken.isNullOrBlank()) reqBuilder.header("X-Siprex-Session", sessionToken)
            if (!appCheck.isNullOrBlank()) reqBuilder.header("X-Firebase-AppCheck", appCheck)

            try {
                timedClient(timeoutMs).newCall(reqBuilder.build()).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    if (res.code == 401 && sessionToken != null) {
                        // Refresh expired session once
                        val fresh = ensureSessionToken(forceRefresh = true, timeoutMs = timeoutMs)
                        if (!fresh.isNullOrBlank()) {
                            return@use fetchStatusWithToken(root, fresh, appCheck, timeoutMs)
                        }
                    }
                    parseStatusJson(raw, res.code)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CloudBackendStatusResponse(
                    ok = false,
                    configured = true,
                    errorMessage = OpenRouterProvider.redactSecrets(e.message ?: "تعذّر الاتصال بالخادم")
                )
            }
        }
    }

    private fun fetchStatusWithToken(
        root: String,
        token: String,
        appCheck: String?,
        timeoutMs: Long
    ): CloudBackendStatusResponse {
        val reqBuilder = Request.Builder()
            .url("$root/api/v1/status")
            .get()
            .header("Accept", "application/json")
            .header("X-Siprex-Device-Id", resolveOrCreateDeviceId())
            .header("X-Siprex-Session", token)
        if (!appCheck.isNullOrBlank()) reqBuilder.header("X-Firebase-AppCheck", appCheck)
        timedClient(timeoutMs).newCall(reqBuilder.build()).execute().use { res ->
            return parseStatusJson(res.body?.string().orEmpty(), res.code)
        }
    }

    suspend fun fetchVerifiedFreeModels(forceRefresh: Boolean = false, timeoutMs: Long = 10_000L): List<ModelMetadata> {
        val root = resolveBaseRootUrl() ?: return emptyList()
        return withContext(Dispatchers.IO) {
            val sessionToken = ensureSessionToken(timeoutMs = timeoutMs)
            val appCheck = runCatching { appCheckTokenProvider() }.getOrNull()
            val url = if (forceRefresh) "$root/api/v1/models?refresh=true" else "$root/api/v1/models"
            val reqBuilder = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .header("X-Siprex-Device-Id", resolveOrCreateDeviceId())
            if (!sessionToken.isNullOrBlank()) reqBuilder.header("X-Siprex-Session", sessionToken)
            if (!appCheck.isNullOrBlank()) reqBuilder.header("X-Firebase-AppCheck", appCheck)
            try {
                timedClient(timeoutMs).newCall(reqBuilder.build()).execute().use { res ->
                    if (!res.isSuccessful) return@use emptyList()
                    val json = JSONObject(res.body?.string().orEmpty())
                    parseModelsArray(json.optJSONArray("models"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    suspend fun solveViaCloud(
        request: ProviderCompletionRequest,
        timeoutMs: Long = 18_000L
    ): ProviderCompletionResponse {
        val root = resolveBaseRootUrl() ?: return ProviderCompletionResponse(
            ok = false,
            providerId = "cloud_backend",
            modelId = request.modelId,
            error = AiProviderError.BackendNotConfigured("عنوان الخادم الخلفي غير مُعدّ")
        )
        return withContext(Dispatchers.IO) {
            val sessionToken = ensureSessionToken(timeoutMs = timeoutMs)
            val appCheck = runCatching { appCheckTokenProvider() }.getOrNull()
            val idempotencyKey = request.idempotencyKey?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
            val payload = JSONObject().apply {
                if (request.modelId.isNotBlank()) put("model", request.modelId)
                put("stream", false)
                put("freeOnly", true)
                put("allowPaidFallback", false)
                put("max_tokens", request.maxTokens)
                put("temperature", request.temperature)
                put("taskCategory", request.taskCategory.name)
                put("requiresImage", request.requiresImage || !request.multimodalImageDataUrl.isNullOrBlank())
                put("messages", buildMessagesArray(request.messages, request.multimodalImageDataUrl))
            }.toString().replace("\\/", "/")

            val reqBuilder = Request.Builder()
                .url("$root/api/v1/ai/solve")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .header("X-Siprex-Device-Id", resolveOrCreateDeviceId())
            if (!sessionToken.isNullOrBlank()) reqBuilder.header("X-Siprex-Session", sessionToken)
            if (!appCheck.isNullOrBlank()) reqBuilder.header("X-Firebase-AppCheck", appCheck)

            try {
                val startedNs = System.nanoTime()
                timedClient(timeoutMs).newCall(reqBuilder.build()).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    val latencyMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    val quota = parseQuotaObject(json?.optJSONObject("quota"))

                    if (!res.isSuccessful || json == null || !json.optBoolean("ok", false)) {
                        val retryAfter = OpenRouterProvider.parseRetryAfterMs(res.header("Retry-After"))
                        val errObj = json?.optJSONObject("error")
                        val errCode = errObj?.optString("code", "HTTP_${res.code}") ?: "HTTP_${res.code}"
                        val errMsg = OpenRouterProvider.redactSecrets(
                            errObj?.optString("message", "").orEmpty().ifBlank { "HTTP ${res.code}" }
                        )
                        val classified = AIErrorClassifier.classifyHttpStatus(
                            statusCode = res.code,
                            retryAfterMs = retryAfter,
                            errorCode = errCode,
                            detail = errMsg
                        )
                        return@use ProviderCompletionResponse(
                            ok = false,
                            providerId = json?.optString("provider", "cloud_backend") ?: "cloud_backend",
                            modelId = request.modelId,
                            latencyMs = latencyMs,
                            error = classified,
                            quotaSnapshot = quota
                        )
                    }

                    val content = json.optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content", "")
                        ?.trim()
                        .orEmpty()
                    val usageObj = json.optJSONObject("usage")
                    val usage = OpenRouterUsage(
                        promptTokens = usageObj?.optInt("prompt_tokens", 0) ?: 0,
                        completionTokens = usageObj?.optInt("completion_tokens", 0) ?: 0,
                        totalTokens = usageObj?.optInt("total_tokens", 0) ?: 0,
                        costUsd = 0.0
                    )
                    ProviderCompletionResponse(
                        ok = content.isNotEmpty(),
                        providerId = json.optString("provider", "cloud_backend"),
                        modelId = json.optString("model", request.modelId),
                        content = content,
                        latencyMs = json.optLong("latency_ms", latencyMs).coerceAtLeast(latencyMs),
                        usage = usage,
                        error = if (content.isEmpty()) AiProviderError.ServerError(502, "Empty response content") else null,
                        priceVerifiedZero = json.optBoolean("priceVerifiedZero", true),
                        executionDisclosure = CodeExecutionDisclosure(
                            generated = true,
                            reviewed = true,
                            staticallyAnalyzed = true,
                            compiled = false,
                            executed = false,
                            disclosureMessage = "تم التوليد سحابياً عبر نموذج مجاني مُتحقق ($0) ومراجعته سكونياً دون تشغيل فعلي."
                        ),
                        quotaSnapshot = quota,
                        routingMode = json.optString("routingMode", "SINGLE_ROUTE")
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                ProviderCompletionResponse(
                    ok = false,
                    providerId = "cloud_backend",
                    modelId = request.modelId,
                    error = AiProviderError.NetworkError(OpenRouterProvider.redactSecrets(e.message.orEmpty()))
                )
            } catch (e: Exception) {
                ProviderCompletionResponse(
                    ok = false,
                    providerId = "cloud_backend",
                    modelId = request.modelId,
                    error = AIErrorClassifier.classifyBlocking(e)
                )
            }
        }
    }

    suspend fun fetchOwnerDashboard(
        ownerToken: String,
        forceRefresh: Boolean = false,
        timeoutMs: Long = 10_000L
    ): OwnerDashboardSnapshot {
        val root = resolveBaseRootUrl() ?: return OwnerDashboardSnapshot(
            ok = false,
            errorMessage = "عنوان الخادم الخلفي غير مُعدّ"
        )
        if (ownerToken.isBlank()) {
            return OwnerDashboardSnapshot(ok = false, errorMessage = "أدخل رمز المالك (OWNER_ADMIN_TOKEN)")
        }
        return withContext(Dispatchers.IO) {
            val url = if (forceRefresh) {
                "$root/api/v1/owner/dashboard?refresh=true"
            } else {
                "$root/api/v1/owner/dashboard"
            }
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .header("X-Siprex-Owner-Token", ownerToken.trim())
                .build()
            try {
                timedClient(timeoutMs).newCall(req).execute().use { res ->
                    parseOwnerDashboardJson(res.body?.string().orEmpty(), res.code)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                OwnerDashboardSnapshot(
                    ok = false,
                    errorMessage = OpenRouterProvider.redactSecrets(e.message ?: "فشل تحميل لوحة المالك")
                )
            }
        }
    }

    suspend fun toggleOwnerProvider(
        ownerToken: String,
        providerId: String,
        enabled: Boolean,
        timeoutMs: Long = 8_000L
    ): Pair<Boolean, String> {
        val root = resolveBaseRootUrl() ?: return false to "عنوان الخادم غير مُعدّ"
        if (ownerToken.isBlank()) return false to "رمز المالك مطلوب"
        return withContext(Dispatchers.IO) {
            val body = JSONObject().apply {
                put("providerId", providerId)
                put("enabled", enabled)
            }.toString()
            val req = Request.Builder()
                .url("$root/api/v1/owner/providers/toggle")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .header("Content-Type", "application/json")
                .header("X-Siprex-Owner-Token", ownerToken.trim())
                .build()
            try {
                timedClient(timeoutMs).newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    if (res.isSuccessful && json?.optBoolean("ok", false) == true) {
                        true to "تم تحديث حالة المزوّد بنجاح"
                    } else {
                        val msg = json?.optJSONObject("error")?.optString("message").orEmpty()
                        false to OpenRouterProvider.redactSecrets(msg.ifBlank { "HTTP ${res.code}" })
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to OpenRouterProvider.redactSecrets(e.message ?: "خطأ في التحديث")
            }
        }
    }

    private fun timedClient(timeoutMs: Long): OkHttpClient = client.newBuilder()
        .callTimeout(timeoutMs.coerceAtLeast(3_000L), TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs.coerceAtLeast(3_000L), TimeUnit.MILLISECONDS)
        .build()

    private fun buildMessagesArray(
        messages: List<OpenRouterMessage>,
        multimodalImageDataUrl: String?
    ): JSONArray {
        val arr = JSONArray()
        messages.forEachIndexed { idx, msg ->
            val obj = JSONObject()
            obj.put("role", msg.role)
            if (!multimodalImageDataUrl.isNullOrBlank() && idx == messages.lastIndex && msg.role == "user") {
                val parts = JSONArray()
                parts.put(JSONObject().apply {
                    put("type", "text")
                    put("text", msg.content)
                })
                parts.put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply { put("url", multimodalImageDataUrl) })
                })
                obj.put("content", parts)
            } else {
                obj.put("content", msg.content)
            }
            arr.put(obj)
        }
        return arr
    }

    internal fun parseStatusJson(raw: String, httpCode: Int): CloudBackendStatusResponse {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: return CloudBackendStatusResponse(ok = false, configured = true, errorMessage = "استجابة غير صالحة ($httpCode)")
        if (httpCode >= 400 || !json.optBoolean("ok", false)) {
            val msg = json.optJSONObject("error")?.optString("message").orEmpty().ifBlank { "HTTP $httpCode" }
            return CloudBackendStatusResponse(
                ok = false,
                configured = true,
                errorMessage = OpenRouterProvider.redactSecrets(msg)
            )
        }
        val providers = mutableListOf<ProviderRuntimeStatus>()
        val arr = json.optJSONArray("providers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                providers.add(parseProviderStatus(item))
            }
        }
        return CloudBackendStatusResponse(
            ok = true,
            freeOnly = json.optBoolean("freeOnly", true),
            paidFallbackAllowed = json.optBoolean("paidFallbackAllowed", false),
            billingEnabled = json.optBoolean("billingEnabled", false),
            configured = json.optBoolean("configured", false),
            quota = parseQuotaObject(json.optJSONObject("quota")),
            providers = providers
        )
    }

    internal fun parseOwnerDashboardJson(raw: String, httpCode: Int): OwnerDashboardSnapshot {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: return OwnerDashboardSnapshot(ok = false, errorMessage = "استجابة غير صالحة ($httpCode)")
        if (httpCode >= 400 || !json.optBoolean("ok", false)) {
            val msg = json.optJSONObject("error")?.optString("message").orEmpty().ifBlank { "HTTP $httpCode" }
            return OwnerDashboardSnapshot(ok = false, errorMessage = OpenRouterProvider.redactSecrets(msg))
        }
        val policy = json.optJSONObject("policy")
        val usage = json.optJSONObject("usage")
        val reqByProvider = mutableMapOf<String, Int>()
        val reqMapObj = usage?.optJSONObject("requestsByProvider")
        reqMapObj?.keys()?.forEach { k ->
            reqByProvider[k] = reqMapObj.optInt(k, 0)
        }

        val providers = mutableListOf<ProviderRuntimeStatus>()
        val models = mutableListOf<ModelMetadata>()
        val pArr = json.optJSONArray("providers")
        if (pArr != null) {
            for (i in 0 until pArr.length()) {
                val pObj = pArr.optJSONObject(i) ?: continue
                val pId = pObj.optString("providerId", "")
                val suspendedUntil = pObj.optLong("suspendedUntilMs", 0L)
                val healthStr = pObj.optString("healthStatus", "STANDBY")
                providers.add(
                    ProviderRuntimeStatus(
                        providerId = pId,
                        displayName = pObj.optString("displayName", pId),
                        configured = pObj.optBoolean("configured", false),
                        enabled = pObj.optBoolean("enabledByOwner", true),
                        healthy = pObj.optBoolean("configured", false) && !healthStr.equals("CIRCUIT_OPEN", true) && !healthStr.equals("SUSPENDED", true),
                        verifiedFreeModelsCount = pObj.optInt("verifiedFreeModelCount", 0),
                        statusMessage = pObj.optString("refreshError", "").ifBlank { healthStr },
                        lastCatalogRefreshAt = pObj.optLong("lastCatalogRefreshAt", 0L).takeIf { it > 0L },
                        lastPricingVerifiedAt = pObj.optLong("lastPricingVerifiedAt", 0L).takeIf { it > 0L },
                        suspendedUntilMs = suspendedUntil
                    )
                )
                models.addAll(parseModelsArray(pObj.optJSONArray("verifiedFreeModels"), fallbackProviderId = pId))
            }
        }

        val recentErrors = mutableListOf<OwnerRecentError>()
        val errArr = json.optJSONArray("recentErrors")
        if (errArr != null) {
            for (i in 0 until errArr.length()) {
                val e = errArr.optJSONObject(i) ?: continue
                recentErrors.add(
                    OwnerRecentError(
                        timestampMs = e.optLong("ts", 0L),
                        providerId = e.optString("providerId", ""),
                        errorCode = e.optString("code", "ERR"),
                        message = OpenRouterProvider.redactSecrets(e.optString("message", ""))
                    )
                )
            }
        }

        return OwnerDashboardSnapshot(
            ok = true,
            freeOnly = policy?.optBoolean("freeOnly", true) ?: true,
            paidFallbackAllowed = policy?.optBoolean("paidFallbackAllowed", false) ?: false,
            billingEnabled = policy?.optBoolean("billingEnabled", false) ?: false,
            normalDailyLimit = policy?.optInt("normalDailyLimitPerUser", 20) ?: 20,
            maxDailyLimit = policy?.optInt("maxDailyLimitPerUser", 50) ?: 50,
            globalDailyRequestCap = policy?.optInt("globalDailyRequestCap", 50_000) ?: 50_000,
            utcDate = usage?.optString("utcDate", "").orEmpty(),
            globalRequestsToday = usage?.optInt("globalRequestsToday", 0) ?: 0,
            globalSuccessesToday = usage?.optInt("globalSuccessesToday", 0) ?: 0,
            globalTokensToday = usage?.optLong("globalTokensToday", 0L) ?: 0L,
            requestsByProvider = reqByProvider,
            providers = providers,
            verifiedFreeModels = models,
            recentErrors = recentErrors
        )
    }

    private fun parseProviderStatus(obj: JSONObject): ProviderRuntimeStatus {
        val id = obj.optString("providerId", "")
        val configured = obj.optBoolean("configured", false)
        val enabled = obj.optBoolean("enabledByOwner", obj.optBoolean("enabled", true))
        val healthy = obj.optBoolean("healthy", configured)
        val count = obj.optInt("verifiedFreeModelCount", obj.optInt("verifiedFreeModelsCount", 0))
        return ProviderRuntimeStatus(
            providerId = id,
            displayName = obj.optString("displayName", id),
            configured = configured,
            enabled = enabled,
            healthy = healthy,
            verifiedFreeModelsCount = count,
            statusMessage = obj.optString("statusMessage", ""),
            lastCatalogRefreshAt = obj.optLong("lastCatalogRefreshAt", 0L).takeIf { it > 0L },
            lastPricingVerifiedAt = obj.optLong("lastPricingVerifiedAt", 0L).takeIf { it > 0L }
        )
    }

    private fun parseQuotaObject(obj: JSONObject?): QuotaStatusSnapshot? {
        obj ?: return null
        return QuotaStatusSnapshot(
            usedToday = obj.optInt("usedToday", 0),
            normalAllowance = obj.optInt("normalAllowance", 20),
            maxAllowance = obj.optInt("maxAllowance", 50),
            remainingNormalAllowance = obj.optInt("remainingNormalAllowance", 20),
            remainingMaxAllowance = obj.optInt("remainingMaxAllowance", 50),
            softWarningActive = obj.optBoolean("softWarningActive", false),
            hardBlocked = obj.optBoolean("hardBlocked", false),
            resetsAtUtcIso = obj.optString("resetsAtUtcIso", ""),
            warningMessage = obj.optString("warningMessage", "").takeIf { it.isNotBlank() && it != "null" }
        )
    }

    private fun parseModelsArray(arr: JSONArray?, fallbackProviderId: String = ""): List<ModelMetadata> {
        arr ?: return emptyList()
        val list = mutableListOf<ModelMetadata>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val caps = mutableListOf<CapabilityCategory>()
            val cArr = m.optJSONArray("capabilities")
            if (cArr != null) {
                for (j in 0 until cArr.length()) {
                    caps.add(CapabilityCategory.fromBackendName(cArr.optString(j)))
                }
            }
            val inMods = mutableListOf<String>()
            m.optJSONArray("inputModalities")?.let { a ->
                for (j in 0 until a.length()) inMods.add(a.optString(j))
            }
            val outMods = mutableListOf<String>()
            m.optJSONArray("outputModalities")?.let { a ->
                for (j in 0 until a.length()) outMods.add(a.optString(j))
            }
            list.add(
                ModelMetadata(
                    id = m.optString("id", ""),
                    name = m.optString("name", m.optString("id", "")),
                    providerId = m.optString("providerId", fallbackProviderId),
                    capabilities = caps,
                    contextLength = m.optInt("contextLength", 4096),
                    inputModalities = if (inMods.isEmpty()) listOf("text") else inMods,
                    outputModalities = if (outMods.isEmpty()) listOf("text") else outMods,
                    supportsTools = m.optBoolean("supportsTools", false),
                    supportsStructuredOutputs = m.optBoolean("supportsStructuredOutputs", false),
                    available = true,
                    priceVerifiedZero = m.optBoolean("priceVerifiedZero", false),
                    lastVerifiedAt = m.optLong("lastVerifiedAt", 0L).takeIf { it > 0L }
                )
            )
        }
        return list
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        private suspend fun defaultAppCheckToken(): String? = try {
            FirebaseAppCheck.getInstance().getAppCheckToken(false).await().token
        } catch (_: Exception) {
            null
        }
    }
}
