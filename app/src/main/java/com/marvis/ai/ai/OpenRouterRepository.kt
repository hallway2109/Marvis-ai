package com.marvis.ai.ai

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class Turn(val role: String, val text: String, val imageB64: String? = null)

/** A finished model answer. [model] is the model that actually answered. */
data class Completion(val text: String, val truncated: Boolean, val model: String = "")

/** What OpenRouter says about the key. */
data class KeyInfo(val freeTier: Boolean)

class ApiException(val kind: Kind, message: String, val code: Int = 0) : Exception(message) {
    enum class Kind { AUTH, CREDITS, RATE_LIMIT, SERVER, MODEL, NETWORK, OTHER }
}

/**
 * OpenRouter client, HARD-LOCKED to the free tier.
 *  - Chat always uses "openrouter/free": OpenRouter's router that picks a currently available free model per request.
 *  - Coding requests first try the best free coding-capable model found live in OpenRouter's public model list
 *    (price 0, text output; preference: coder, devstral, codestral, deepseek, qwen, gpt-oss, glm), then the router.
 *  - There is no model setting and no paid model anywhere in this file.
 *  - Free models are capped per account (about 50 requests a day, 20 a minute, unless you bought credits once) and
 *    FAILED attempts count too, so this client never retries blindly: rate limits and auth errors stop at once,
 *    a lost connection is retried once (it never reached the server), and a rejected parameter is retried once without it.
 *  - Every call is a cancellable coroutine: cancelling the job cancels the HTTP call (that is how "stop" works).
 */
