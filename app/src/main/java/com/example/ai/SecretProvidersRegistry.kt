package com.example.ai

import android.util.Log
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

private const val DIRECT_PROVIDER_TAG = "SecretProviders"

data class DirectProviderDescriptor(
    val id: String,
    val displayNameArabic: String,
    val providerKind: ProviderKind,
    val baseUrl: String,
    val apiKey: String,
    val visionModel: String,
    val textModel: String
)

interface DirectFallbackTransport {
    suspend fun chatCompletion(
        descriptor: DirectProviderDescriptor,
        request: OpenRouterChatRequest,
        multimodalImageDataUrl: String? = null,
        timeoutMs: Long = 16_000L
    ): OpenRouterChatResponse
}

/**
 * سجل المزوّدين وحالة الذكاء الاصطناعي الحية في Siprex:
 * - لا يخزّن أي مفتاح OpenRouter داخل التطبيق أو BuildConfig.
 * - يتحقق فقط من عنوان الخادم الوسيط الآمن OPENROUTER_PROXY_URL ويترجم حالة التشغيل الحقيقية للواجهة.
 */
object SecretProvidersRegistry {
    const val URL_OPENAI_CHAT = "https://api.openai.com/v1/chat/completions"
    const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"

    internal fun isRealSecretValue(raw: String?): Boolean {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return false
        if (v.equals("UNCONFIGURED", ignoreCase = true)) return false
        if (v.startsWith("YOUR_", ignoreCase = true)) return false
        return true
    }

    fun isOpenRouterProxyConfigured(proxyUrl: String = BuildConfig.OPENROUTER_PROXY_URL): Boolean {
        val trimmed = proxyUrl.trim()
        if (trimmed.contains("sk-or-")) return false
        return trimmed.startsWith("https://") ||
            trimmed.startsWith("http://127.0.0.1") ||
            trimmed.startsWith("http://localhost")
    }

    fun discoverConfiguredDirectProviders(): List<DirectProviderDescriptor> = emptyList()

    /**
     * ملخص آمن يعتمد على جاهزية الخادم الوسيط والحالة التشغيلية الحقيقية للنماذج بدون إظهار أي مفاتيح.
     */
    fun describeActiveProvidersSummaryArabic(
        openRouterProxyUrl: String = BuildConfig.OPENROUTER_PROXY_URL,
        orchestratorStatus: OrchestratorStatus? = null
    ): String {
        val proxyConfigured = isOpenRouterProxyConfigured(openRouterProxyUrl) ||
            (orchestratorStatus?.openRouterConfigured == true)

        if (orchestratorStatus == null) {
            return if (proxyConfigured) {
                "Gemini الأساسي: يعمل • OpenRouter (Proxy): متاح (مجاني $0 فقط)"
            } else {
                "النظام المجاني ($0): أضف عنوان الخادم الخلفي أو نزّل الذكاء المحلي"
            }
        }

        if (orchestratorStatus.routingMode == RoutingMode.ZERO_COST_SMART_SINGLE &&
            (orchestratorStatus.quotaSnapshot != null ||
                orchestratorStatus.activeModelId.isNotBlank() ||
                orchestratorStatus.offlineStatusSummary.isNotBlank())
        ) {
            val cloudText = if (orchestratorStatus.cloudAvailable) {
                val modelTag = orchestratorStatus.activeModelId.takeIf { it.isNotBlank() } ?: "توجيه ذكي"
                "السحابة المجانية ($0): متاحة ($modelTag)"
            } else {
                "السحابة المجانية: غير متاحة حالياً"
            }
            val quotaText = orchestratorStatus.quotaSnapshot?.let { q ->
                "الحصة اليومية: ${q.usedToday}/${q.maxAllowance} (الطبيعي ${q.normalAllowance})"
            }.orEmpty()
            val offlineText = if (orchestratorStatus.offlineAvailable) {
                "المحلي: جاهز (${orchestratorStatus.offlineStatusSummary.ifBlank { "GGUF" }})"
            } else {
                "المحلي: غير منزّل"
            }
            return listOf(cloudText, quotaText, offlineText)
                .filter { it.isNotBlank() }
                .joinToString(" • ")
        }

        val primaryLabel = when (orchestratorStatus.primaryHealthState) {
            PrimaryHealthState.HEALTHY -> "Gemini الأساسي: يعمل"
            PrimaryHealthState.COOLDOWN -> "Gemini الأساسي: تبريد مؤقت"
            PrimaryHealthState.PROBING -> "Gemini الأساسي: يختبر العودة"
        }

        val openRouterLabel = when (orchestratorStatus.openRouterHealthState) {
            OpenRouterHealthState.UNCONFIGURED ->
                if (proxyConfigured) "OpenRouter: متاح (Proxy)" else "OpenRouter: غير مُعدّ"
            OpenRouterHealthState.STANDBY -> "OpenRouter: متاح (Proxy)"
            OpenRouterHealthState.PARALLEL_ACTIVE -> "التشغيل المتوازي: نجح (Hydrogen + Astra)"
            OpenRouterHealthState.PARTIAL_SUCCESS -> "OpenRouter: نجح جزئياً (أحد الموديلين)"
            OpenRouterHealthState.INSUFFICIENT_CREDITS -> "OpenRouter: نقص الرصيد (HTTP 402)"
            OpenRouterHealthState.UNAUTHORIZED -> "OpenRouter: فشل مصادقة المفتاح (401)"
            OpenRouterHealthState.FORBIDDEN -> "OpenRouter: مرفوض أو بلغ الحد (403)"
            OpenRouterHealthState.RATE_LIMITED -> "OpenRouter: حد المعدل المؤقت (429)"
            OpenRouterHealthState.CONNECTION_ERROR -> "OpenRouter: فشل الاتصال بالخادم"
            OpenRouterHealthState.VERIFICATION_FAILED -> "التحقق: فشل التحقق من صحة الإجابة"
            OpenRouterHealthState.FAILED -> "OpenRouter: تعذّر التشغيل الاحتياطي"
        }

        val modelsDetail = buildModelsHealthLabelArabic(orchestratorStatus)
        return if (modelsDetail.isNotBlank()) {
            "$primaryLabel • $openRouterLabel\n$modelsDetail"
        } else {
            "$primaryLabel • $openRouterLabel"
        }
    }

