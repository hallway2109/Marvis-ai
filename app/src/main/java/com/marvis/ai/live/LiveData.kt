package com.marvis.ai.live

import com.marvis.ai.ai.SettingsStore
import com.marvis.ai.core.security.SkillVault
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
class FreeApis(private val settings: SettingsStore, private val vault: SkillVault) {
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
        val lat: Double = 0.0, val lon: Double = 0.0,
    )

    data class AirQuality(val usAqi: Int, val pm25: Double?, val pm10: Double?) {
        val category: String get() = when {
            usAqi <= 50 -> "good"; usAqi <= 100 -> "moderate"; usAqi <= 150 -> "unhealthy for sensitive groups"
            usAqi <= 200 -> "unhealthy"; usAqi <= 300 -> "very unhealthy"; else -> "hazardous"
        }
    }

    suspend fun weather(city: String): Weather? {
        val g = get("https://geocoding-api.open-meteo.com/v1/search?name=${enc(city)}&count=1&language=en&format=json") ?: return null
        val loc = parse { JSONObject(g).optJSONArray("results")?.optJSONObject(0) } ?: return null
        val lat = loc.optDouble("latitude", Double.NaN)
        val lon = loc.optDouble("longitude", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return null
        val place = listOf(loc.optString("name"), loc.optString("admin1")).filter { it.isNotBlank() }.distinct().joinToString(", ")
        return weatherAt(lat, lon, place.ifBlank { city })
    }

    /** Forecast for exact coordinates (GPS or a geocoded city). */
    suspend fun weatherAt(lat: Double, lon: Double, place: String): Weather? {
        val f = get("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=1") ?: return null
        return parse {
            val j = JSONObject(f)
            val cur = j.optJSONObject("current") ?: return@parse null
            val d = j.optJSONObject("daily")
            fun day(k: String): Double? = d?.optJSONArray(k)?.let { if (it.length() > 0 && !it.isNull(0)) it.optDouble(0) else null }
            Weather(place, cur.optDouble("temperature_2m"), cur.optDouble("apparent_temperature"),
                wmo(cur.optInt("weather_code")), cur.optDouble("wind_speed_10m"), cur.optInt("relative_humidity_2m"),
                day("temperature_2m_max"), day("temperature_2m_min"), day("precipitation_probability_max")?.toInt(), lat, lon)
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
        frankfurter(from, to)?.let { return it }
        return openRate(from, to)
    }

    private suspend fun frankfurter(from: String, to: String): Double? {
        val body = get("https://api.frankfurter.dev/v1/latest?base=${from.uppercase()}&symbols=${to.uppercase()}") ?: return null
        return parse { JSONObject(body).optJSONObject("rates")?.optDouble(to.uppercase(), Double.NaN) }?.takeIf { !it.isNaN() && it > 0 }
    }

    private suspend fun openRate(from: String, to: String): Double? {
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

    // ------------------------------------------------------------------ air quality (Open-Meteo, keyless)
    suspend fun airQuality(lat: Double, lon: Double): AirQuality? {
        val body = get("https://air-quality-api.open-meteo.com/v1/air-quality?latitude=$lat&longitude=$lon&current=us_aqi,pm2_5,pm10") ?: return null
        return parse {
            val c = JSONObject(body).optJSONObject("current") ?: return@parse null
            if (c.isNull("us_aqi")) return@parse null
            AirQuality(c.optInt("us_aqi"), if (c.isNull("pm2_5")) null else c.optDouble("pm2_5"), if (c.isNull("pm10")) null else c.optDouble("pm10"))
        }
    }

    // ------------------------------------------------------------------ geocoding (Nominatim / OpenStreetMap, keyless; 1 request per second max)
    data class Spot(val lat: Double, val lon: Double, val name: String)

    suspend fun nominatim(query: String): Spot? {
        val body = get("https://nominatim.openstreetmap.org/search?q=${enc(query)}&format=jsonv2&limit=1&addressdetails=0") ?: return null
        return parse {
            val o = org.json.JSONArray(body).optJSONObject(0) ?: return@parse null
            Spot(o.optDouble("lat"), o.optDouble("lon"), o.optString("display_name").split(",").take(3).joinToString(",").trim())
        }
    }

    suspend fun reverse(lat: Double, lon: Double): String? {
        val body = get("https://nominatim.openstreetmap.org/reverse?lat=$lat&lon=$lon&format=jsonv2&zoom=14") ?: return null
        return parse {
            val a = JSONObject(body).optJSONObject("address") ?: return@parse null
            listOf(a.optString("suburb"), a.optString("city").ifBlank { a.optString("town").ifBlank { a.optString("village") } })
                .filter { it.isNotBlank() }.distinct().joinToString(", ").takeIf { it.isNotBlank() }
        }
    }

    // ------------------------------------------------------------------ link reader (Jina Reader, keyless) and YouTube context
    suspend fun readLink(url: String, maxChars: Int = 6000): String? {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        return get("https://r.jina.ai/$url", accept = "text/plain")?.trim()?.take(maxChars)?.takeIf { it.isNotBlank() }
    }

    /** Title and channel from YouTube's oEmbed plus the page text (description) from Jina Reader. No transcript. */
    suspend fun youtubeContext(url: String): String? {
        val oembed = get("https://www.youtube.com/oembed?url=${enc(url)}&format=json")
        val meta = oembed?.let { parse { JSONObject(it) } }
        val page = readLink(url, 3500)
        if (meta == null && page == null) return null
        return buildString {
            meta?.let { append("Title: ").append(it.optString("title")).append('\n').append("Channel: ").append(it.optString("author_name")).append('\n') }
            if (page != null) append("Page text (description, chapters, links):\n").append(page)
            else append("(The page text could not be fetched: no description or transcript is available.)")
        }
    }

    // ------------------------------------------------------------------ dictionary (dictionaryapi.dev, keyless)
    suspend fun define(word: String): String? {
        val body = get("https://api.dictionaryapi.dev/api/v2/entries/en/${enc(word.lowercase().trim())}") ?: return null
        return parse {
            val e = org.json.JSONArray(body).optJSONObject(0) ?: return@parse null
            val m = e.optJSONArray("meanings")?.optJSONObject(0) ?: return@parse null
            val d = m.optJSONArray("definitions")?.optJSONObject(0) ?: return@parse null
            val example = d.optString("example").takeIf { it.isNotBlank() && it != "null" }
            "${e.optString("word")} (${m.optString("partOfSpeech")}): ${d.optString("definition")}" + (example?.let { " Example: $it" } ?: "")
        }
    }

    // ------------------------------------------------------------------ live web search (Tavily, key bundled encrypted in the vault)
    data class WebHit(val title: String, val url: String, val snippet: String)
    data class WebAnswer(val answer: String?, val hits: List<WebHit>)

    /** Null when no Tavily key was bundled at build time or the search failed. The shared key has a monthly quota. */
    suspend fun tavily(query: String): WebAnswer? {
        val key = vault.utilityKey("tavily") ?: return null
        val payload = JSONObject().put("query", query).put("max_results", 4).put("include_answer", true).put("search_depth", "basic")
        return withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url("https://api.tavily.com/search").header("Authorization", "Bearer $key")
                    .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
                http.newCall(req).awaitCancellable().use { r ->
                    if (!r.isSuccessful) return@use null
                    val j = JSONObject(r.body?.string().orEmpty())
                    val arr = j.optJSONArray("results")
                    val hits = if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.let { WebHit(it.optString("title"), it.optString("url"), it.optString("content").take(300)) }
                    }
                    WebAnswer(j.optString("answer").takeIf { it.isNotBlank() && it != "null" }, hits)
                }
            } catch (e: IOException) { null } catch (e: JSONException) { null }
        }
    }

    // ------------------------------------------------------------------ GitHub
    data class Repo(val name: String, val stars: Int, val description: String, val language: String)

    suspend fun githubRepos(query: String, n: Int = 3): List<Repo> {
        val token = settings.githubToken.value.ifBlank { vault.utilityKey("github").orEmpty() }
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