class OpenRouterRepository(private val settings: SettingsStore) {
    companion object {
        const val ENDPOINT = "https://openrouter.ai/api/v1/chat/completions"
        const val KEY_ENDPOINT = "https://openrouter.ai/api/v1/auth/key"
        const val MODELS_ENDPOINT = "https://openrouter.ai/api/v1/models"
        const val FREE_ROUTER = "openrouter/free"
        private const val DEFAULT_MAX_TOKENS = 900
        private val THINK_TAGS = Regex("(?s)<think>.*?</think>")
        private val CODER_PREFS = listOf(
            "coder" to 10, "devstral" to 9, "codestral" to 9, "deepseek" to 6, "qwen" to 5,
            "gpt-oss" to 5, "glm" to 4, "kimi" to 4, "llama" to 2,
        )
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()
    private val json = "application/json".toMediaType()

    @Volatile private var coderCache: String? = null
    @Volatile private var coderCachedAt = 0L

    /** Asks OpenRouter about this key. Throws ApiException (AUTH / NETWORK / ...) on failure. */
    suspend fun keyInfo(): KeyInfo {
        val key = settings.apiKey.value
        if (key.isBlank()) throw ApiException(ApiException.Kind.AUTH, "API key missing")
        val req = Request.Builder().url(KEY_ENDPOINT).header("Authorization", "Bearer $key").build()
        try {
            http.newCall(req).await().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) throw ApiException(kindFor(r.code), errorMessage(text, r.code), r.code)
                val d = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
                return KeyInfo(freeTier = d?.optBoolean("is_free_tier", true) ?: true)
            }
        } catch (e: IOException) {
            throw ApiException(ApiException.Kind.NETWORK, "No connection: ${e.message ?: "network error"}")
        }
    }

    /** One-shot helper for pipelines (research planning, report writing). */
    suspend fun ask(
        system: String, user: String, maxTokens: Int = 700, effort: String? = "low", coding: Boolean = false,
    ): Completion = complete(listOf(Turn("user", user)), system, maxTokens, effort, coding)

    suspend fun complete(
        turns: List<Turn>,
        system: String,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        effort: String? = "low",
        coding: Boolean = false,
    ): Completion {
        val hasImage = turns.any { it.imageB64 != null }
        return try {
            run(turns, system, maxTokens, effort, coding)
        } catch (e: ApiException) {
            // Free models often have no image input: retry once as text only, with a note.
            if (hasImage && (e.kind == ApiException.Kind.MODEL || e.kind == ApiException.Kind.OTHER)) {
                val stripped = turns.mapIndexed { i, t ->
                    if (i == turns.lastIndex) t.copy(imageB64 = null,
                        text = t.text + "\n[The screenshot could not be attached: this free model has no image support.]")
                    else t.copy(imageB64 = null)
                }
                run(stripped, system, maxTokens, effort, coding)
            } else throw e
        }
    }

    private suspend fun run(turns: List<Turn>, system: String, maxTokens: Int, effort: String?, coding: Boolean): Completion =
        withContext(Dispatchers.IO) {
            val key = settings.apiKey.value
            if (key.isBlank()) throw ApiException(ApiException.Kind.AUTH, "API key missing")
            val models = if (coding) listOfNotNull(freeCoder(), FREE_ROUTER).distinct() else listOf(FREE_ROUTER)

            var last: ApiException? = null
            for (m in models) {
                var useEffort = effort
                var networkRetry = true
                var attempts = 0
                while (attempts < 3) {
                    attempts++
                    currentCoroutineContext().ensureActive()
                    try {
                        return@withContext callOnce(key, m, turns, system, maxTokens, useEffort)
                    } catch (e: ApiException) {
                        last = e
                        when (e.kind) {
                            ApiException.Kind.AUTH -> throw e
                            // On the router a 429 is the account's free quota: stop. On a specific model it may be that provider only.
                            ApiException.Kind.RATE_LIMIT -> if (m == FREE_ROUTER) throw e else break
                            ApiException.Kind.CREDITS, ApiException.Kind.MODEL, ApiException.Kind.SERVER -> break
                            ApiException.Kind.NETWORK -> if (networkRetry) { networkRetry = false; delay(600) } else break
                            ApiException.Kind.OTHER -> if (useEffort != null) useEffort = null else break
                        }
                    }
                }
            }
            throw last ?: ApiException(ApiException.Kind.OTHER, "Unknown error")
        }

    /** Best free coding-capable model right now (cached 6 h), or null to use the router. */
    private suspend fun freeCoder(): String? {
        val now = System.currentTimeMillis()
        coderCache?.let { if (now - coderCachedAt < 6 * 3_600_000L) return it }
        return try {
            val text = http.newCall(Request.Builder().url(MODELS_ENDPOINT).build()).await().use { r ->
                if (r.isSuccessful) r.body?.string() else null
            } ?: return coderCache
            val arr = JSONObject(text).optJSONArray("data") ?: return coderCache
            var best: String? = null
            var bestScore = 0
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("id")
                if (id.isBlank() || id == FREE_ROUTER) continue
                val pr = m.optJSONObject("pricing")
                if (pr == null || pr.optString("prompt") != "0" || pr.optString("completion") != "0") continue
                val out = m.optJSONObject("architecture")?.optJSONArray("output_modalities")
                if (out != null) {
                    var textOnly = true
                    for (k in 0 until out.length()) if (out.optString(k) != "text") textOnly = false
                    if (!textOnly) continue
                }
                var score = CODER_PREFS.firstOrNull { id.contains(it.first, ignoreCase = true) }?.second ?: continue
                if (id.endsWith(":free")) score += 3
                if (score > bestScore) { best = id; bestScore = score }
            }
            coderCache = best
            coderCachedAt = now
            best
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            coderCache
        }
    }

    private suspend fun callOnce(
        key: String, model: String, turns: List<Turn>, system: String, maxTokens: Int, effort: String?,
    ): Completion {
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        for (t in turns) {
            val content: Any = if (t.imageB64 != null) {
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", t.text))
                    .put(JSONObject().put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,${t.imageB64}")))
            } else t.text
            msgs.put(JSONObject().put("role", t.role).put("content", content))
        }
        val body = JSONObject()
            .put("model", model)
            .put("messages", msgs)
            .put("temperature", 0.7)
            .put("max_tokens", maxTokens)
        if (effort != null) body.put("reasoning", JSONObject().put("effort", effort))

        val req = Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "Bearer $key")
            .header("HTTP-Referer", "https://marvis.local")
            .header("X-Title", "Marvis")
            .post(body.toString().toRequestBody(json))
            .build()

        try {
            http.newCall(req).await().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) throw ApiException(kindFor(r.code), errorMessage(text, r.code), r.code)
                val j = try { JSONObject(text) } catch (e: org.json.JSONException) {
                    throw ApiException(ApiException.Kind.SERVER, "OpenRouter sent an unreadable response")
                }
                if (j.has("error") && !j.has("choices")) {
                    val err = j.optJSONObject("error")
                    val code = err?.optInt("code", 500) ?: 500
                    throw ApiException(kindFor(code), err?.optString("message") ?: "Provider error", code)
                }
                val choice = j.optJSONArray("choices")?.optJSONObject(0)
                val raw = choice?.optJSONObject("message")?.optString("content", "").orEmpty()
                val content = THINK_TAGS.replace(raw, "").trim()
                if (content.isEmpty() || content.equals("null", ignoreCase = true)) {
                    throw ApiException(ApiException.Kind.SERVER, "Empty reply from model")
                }
                return Completion(
                    text = content,
                    truncated = choice?.optString("finish_reason") == "length",
                    model = j.optString("model").ifBlank { model },
                )
            }
        } catch (e: IOException) {
            throw ApiException(ApiException.Kind.NETWORK, "No connection: ${e.message ?: "network error"}")
        }
    }

    private fun kindFor(code: Int) = when (code) {
        401, 403 -> ApiException.Kind.AUTH
        402 -> ApiException.Kind.CREDITS
        429 -> ApiException.Kind.RATE_LIMIT
        408, 500, 502, 503, 504 -> ApiException.Kind.SERVER
        404 -> ApiException.Kind.MODEL
        else -> ApiException.Kind.OTHER
    }

    private fun errorMessage(body: String, code: Int): String =
        runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "HTTP $code"
}

/** Cancellable OkHttp call: cancelling the coroutine cancels the request. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont: CancellableContinuation<Response> ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
