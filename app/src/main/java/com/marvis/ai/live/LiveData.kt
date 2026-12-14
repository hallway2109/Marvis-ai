package com.marvis.ai.live

import com.marvis.ai.ai.SettingsStore
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Cancellable OkHttp call: cancelling the coroutine cancels the request (so a new command can take over instantly). */
internal suspend fun Call.awaitCancellable(): Response = suspendCancellableCoroutine { cont: CancellableContinuation<Response> ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) { if (cont.isActive) cont.resume(response) else response.close() }
        override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}

/**
 * Free-tier, key-less (or optional free key) data sources. Nothing here costs money.
 *  - Weather:  Open-Meteo (no key)
 *  - News:     Google News RSS (no key); GNews or NewsData.io when you saved their free key
 *  - Wikipedia REST (no key)
 *  - Rates:    open.er-api.com (ExchangeRate-API open endpoint, no key), CoinGecko public API (no key)
 *  - Code:     GitHub REST API (no key; optional free token for a higher limit)
 * X/Twitter is not used: its free API tier does not allow reading timelines or searching posts.
 */
class FreeApis(private val settings: SettingsStore) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()
    private val ua = "Marvis/1.0 (Android voice assistant)"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private inline fun <T> parse(block: () -> T?): T? = try { block() } catch (e: JSONException) { null }

    suspend fun get(url: String, auth: String? = null, accept: String? = null): String? = withContext(Dispatchers.IO) {
        try {
            val b = Request.Builder().url(url).header("User-Agent", ua)
            if (auth != null) b.header("Authorization", auth)
            if (accept != null) b.header("Accept", accept)
            http.newCall(b.build()).awaitCancellable().use { r -> if (r.isSuccessful) r.body?.string() else null }
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    // ------------------------------------------------------------------ weather (Open-Meteo)
    data class Weather(
        val place: String, val temp: Double, val feels: Double, val desc: String,
        val wind: Double, val humidity: Int, val max: Double?, val min: Double?, val rain: Int?,
    )

    suspend fun weather(city: String): Weather? {
        val g = get("https://geocoding-api.open-meteo.com/v1/search?name=${enc(city)}&count=1&language=en&format=json") ?: return null
        val loc = parse { JSONObject(g).optJSONArray("results")?.optJSONObject(0) } ?: return null
        val lat = loc.optDouble("latitude", Double.NaN)
        val lon = loc.optDouble("longitude", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return null
        val place = listOf(loc.optString("name"), loc.optString("admin1")).filter { it.isNotBlank() }.distinct().joinToString(", ")
        val f = get("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=1") ?: return null
        return parse {
            val j = JSONObject(f)
            val cur = j.optJSONObject("current") ?: return@parse null
            val d = j.optJSONObject("daily")
            fun day(k: String): Double? = d?.optJSONArray(k)?.let { if (it.length() > 0 && !it.isNull(0)) it.optDouble(0) else null }
            Weather(place.ifBlank { city }, cur.optDouble("temperature_2m"), cur.optDouble("apparent_temperature"),
                wmo(cur.optInt("weather_code")), cur.optDouble("wind_speed_10m"), cur.optInt("relative_humidity_2m"),
                day("temperature_2m_max"), day("temperature_2m_min"), day("precipitation_probability_max")?.toInt())
        }
    }

    private fun wmo(c: Int) = when (c) {
        0 -> "clear sky"; 1 -> "mainly clear"; 2 -> "partly cloudy"; 3 -> "overcast"
        45, 48 -> "foggy"; 51, 53, 55 -> "drizzle"; 56, 57 -> "freezing drizzle"
        61 -> "light rain"; 63 -> "rain"; 65 -> "heavy rain"; 66, 67 -> "freezing rain"
        71, 73, 75, 77 -> "snow"; 80, 81, 82 -> "rain showers"; 85, 86 -> "snow showers"
        95 -> "a thunderstorm"; 96, 99 -> "a thunderstorm with hail"; else -> "mixed weather"
    }

    // ------------------------------------------------------------------ news
    data class Headline(val title: String, val source: String)

    /** Uses the provider you picked (with its free key) and falls back to Google News RSS, which needs no key. */
    suspend fun news(query: String, n: Int = 5): List<Headline> {
        val key = settings.newsKey.value
        val provider = settings.newsProvider.value
        if (key.isNotBlank()) {
            val viaKey = when (provider) {
                "gnews" -> gnews(query, key, n)
                "newsdata" -> newsdata(query, key, n)
                else -> emptyList()
            }
            if (viaKey.isNotEmpty()) return viaKey
        }
        return googleNewsRss(query, n)
    }

    private suspend fun gnews(q: String, key: String, n: Int): List<Headline> {
        val url = if (q.isBlank()) "https://gnews.io/api/v4/top-headlines?category=general&lang=en&max=$n&apikey=$key"
                  else "https://gnews.io/api/v4/search?q=${enc(q)}&lang=en&max=$n&apikey=$key"
        val body = get(url) ?: return emptyList()
        return parse {
            val a = JSONObject(body).optJSONArray("articles") ?: return@parse emptyList<Headline>()
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                o.optString("title").takeIf { it.isNotBlank() }?.let { Headline(it, o.optJSONObject("source")?.optString("name").orEmpty()) }
            }
        } ?: emptyList()
    }

    private suspend fun newsdata(q: String, key: String, n: Int): List<Headline> {
        val url = "https://newsdata.io/api/1/latest?apikey=$key&language=en" + if (q.isBlank()) "" else "&q=${enc(q)}"
        val body = get(url) ?: return emptyList()
        return parse {
            val a = JSONObject(body).optJSONArray("results") ?: return@parse emptyList<Headline>()
            (0 until minOf(n, a.length())).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                o.optString("title").takeIf { it.isNotBlank() }?.let { Headline(it, o.optString("source_name").ifBlank { o.optString("source_id") }) }
            }
        } ?: emptyList()
    }

    private suspend fun googleNewsRss(q: String, n: Int): List<Headline> {
        val url = if (q.isBlank()) "https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en"
                  else "https://news.google.com/rss/search?q=${enc(q)}&hl=en-IN&gl=IN&ceid=IN:en"
        val xml = get(url) ?: return emptyList()
        val item = Regex("(?s)<item>(.*?)</item>")
        val title = Regex("(?s)<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>")
        return item.findAll(xml).mapNotNull { m ->
            val raw = title.find(m.groupValues[1])?.groupValues?.get(1)?.let { decodeXml(it).trim() } ?: return@mapNotNull null
            val cut = raw.lastIndexOf(" - ")
            if (cut > 10) Headline(raw.substring(0, cut), raw.substring(cut + 3)) else Headline(raw, "")
        }.take(n).toList()
    }

    private fun decodeXml(s: String) = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
        .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")

    // ------------------------------------------------------------------ Wikipedia
    suspend fun wikiSummary(query: String, lang: String = "en"): String? {
        val host = "https://$lang.wikipedia.org"
        val s = get("$host/w/api.php?action=query&list=search&srsearch=${enc(query)}&srlimit=1&format=json") ?: return null
        val title = parse { JSONObject(s).optJSONObject("query")?.optJSONArray("search")?.optJSONObject(0)?.optString("title") }
            ?.takeIf { it.isNotBlank() } ?: return null
        val sum = get("$host/api/rest_v1/page/summary/${enc(title.replace(' ', '_'))}") ?: return null
        return parse { JSONObject(sum).optString("extract") }?.takeIf { it.isNotBlank() }?.let { "$title: ${it.take(700)}" }
    }

    // ------------------------------------------------------------------ rates
    @Volatile private var ratesCache: Pair<Long, JSONObject>? = null

    suspend fun rate(from: String, to: String): Double? {
        val now = System.currentTimeMillis()
        val cached = ratesCache
        val rates = if (cached != null && now - cached.first < 30 * 60_000L) cached.second else {
            val body = get("https://open.er-api.com/v6/latest/USD") ?: return null
            val r = parse { JSONObject(body).optJSONObject("rates") } ?: return null
            ratesCache = now to r
            r
        }
        val a = rates.optDouble(from.uppercase(), Double.NaN)
        val b = rates.optDouble(to.uppercase(), Double.NaN)
        if (a.isNaN() || b.isNaN() || a == 0.0) return null
        return b / a
    }

    /** Price in USD and INR from CoinGecko's free public API. */
    suspend fun crypto(id: String): Pair<Double?, Double?>? {
        val body = get("https://api.coingecko.com/api/v3/simple/price?ids=${enc(id)}&vs_currencies=usd,inr") ?: return null
        val o = parse { JSONObject(body).optJSONObject(id) } ?: return null
        return (if (o.has("usd")) o.optDouble("usd") else null) to (if (o.has("inr")) o.optDouble("inr") else null)
    }

    // ------------------------------------------------------------------ GitHub
    data class Repo(val name: String, val stars: Int, val description: String, val language: String)

    suspend fun githubRepos(query: String, n: Int = 3): List<Repo> {
        val token = settings.githubToken.value
        val body = get("https://api.github.com/search/repositories?q=${enc(query)}&sort=stars&order=desc&per_page=$n",
            auth = if (token.isBlank()) null else "Bearer $token", accept = "application/vnd.github+json") ?: return emptyList()
        return parse {
            val a = JSONObject(body).optJSONArray("items") ?: return@parse emptyList<Repo>()
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                Repo(o.optString("full_name"), o.optInt("stargazers_count"),
                    o.optString("description").takeIf { it != "null" }.orEmpty(), o.optString("language").takeIf { it != "null" }.orEmpty())
            }
        } ?: emptyList()
    }

    // ------------------------------------------------------------------ grounding for the model
    /** Fresh facts from free sources (headlines + Wikipedia) that are added to a question about current events. */
    suspend fun liveContext(question: String): String {
        val topic = question.lowercase()
            .replace(Regex("\\b(latest|news|today|current|currently|what is|what s|whats|who is|tell me|about|happening|happened|please|marvis)\\b"), " ")
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim().take(80)
        if (topic.isBlank()) return ""
        return withTimeoutOrNull(5000) {
            val heads = news(topic, 4)
            val wiki = wikiSummary(topic)
            buildString {
                if (heads.isNotEmpty()) append("Recent headlines: ").append(heads.joinToString(" | ") { it.title }).append('\n')
                if (wiki != null) append("Wikipedia: ").append(wiki).append('\n')
            }
        }.orEmpty()
    }
}