    fun buildModelsHealthLabelArabic(status: OrchestratorStatus): String {
        if (status.hydrogenHealth == ModelHealthStatus.UNKNOWN &&
            status.astraHealth == ModelHealthStatus.UNKNOWN
        ) {
            return ""
        }
        fun fmtModel(name: String, health: ModelHealthStatus, httpCode: Int?): String {
            return when (health) {
                ModelHealthStatus.WORKING -> "$name: يعمل"
                ModelHealthStatus.FAILED -> if (httpCode != null && httpCode > 0) {
                    "$name: تعذّر ($httpCode)"
                } else {
                    "$name: تعذّر"
                }
                ModelHealthStatus.NOT_CONFIGURED -> "$name: غير مُعدّ"
                ModelHealthStatus.UNKNOWN -> "$name: لم يُختبر"
            }
        }
        val hText = fmtModel("Gemini 4 Hydrogen", status.hydrogenHealth, status.hydrogenLastHttpStatus)
        val aText = fmtModel("GPT-6.3 Astra", status.astraHealth, status.astraLastHttpStatus)
        val parallelTag = status.lastParallelReport?.let {
            if (it.parallelExecution) "توازي=مُثبت" else "توازي=غير مُثبت"
        }.orEmpty()
        return if (parallelTag.isNotBlank()) "$hText • $aText • $parallelTag" else "$hText • $aText"
    }
}

