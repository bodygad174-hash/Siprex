package com.example.ai

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import com.google.firebase.appcheck.FirebaseAppCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

private const val OPENROUTER_TAG = "OpenRouterProvider"

interface OpenRouterTransport {
    suspend fun chatCompletion(
        request: OpenRouterChatRequest,
        multimodalImageDataUrl: String? = null,
        timeoutMs: Long = 16_000L
    ): OpenRouterChatResponse
}

data class BackendCreditsStatus(
    val ok: Boolean,
    val configured: Boolean,
    val keyValid: Boolean?,
    val hasCredits: Boolean?,
    val limitRemainingUsd: Double? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

/**
 * عميل آمن للتواصل مع خادم الوكيل (Backend Proxy) الخاص بـ OpenRouter:
 * - ممنوع تخزين أو إرسال أي مفتاح OpenRouter API Key من APK أو Kotlin.
 * - يرسل الطلبات فقط عبر OPENROUTER_PROXY_URL مع X-Firebase-AppCheck.
 * - يعرض ويسجل أكواد HTTP الحقيقية (401/402/429/502/...) مع إخفاء أي مفاتيح أو أسرار.
 */
class OpenRouterProvider(
    private val proxyUrlProvider: () -> String = { BuildConfig.OPENROUTER_PROXY_URL.trim() },
    private val appCheckTokenProvider: suspend () -> String? = ::defaultAppCheckToken,
    private val client: OkHttpClient = defaultOkHttpClient()
) : OpenRouterTransport {

    private fun isProxyUrlValid(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.contains("sk-or-")) return false
        return trimmed.startsWith("https://") ||
            trimmed.startsWith("http://127.0.0.1") ||
            trimmed.startsWith("http://localhost")
    }

    internal fun resolveProxyEndpointUrl(): String? {
        val proxyUrl = proxyUrlProvider().trim()
        return if (isProxyUrlValid(proxyUrl)) proxyUrl else null
    }

    internal fun resolveCreditsStatusUrl(): String? {
        val chatUrl = resolveProxyEndpointUrl() ?: return null
        return when {
            chatUrl.endsWith("/api/v1/chat/completions") ->
                chatUrl.removeSuffix("/api/v1/chat/completions") + "/api/v1/credits"
            chatUrl.endsWith("/") -> chatUrl + "api/v1/credits"
            else -> "$chatUrl/api/v1/credits"
        }
    }

    fun isConfigured(): Boolean = resolveProxyEndpointUrl() != null

    suspend fun fetchBackendCreditsStatus(timeoutMs: Long = 8_000L): BackendCreditsStatus? {
        val creditsUrl = resolveCreditsStatusUrl() ?: return null
        val appCheckToken = try {
            appCheckTokenProvider()
        } catch (_: Exception) {
            null
        }
        return withContext(Dispatchers.IO) {
            val callClient = client.newBuilder()
                .callTimeout(timeoutMs.coerceAtLeast(3_000L), TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs.coerceAtLeast(3_000L), TimeUnit.MILLISECONDS)
                .build()
            val reqBuilder = Request.Builder()
                .url(creditsUrl)
                .get()
                .header("Accept", "application/json")
            if (!appCheckToken.isNullOrBlank()) {
                reqBuilder.header("X-Firebase-AppCheck", appCheckToken)
            }
            try {
                callClient.newCall(reqBuilder.build()).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    if (!res.isSuccessful || json == null) {
                        val (errCode, errMsg) = extractErrorDetails(raw, res.code)
                        return@use BackendCreditsStatus(
                            ok = false,
                            configured = errCode != "OPENROUTER_KEY_NOT_CONFIGURED",
                            keyValid = if (res.code == 401) false else null,
                            hasCredits = if (res.code == 402) false else null,
                            errorCode = errCode,
                            errorMessage = redactSecrets(errMsg)
                        )
                    }
                    val limitRemaining = if (json.has("limitRemainingUsd") && !json.isNull("limitRemainingUsd")) {
                        json.optDouble("limitRemainingUsd")
                    } else null
                    BackendCreditsStatus(
                        ok = json.optBoolean("ok", false),
                        configured = json.optBoolean("configured", false),
                        keyValid = if (json.has("keyValid") && !json.isNull("keyValid")) json.optBoolean("keyValid") else null,
                        hasCredits = if (json.has("hasCredits") && !json.isNull("hasCredits")) json.optBoolean("hasCredits") else null,
                        limitRemainingUsd = limitRemaining,
                        errorCode = json.optJSONObject("error")?.optString("code")?.takeIf { it.isNotBlank() },
                        errorMessage = redactSecrets(json.optJSONObject("error")?.optString("message").orEmpty()).takeIf { it.isNotBlank() }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                BackendCreditsStatus(
                    ok = false,
                    configured = true,
                    keyValid = null,
                    hasCredits = null,
                    errorCode = "CONNECTION_FAILED",
                    errorMessage = redactSecrets(e.message.orEmpty())
                )
            }
        }
    }

    override suspend fun chatCompletion(
        request: OpenRouterChatRequest,
        multimodalImageDataUrl: String?,
        timeoutMs: Long
    ): OpenRouterChatResponse {
        val proxyUrl = resolveProxyEndpointUrl()
            ?: throw OpenRouterHttpException(
                statusCode = 503,
                errorCode = "proxy_not_configured",
                message = "proxy_not_configured: OPENROUTER_PROXY_URL is missing; OpenRouter keys must stay on the backend"
            )

        val payloadJson = buildRequestJson(request, multimodalImageDataUrl)
        var lastError: Exception? = null

        // إعادة محاولة محدودة لمرة واحدة فقط للأخطاء العابرة (5xx أو 429 بـ Retry-After قصير أو خطأ شبكة)
        // ممنوع تكرار الطلب عند 400 / 401 / 402 / 403 / 404 حتى لا نضيع المحاولات أو نخفي الخطأ
        for (attempt in 0..1) {
            val startedAtNs = System.nanoTime()
            try {
                val appCheckToken = try {
                    appCheckTokenProvider()
                } catch (_: Exception) {
                    null
                }
                val response = executeSingleHttpCall(
                    url = proxyUrl,
                    payload = payloadJson,
                    appCheckToken = appCheckToken,
                    timeoutMs = timeoutMs
                )
                val latencyMs = ((System.nanoTime() - startedAtNs) / 1_000_000L).coerceAtLeast(response.latencyMs)
                return response.copy(latencyMs = latencyMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OpenRouterHttpException) {
                lastError = e
                val shouldRetry = attempt == 0 && (
                    e.statusCode in 500..599 ||
                        (e.statusCode == 429 && (e.retryAfterMs ?: 0L) in 100L..3_000L)
                    )
                if (!shouldRetry) {
                    throw e
                }
                val waitMs = (e.retryAfterMs ?: 800L).coerceIn(250L, 3_000L)
                Log.w(OPENROUTER_TAG, "Transient OpenRouter proxy HTTP ${e.statusCode}; retrying once after ${waitMs}ms")
                delay(waitMs)
            } catch (e: java.io.IOException) {
                lastError = e
                if (attempt == 1) throw e
                Log.w(OPENROUTER_TAG, "Transient network error to OpenRouter proxy; retrying once")
                delay(600L)
            }
        }
        throw lastError ?: IllegalStateException("OpenRouter request failed")
    }

    private suspend fun executeSingleHttpCall(
        url: String,
        payload: String,
        appCheckToken: String?,
        timeoutMs: Long
    ): OpenRouterChatResponse = withContext(Dispatchers.IO) {
        val callClient = client.newBuilder()
            .callTimeout(timeoutMs.coerceAtLeast(3_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.coerceAtLeast(3_000L), TimeUnit.MILLISECONDS)
            .build()

        val reqBuilder = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")

        if (!appCheckToken.isNullOrBlank()) {
            reqBuilder.header("X-Firebase-AppCheck", appCheckToken)
        }

        callClient.newCall(reqBuilder.build()).execute().use { res ->
            val rawBody = res.body?.string().orEmpty()
            val retryAfterMs = parseRetryAfterMs(res.header("Retry-After"))
            val headerRequestId = res.header("X-Siprex-Request-Id").orEmpty()
            if (!res.isSuccessful) {
                val (errCode, errMsg) = extractErrorDetails(rawBody, res.code)
                throw OpenRouterHttpException(
                    statusCode = res.code,
                    retryAfterMs = retryAfterMs,
                    errorCode = errCode,
                    message = "OpenRouter HTTP ${res.code} ($errCode): ${redactSecrets(errMsg)}"
                )
            }
            parseSuccessResponse(rawBody, res.code, fallbackRequestId = headerRequestId)
        }
    }

    internal fun buildRequestJson(
        request: OpenRouterChatRequest,
        multimodalImageDataUrl: String?
    ): String {
        val root = JSONObject()
        root.put("model", request.model)
        root.put("stream", false)
        root.put("max_tokens", request.maxTokens)
        if (request.model != MODEL_OPENROUTER_GPT_ASTRA) {
            root.put("temperature", request.temperature)
        }

        val messagesArr = JSONArray()
        request.messages.forEachIndexed { idx, msg ->
            val msgObj = JSONObject()
            msgObj.put("role", msg.role)
            if (multimodalImageDataUrl != null && idx == request.messages.lastIndex && msg.role == "user") {
                val contentArr = JSONArray()
                contentArr.put(JSONObject().apply {
                    put("type", "text")
                    put("text", msg.content)
                })
                contentArr.put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply {
                        put("url", multimodalImageDataUrl)
                    })
                })
                msgObj.put("content", contentArr)
            } else {
                msgObj.put("content", msg.content)
            }
            messagesArr.put(msgObj)
        }
        root.put("messages", messagesArr)
        return root.toString().replace("\\/", "/")
    }

    internal fun parseSuccessResponse(
        rawBody: String,
        httpCode: Int,
        fallbackRequestId: String = ""
    ): OpenRouterChatResponse {
        val json = try {
            JSONObject(rawBody)
        } catch (_: Exception) {
            throw OpenRouterHttpException(
                statusCode = if (httpCode in 200..299) 502 else httpCode,
                errorCode = "INVALID_JSON",
                message = "OpenRouter proxy returned malformed JSON"
            )
        }

        val choices = json.optJSONArray("choices")
        val firstChoice = choices?.optJSONObject(0)
        val messageObj = firstChoice?.optJSONObject("message")
        val rawContentAny = messageObj?.opt("content")
        val content = when (rawContentAny) {
            is String -> rawContentAny.trim()
            is JSONArray -> buildString {
                for (i in 0 until rawContentAny.length()) {
                    val part = rawContentAny.optJSONObject(i)
                    val text = part?.optString("text", "")?.takeIf { it.isNotBlank() }
                        ?: rawContentAny.optString(i, "").takeIf { it.isNotBlank() }
                    if (!text.isNullOrBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(text.trim())
                    }
                }
            }.trim()
            else -> ""
        }
        if (content.isEmpty()) {
            throw OpenRouterHttpException(
                statusCode = 502,
                errorCode = "EMPTY_CONTENT",
                message = "OpenRouter response omitted choices[0].message.content"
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

        val reqId = json.optString("request_id", "").trim()
            .ifBlank { json.optString("id", "").trim() }
            .ifBlank { fallbackRequestId }

        return OpenRouterChatResponse(
            model = json.optString("model", "").trim(),
            content = content,
            usage = usage,
            latencyMs = json.optLong("latency_ms", 0L).coerceAtLeast(0L),
            requestId = reqId,
            provider = json.optString("provider", "openrouter").trim().ifBlank { "openrouter" },
            httpStatus = httpCode
        )
    }

    companion object {
        const val MODEL_OPENROUTER_HYDROGEN = "google/gemini-4-hydrogen"
        const val MODEL_OPENROUTER_GPT_ASTRA = "openai/gpt-6.3-astra"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SECRET_KEY_REGEX = Regex("sk-or-[a-zA-Z0-9_-]+")
        private val GOOGLE_KEY_REGEX = Regex("AIza[0-9A-Za-z_-]{20,}")
        private val BEARER_REGEX = Regex("Bearer\\s+[a-zA-Z0-9._-]+", RegexOption.IGNORE_CASE)
        private val OWNER_TOKEN_REGEX = Regex("(x-siprex-owner-token\\s*[:=]\\s*)([^\\s,;]+)", RegexOption.IGNORE_CASE)

        fun redactSecrets(raw: String): String {
            return raw
                .replace(SECRET_KEY_REGEX, "[REDACTED]")
                .replace(GOOGLE_KEY_REGEX, "[REDACTED]")
                .replace(BEARER_REGEX, "Bearer [REDACTED]")
                .replace(OWNER_TOKEN_REGEX, "$1[REDACTED]")
        }

        private fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        private suspend fun defaultAppCheckToken(): String? {
            return try {
                FirebaseAppCheck.getInstance().getAppCheckToken(false).await().token
            } catch (_: Exception) {
                null
            }
        }

        internal fun parseRetryAfterMs(headerValue: String?): Long? {
            val trimmed = headerValue?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            val seconds = trimmed.toLongOrNull() ?: return null
            return (seconds * 1000L).coerceIn(500L, 120_000L)
        }

        internal fun extractErrorDetails(rawBody: String, statusCode: Int): Pair<String, String> {
            return try {
                val json = JSONObject(rawBody)
                val err = json.optJSONObject("error")
                val code = err?.optString("code", "HTTP_$statusCode").orEmpty().ifBlank { "HTTP_$statusCode" }
                val msg = redactSecrets(err?.optString("message", "").orEmpty().ifBlank { "HTTP $statusCode" })
                code to msg
            } catch (_: Exception) {
                "HTTP_$statusCode" to "HTTP $statusCode"
            }
        }

        suspend fun bitmapToJpegDataUrl(bitmap: Bitmap, quality: Int = 78): String = withContext(Dispatchers.Default) {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 95), out)
            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$b64"
        }
    }
}
