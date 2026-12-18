package com.marvis.ai.core.network

import android.os.SystemClock
import com.marvis.ai.ai.SettingsStore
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
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class Turn(val role: String, val text: String, val imageB64: String? = null)

/** A finished model answer. [model] is the model that actually answered. */
data class Completion(val text: String, val truncated: Boolean, val model: String = "")

data class KeyInfo(val verified: Boolean)

class ApiException(
    val kind: Kind, message: String, val code: Int = 0,
    val retryAfterMs: Long = 0, val retryable: Boolean = true,
) : Exception(message) {
    enum class Kind { AUTH, CREDITS, RATE_LIMIT, SERVER, MODEL, NETWORK, OTHER }
}

enum class ProviderId(val label: String) {
    OPENROUTER("OpenRouter"), GEMINI("Google AI Studio / Gemini"), GROQ("Groq"), CUSTOM("Custom provider")
}

/** Built-in presets. Every provider speaks the OpenAI-style chat/completions protocol, so one client serves all four. */
object Providers {
    const val OPENROUTER_URL = "https://openrouter.ai/api/v1"
    const val GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/openai"
    const val GROQ_URL = "https://api.groq.com/openai/v1"
    const val FREE_ROUTER = "openrouter/free"

    fun baseUrl(id: ProviderId, custom: String): String = when (id) {
        ProviderId.OPENROUTER -> OPENROUTER_URL
        ProviderId.GEMINI -> GEMINI_URL
        ProviderId.GROQ -> GROQ_URL
        ProviderId.CUSTOM -> custom.trim().trimEnd('/')
    }

    /** First entry is the default; the rest are the failover rotation. Model names change often, so a 404 also triggers live discovery. */
    fun models(id: ProviderId, custom: String): List<String> = when (id) {
        ProviderId.OPENROUTER -> listOf(FREE_ROUTER)
        ProviderId.GEMINI -> listOf("gemini-flash-latest", "gemini-flash-lite-latest")
        ProviderId.GROQ -> listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b")
        ProviderId.CUSTOM -> listOfNotNull(custom.trim().takeIf { it.isNotEmpty() })
    }

    fun keyHint(id: ProviderId) = when (id) {
        ProviderId.OPENROUTER -> "Free key at openrouter.ai/keys"
        ProviderId.GEMINI -> "Free key at aistudio.google.com/apikey"
        ProviderId.GROQ -> "Free key at console.groq.com/keys"
        ProviderId.CUSTOM -> "Any OpenAI-compatible endpoint (https only)"
    }
}

/**
 * The Brain AI client. Provider-agnostic, failover-aware:
 *  - HTTP 429 / 5xx / timeouts: exponential backoff (about 0.6 s, then 1.2 s, honouring Retry-After up to 3 s), then the next model.
 *  - Unknown model (404): the provider's live model list is fetched and the best current model is tried, so renamed or retired
 *    models (Groq retired its Llama 3 line in 2026) fix themselves.
 *  - Never longer than about 22 s in total, so a dead endpoint cannot stall the user.
 *  - Cancellable: cancelling the coroutine cancels the HTTP call (that is how "stop" and task preemption work).
 *  - A skill (decrypted bytes) can ride along as part of the system prompt without ever becoming a String.
 */
