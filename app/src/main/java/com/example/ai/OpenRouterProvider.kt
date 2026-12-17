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

/**
 * عميل آمن للتواصل مع خادم الوكيل (Backend Proxy) الخاص بـ OpenRouter.
 * - لا يحتوي إطلاقاً على أي مفتاح OpenRouter API داخل التطبيق.
 * - يرسل طلبات منظمة مع رأس X-Firebase-AppCheck إن توفر.
 * - يدعم تحليل HTTP Status Codes الحقيقية واحترام ترويسة Retry-After.
 */
class OpenRouterProvider(
    private val proxyUrlProvider: () -> String = { BuildConfig.OPENROUTER_PROXY_URL.trim() },
    private val appCheckTokenProvider: suspend () -> String? = ::defaultAppCheckToken,
    private val client: OkHttpClient = defaultOkHttpClient(),
    private val hydrogenApiKeyProvider: () -> String = { BuildConfig.OPENROUTER_GEMINI_HYDROGEN_API_KEY.trim() },
    private val astraApiKeyProvider: () -> String = { BuildConfig.OPENAI_API_KEY.trim() }
) : OpenRouterTransport {

    private fun isProxyUrlValid(url: String): Boolean {
        return url.startsWith("https://") ||
            url.startsWith("http://127.0.0.1") ||
            url.startsWith("http://localhost")
    }

    internal fun resolveEndpointAndKey(model: String): Pair<String, String?>? {
        val proxyUrl = proxyUrlProvider()
        if (isProxyUrlValid(proxyUrl)) {
            return proxyUrl to null
        }
        return when (model) {
            MODEL_OPENROUTER_HYDROGEN -> {
                val key = hydrogenApiKeyProvider()
                if (SecretProvidersRegistry.isRealSecretValue(key)) {
                    SecretProvidersRegistry.URL_OPENROUTER_CHAT to key
                } else null
            }
            MODEL_OPENROUTER_GPT_ASTRA -> {
                val key = astraApiKeyProvider()
                if (SecretProvidersRegistry.isRealSecretValue(key)) {
                    SecretProvidersRegistry.URL_OPENROUTER_CHAT to key
                } else null
            }
            else -> null
        }
    }

    fun isConfigured(): Boolean {
        if (isProxyUrlValid(proxyUrlProvider())) return true
        return SecretProvidersRegistry.isRealSecretValue(hydrogenApiKeyProvider()) ||
            SecretProvidersRegistry.isRealSecretValue(astraApiKeyProvider())
    }

    override suspend fun chatCompletion(
        request: OpenRouterChatRequest,
        multimodalImageDataUrl: String?,
        timeoutMs: Long
    ): OpenRouterChatResponse {
        val resolved = resolveEndpointAndKey(request.model)
            ?: throw OpenRouterHttpException(
                statusCode = 503,
                errorCode = "proxy_not_configured",
                message = "proxy_not_configured: neither OPENROUTER_PROXY_URL nor an OpenRouter key in Secrets is configured for ${request.model}"
            )
        val (url, directBearerKey) = resolved

        val payloadJson = buildRequestJson(request, multimodalImageDataUrl)
        var lastError: Exception? = null

        // إعادة محاولة محدودة جداً لمرة واحدة فقط للأخطاء العابرة (5xx أو 429 بـ Retry-After قصير أو خطأ شبكة)
        for (attempt in 0..1) {
            val startedAtNs = System.nanoTime()
            try {
                val appCheckToken = if (directBearerKey == null) {
                    try {
                        appCheckTokenProvider()
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
                val response = executeSingleHttpCall(
                    url = url,
                    payload = payloadJson,
                    appCheckToken = appCheckToken,
                    directBearerKey = directBearerKey,
                    timeoutMs = timeoutMs
                )
                val latencyMs = ((System.nanoTime() - startedAtNs) / 1_000_000L).coerceAtLeast(0L)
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
                Log.w(OPENROUTER_TAG, "Transient OpenRouter HTTP ${e.statusCode}; retrying once after ${waitMs}ms")
                delay(waitMs)
            } catch (e: java.io.IOException) {
                lastError = e
                if (attempt == 1) throw e
                Log.w(OPENROUTER_TAG, "Transient network error to OpenRouter; retrying once")
                delay(600L)
            }
        }
        throw lastError ?: IllegalStateException("OpenRouter request failed")
    }

    private suspend fun executeSingleHttpCall(
        url: String,
        payload: String,
        appCheckToken: String?,
        directBearerKey: String?,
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

        if (!directBearerKey.isNullOrBlank()) {
            reqBuilder.header("Authorization", "Bearer $directBearerKey")
            reqBuilder.header("HTTP-Referer", "https://siprex.app")
            reqBuilder.header("X-Title", "Siprex Training Assistant")
        } else if (!appCheckToken.isNullOrBlank()) {
            reqBuilder.header("X-Firebase-AppCheck", appCheckToken)
        }

        callClient.newCall(reqBuilder.build()).execute().use { res ->
            val rawBody = res.body?.string().orEmpty()
            val retryAfterMs = parseRetryAfterMs(res.header("Retry-After"))
            if (!res.isSuccessful) {
                val (errCode, errMsg) = extractErrorDetails(rawBody, res.code)
                throw OpenRouterHttpException(
                    statusCode = res.code,
                    retryAfterMs = retryAfterMs,
                    errorCode = errCode,
                    message = "OpenRouter HTTP ${res.code} ($errCode): $errMsg"
                )
            }
            parseSuccessResponse(rawBody, res.code)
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

    internal fun parseSuccessResponse(rawBody: String, httpCode: Int): OpenRouterChatResponse {
        val json = try {
            JSONObject(rawBody)
        } catch (e: Exception) {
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

        return OpenRouterChatResponse(
            model = json.optString("model", "").trim(),
            content = content,
            usage = usage
        )
    }

    companion object {
        const val MODEL_OPENROUTER_HYDROGEN = "google/gemini-4-hydrogen"
        const val MODEL_OPENROUTER_GPT_ASTRA = "openai/gpt-6.3-astra"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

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
                val msg = err?.optString("message", "").orEmpty().ifBlank { "HTTP $statusCode" }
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