class DirectOpenAICompatibleClient(
    private val client: OkHttpClient = defaultClient()
) : DirectFallbackTransport {

    override suspend fun chatCompletion(
        descriptor: DirectProviderDescriptor,
        request: OpenRouterChatRequest,
        multimodalImageDataUrl: String?,
        timeoutMs: Long
    ): OpenRouterChatResponse {
        val payload = buildPayloadJson(request, multimodalImageDataUrl)
        var lastErr: Exception? = null

        for (attempt in 0..1) {
            val startedNs = System.nanoTime()
            try {
                val res = executeSingleCall(descriptor, payload, timeoutMs)
                val latency = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                return res.copy(latencyMs = latency)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OpenRouterHttpException) {
                lastErr = e
                val retryable = attempt == 0 && (
                    e.statusCode in 500..599 ||
                        (e.statusCode == 429 && (e.retryAfterMs ?: 0L) in 100L..3_000L)
                    )
                if (!retryable) throw e
                val waitMs = (e.retryAfterMs ?: 800L).coerceIn(250L, 3_000L)
                Log.w(DIRECT_PROVIDER_TAG, "${descriptor.id} transient HTTP ${e.statusCode}; retrying once after ${waitMs}ms")
                delay(waitMs)
            } catch (e: java.io.IOException) {
                lastErr = e
                if (attempt == 1) throw e
                delay(600L)
            }
        }
        throw lastErr ?: IllegalStateException("Direct provider request failed")
    }

    private suspend fun executeSingleCall(
        descriptor: DirectProviderDescriptor,
        payload: String,
        timeoutMs: Long
    ): OpenRouterChatResponse = withContext(Dispatchers.IO) {
        val callClient = client.newBuilder()
            .callTimeout(timeoutMs.coerceAtLeast(3_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.coerceAtLeast(3_000L), TimeUnit.MILLISECONDS)
            .build()

        val req = Request.Builder()
            .url(descriptor.baseUrl)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer ${descriptor.apiKey}")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .build()

        callClient.newCall(req).execute().use { res ->
            val rawBody = res.body?.string().orEmpty()
            val retryAfterMs = OpenRouterProvider.parseRetryAfterMs(res.header("Retry-After"))
            if (!res.isSuccessful) {
                val (code, msg) = OpenRouterProvider.extractErrorDetails(rawBody, res.code)
                throw OpenRouterHttpException(
                    statusCode = res.code,
                    retryAfterMs = retryAfterMs,
                    errorCode = code,
                    message = "${descriptor.id} HTTP ${res.code} ($code): ${OpenRouterProvider.redactSecrets(msg)}"
                )
            }
            parseResponse(rawBody, res.code, descriptor.textModel)
        }
    }

    internal fun buildPayloadJson(
        request: OpenRouterChatRequest,
        multimodalImageDataUrl: String?
    ): String {
        val root = JSONObject()
        root.put("model", request.model)
        root.put("stream", false)
        root.put("max_tokens", request.maxTokens)
        root.put("temperature", request.temperature)

        val messagesArr = JSONArray()
        request.messages.forEachIndexed { idx, msg ->
            val msgObj = JSONObject()
            msgObj.put("role", msg.role)
            if (multimodalImageDataUrl != null && idx == request.messages.lastIndex && msg.role == "user") {
                val parts = JSONArray()
                parts.put(JSONObject().apply {
                    put("type", "text")
                    put("text", msg.content)
                })
                parts.put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply {
                        put("url", multimodalImageDataUrl)
                    })
                })
                msgObj.put("content", parts)
            } else {
                msgObj.put("content", msg.content)
            }
            messagesArr.put(msgObj)
        }
        root.put("messages", messagesArr)
        return root.toString().replace("\\/", "/")
    }

    internal fun parseResponse(rawBody: String, httpCode: Int, fallbackModel: String): OpenRouterChatResponse {
        val json = try {
            JSONObject(rawBody)
        } catch (_: Exception) {
            throw OpenRouterHttpException(
                statusCode = if (httpCode in 200..299) 502 else httpCode,
                errorCode = "INVALID_JSON",
                message = "Direct provider returned malformed JSON"
            )
        }

        val choices = json.optJSONArray("choices")
        val content = choices?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "")
            ?.trim()
            .orEmpty()
        if (content.isEmpty()) {
            throw OpenRouterHttpException(
                statusCode = 502,
                errorCode = "EMPTY_CONTENT",
                message = "Direct provider returned empty message content"
            )
        }

        val usageObj = json.optJSONObject("usage")
        val usage = if (usageObj != null) {
            OpenRouterUsage(
                promptTokens = usageObj.optInt("prompt_tokens", 0),
                completionTokens = usageObj.optInt("completion_tokens", 0),
                totalTokens = usageObj.optInt("total_tokens", 0),
                costUsd = usageObj.optDouble("cost", 0.0).takeIf { !it.isNaN() } ?: 0.0
            )
        } else {
            OpenRouterUsage()
        }

        return OpenRouterChatResponse(
            model = json.optString("model", fallbackModel).trim().ifBlank { fallbackModel },
            content = content,
            usage = usage,
            provider = "openai_direct",
            httpStatus = httpCode
        )
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