class BrainClient(private val settings: SettingsStore) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()
    private val jsonType: MediaType = "application/json".toMediaType()

    private data class Cfg(val id: ProviderId, val base: String, val key: String, val models: List<String>)

    private val lastGood = ConcurrentHashMap<ProviderId, String>()
    @Volatile private var coderCache: String? = null
    @Volatile private var coderCachedAt = 0L

    private fun cfg(): Cfg {
        val id = settings.provider.value
        val custom = settings.customBaseUrl.value
        val base = Providers.baseUrl(id, custom)
        if (id == ProviderId.CUSTOM && !base.startsWith("https://")) {
            throw ApiException(ApiException.Kind.OTHER, "The custom provider's Base URL must start with https://", retryable = false)
        }
        return Cfg(id, base, settings.apiKey.value, Providers.models(id, settings.customModel.value))
    }

    // ---------------------------------------------------------------- connection check
    suspend fun keyInfo(): KeyInfo {
        val c = cfg()
        if (c.key.isBlank()) throw ApiException(ApiException.Kind.AUTH, "API key missing", retryable = false)
        val url = if (c.id == ProviderId.OPENROUTER) "${c.base}/auth/key" else "${c.base}/models"
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${c.key}").build()
        try {
            http.newCall(req).await().use { r ->
                val text = r.body?.string().orEmpty()
                if (r.isSuccessful) return KeyInfo(true)
                if (c.id == ProviderId.CUSTOM && (r.code == 404 || r.code == 405)) return KeyInfo(false)   // no /models route: can't verify
                throw ApiException(kindFor(r.code), errorMessage(text, r.code), r.code, retryable = false)
            }
        } catch (e: IOException) {
            throw netError(e)
        }
    }

    // ---------------------------------------------------------------- public API
    suspend fun ask(system: String, user: String, maxTokens: Int = 700, effort: String? = "low", coding: Boolean = false): Completion =
        complete(listOf(Turn("user", user)), system, maxTokens, effort, coding)

    /**
     * @param skill decrypted skill bytes appended to the system prompt. The caller wipes them after this returns.
     */
    suspend fun complete(
        turns: List<Turn>, system: String, maxTokens: Int = 900, effort: String? = "low",
        coding: Boolean = false, skill: ByteArray? = null,
    ): Completion {
        val hasImage = turns.any { it.imageB64 != null }
        return try {
            run(turns, system, maxTokens, effort, coding, skill)
        } catch (e: ApiException) {
            if (hasImage && (e.kind == ApiException.Kind.MODEL || e.kind == ApiException.Kind.OTHER)) {
                val stripped = turns.mapIndexed { i, t ->
                    if (i == turns.lastIndex) t.copy(imageB64 = null, text = t.text + "\n[The image could not be attached: this model has no image input.]")
                    else t.copy(imageB64 = null)
                }
                run(stripped, system, maxTokens, effort, coding, skill)
            } else throw e
        }
    }

    // ---------------------------------------------------------------- failover engine
    private suspend fun run(
        turns: List<Turn>, system: String, maxTokens: Int, effort0: String?, coding: Boolean, skill: ByteArray?,
    ): Completion = withContext(Dispatchers.IO) {
        val c = cfg()
        if (c.key.isBlank()) throw ApiException(ApiException.Kind.AUTH, "API key missing", retryable = false)
        val deadline = SystemClock.elapsedRealtime() + 22_000
        val chain = ArrayList<String>()
        lastGood[c.id]?.let { chain += it }
        if (c.id == ProviderId.OPENROUTER && coding) freeCoder(c)?.let { chain += it }
        chain += c.models
        val models = chain.filter { it.isNotBlank() }.distinct().toMutableList()
        if (models.isEmpty()) throw ApiException(ApiException.Kind.MODEL, "No model is set for this provider", retryable = false)

        var last: ApiException? = null
        var discoveredOnce = false
        var i = 0
        while (i < models.size) {
            val model = models[i]
            var effort = effort0
            var attempt = 0
            var backoff = 600L
            loop@ while (true) {
                currentCoroutineContext().ensureActive()
                if (SystemClock.elapsedRealtime() > deadline) {
                    throw last ?: ApiException(ApiException.Kind.NETWORK, "The AI provider is taking too long")
                }
                try {
                    val r = callOnce(c, model, turns, system, maxTokens, effort, skill)
                    lastGood[c.id] = model
                    return@withContext r
                } catch (e: ApiException) {
                    last = e
                    when (e.kind) {
                        ApiException.Kind.AUTH -> throw e
                        ApiException.Kind.RATE_LIMIT, ApiException.Kind.SERVER, ApiException.Kind.NETWORK -> {
                            if (e.retryable && attempt < 2) {
                                attempt++
                                delay(maxOf(e.retryAfterMs.coerceAtMost(3000L), backoff) + (0..250).random())
                                backoff *= 2
                                continue@loop
                            }
                            break@loop                                  // give up on this model: rotate to the next
                        }
                        ApiException.Kind.MODEL -> {
                            if (!discoveredOnce) {
                                discoveredOnce = true
                                for (m in discover(c)) if (m !in models) models += m
                            }
                            break@loop
                        }
                        ApiException.Kind.CREDITS -> break@loop
                        ApiException.Kind.OTHER -> {
                            if (effort != null) { effort = null; continue@loop }     // some models reject the reasoning hint
                            break@loop
                        }
                    }
                }
            }
            i++
        }
        throw last ?: ApiException(ApiException.Kind.OTHER, "Unknown error")
    }

    // ---------------------------------------------------------------- model discovery
    private suspend fun listModelIds(c: Cfg): List<String> {
        val req = Request.Builder().url("${c.base}/models").header("Authorization", "Bearer ${c.key}").build()
        return try {
            val text = http.newCall(req).await().use { r -> if (r.isSuccessful) r.body?.string() else null } ?: return emptyList()
            val arr = JSONObject(text).optJSONArray("data") ?: return emptyList()
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("id")?.removePrefix("models/")?.takeIf { s -> s.isNotBlank() } }
        } catch (e: IOException) { emptyList() } catch (e: JSONException) { emptyList() }
    }

    /** Best currently available models for this provider, newest/best first (at most 3). */
    private suspend fun discover(c: Cfg): List<String> {
        val ids = listModelIds(c)
        if (ids.isEmpty()) return emptyList()
        return when (c.id) {
            ProviderId.GEMINI -> {
                val flash = Regex("^gemini-(\\d+(?:\\.\\d+)?)-flash$")
                val lite = Regex("^gemini-(\\d+(?:\\.\\d+)?)-flash-lite$")
                fun newest(re: Regex) = ids.mapNotNull { id -> re.find(id)?.groupValues?.get(1)?.toDoubleOrNull()?.let { it to id } }.maxByOrNull { it.first }?.second
                listOfNotNull(newest(flash), newest(lite))
            }
            ProviderId.GROQ -> {
                val prefer = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.6-27b", "llama-3.3-70b-versatile")
                val avoid = Regex("whisper|guard|tts|orpheus|compound|safeguard|embed", RegexOption.IGNORE_CASE)
                (prefer.filter { it in ids } + ids.filter { !avoid.containsMatchIn(it) }).distinct().take(3)
            }
            else -> emptyList()
        }
    }

    /** OpenRouter only: the best free coding-capable model right now (price 0, text output), cached 6 hours. */
    private suspend fun freeCoder(c: Cfg): String? {
        val now = System.currentTimeMillis()
        coderCache?.let { if (now - coderCachedAt < 6 * 3_600_000L) return it }
        return try {
            val text = http.newCall(Request.Builder().url("${c.base}/models").build()).await().use { r ->
                if (r.isSuccessful) r.body?.string() else null
            } ?: return coderCache
            val arr = JSONObject(text).optJSONArray("data") ?: return coderCache
            val prefs = listOf("coder" to 10, "devstral" to 9, "codestral" to 9, "deepseek" to 6, "qwen" to 5, "gpt-oss" to 5, "glm" to 4, "kimi" to 4)
            var best: String? = null
            var bestScore = 0
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("id")
                if (id.isBlank() || id == Providers.FREE_ROUTER) continue
                val pr = m.optJSONObject("pricing")
                if (pr == null || pr.optString("prompt") != "0" || pr.optString("completion") != "0") continue
                val out = m.optJSONObject("architecture")?.optJSONArray("output_modalities")
                if (out != null && (0 until out.length()).any { out.optString(it) != "text" }) continue
                var score = prefs.firstOrNull { id.contains(it.first, ignoreCase = true) }?.second ?: continue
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

    // ---------------------------------------------------------------- one HTTP call
    private fun messageJson(t: Turn): JSONObject {
        val content: Any = if (t.imageB64 != null) {
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", t.text))
                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,${t.imageB64}")))
        } else t.text
        return JSONObject().put("role", t.role).put("content", content)
    }

    private fun effortFields(id: ProviderId, effort: String?, into: JSONObject) {
        if (effort == null) return
        when (id) {
            ProviderId.OPENROUTER -> into.put("reasoning", JSONObject().put("effort", effort))
            ProviderId.GEMINI, ProviderId.GROQ -> into.put("reasoning_effort", effort)
            ProviderId.CUSTOM -> {}
        }
    }

    private fun buildBody(c: Cfg, model: String, turns: List<Turn>, system: String, maxTokens: Int, effort: String?, skill: ByteArray?): RequestBody {
        val extras = JSONObject().put("temperature", 0.7).put("max_tokens", maxTokens)
        effortFields(c.id, effort, extras)
        if (skill == null) {
            val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", system))
            turns.forEach { msgs.put(messageJson(it)) }
            val body = JSONObject().put("model", model).put("messages", msgs)
            extras.keys().forEach { k -> body.put(k, extras.get(k)) }
            return body.toString().toRequestBody(jsonType)
        }
        // Skill request: the system prompt is streamed as bytes (escaped on the fly), so the decrypted skill never becomes a String.
        val rest = JSONArray().also { a -> turns.forEach { a.put(messageJson(it)) } }.toString().let { if (it.length > 2) it.substring(1, it.length - 1) else "" }
        val quotedSystem = JSONObject.quote(system + "\n\n").let { it.substring(1, it.length - 1) }
        val head = ("{\"model\":" + JSONObject.quote(model) + ",\"messages\":[{\"role\":\"system\",\"content\":\"" + quotedSystem).toByteArray(Charsets.UTF_8)
        val tail = ("\"}" + (if (rest.isNotEmpty()) ",$rest" else "") + "]," + extras.toString().let { it.substring(1, it.length - 1) } + "}").toByteArray(Charsets.UTF_8)
        return SkillBody(head, skill, tail, jsonType)
    }

    private suspend fun callOnce(
        c: Cfg, model: String, turns: List<Turn>, system: String, maxTokens: Int, effort: String?, skill: ByteArray?,
    ): Completion {
        val rb = Request.Builder()
            .url("${c.base}/chat/completions")
            .header("Authorization", "Bearer ${c.key}")
            .post(buildBody(c, model, turns, system, maxTokens, effort, skill))
        if (c.id == ProviderId.OPENROUTER) rb.header("HTTP-Referer", "https://marvis.local").header("X-Title", "Marvis")
        try {
            http.newCall(rb.build()).await().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    val retryAfter = (r.header("Retry-After")?.toLongOrNull() ?: 0L) * 1000
                    throw ApiException(kindFor(r.code), errorMessage(text, r.code), r.code, retryAfterMs = retryAfter,
                        retryable = r.code != 401 && r.code != 403)
                }
                val j = try { JSONObject(text) } catch (e: JSONException) {
                    throw ApiException(ApiException.Kind.SERVER, "The provider sent an unreadable response")
                }
                if (j.has("error") && !j.has("choices")) {
                    val err = j.optJSONObject("error")
                    val code = err?.optInt("code", 500) ?: 500
                    throw ApiException(kindFor(code), err?.optString("message") ?: "Provider error", code)
                }
                val choice = j.optJSONArray("choices")?.optJSONObject(0)
                val raw = choice?.optJSONObject("message")?.optString("content", "").orEmpty()
                val content = Regex("(?s)<think>.*?</think>").replace(raw, "").trim()
                if (content.isEmpty() || content.equals("null", ignoreCase = true)) {
                    throw ApiException(ApiException.Kind.SERVER, "Empty reply from model")
                }
                return Completion(content, choice?.optString("finish_reason") == "length", j.optString("model").ifBlank { model })
            }
        } catch (e: IOException) {
            throw netError(e)
        }
    }

    private fun netError(e: IOException): ApiException = when (e) {
        is UnknownHostException -> ApiException(ApiException.Kind.NETWORK, "No internet connection", retryable = false)
        is SocketTimeoutException -> ApiException(ApiException.Kind.NETWORK, "The AI provider timed out")
        else -> ApiException(ApiException.Kind.NETWORK, "Network problem: ${e.message ?: "unknown"}")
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
        runCatching {
            val j = JSONObject(body)
            j.optJSONObject("error")?.optString("message") ?: j.optJSONArray("error")?.optJSONObject(0)?.optString("message")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "HTTP $code"
}

/** JSON request whose system prompt is written straight from the decrypted skill bytes (escaped as it streams). */
private class SkillBody(
    private val head: ByteArray, private val skill: ByteArray, private val tail: ByteArray, private val type: MediaType,
) : RequestBody() {
    override fun contentType(): MediaType = type
    override fun writeTo(sink: BufferedSink) {
        sink.write(head)
        for (b in skill) {
            when (val v = b.toInt() and 0xFF) {
                0x22 -> sink.writeUtf8("\\\"")
                0x5C -> sink.writeUtf8("\\\\")
                0x0A -> sink.writeUtf8("\\n")
                0x0D -> sink.writeUtf8("\\r")
                0x09 -> sink.writeUtf8("\\t")
                else -> if (v < 0x20) sink.writeUtf8("\\u%04x".format(v)) else sink.writeByte(v)
            }
        }
        sink.write(tail)
    }
}

/** Cancellable OkHttp call: cancelling the coroutine cancels the request. */
private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont: CancellableContinuation<Response> ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) { if (cont.isActive) cont.resume(response) else response.close() }
        override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
