package com.marvis.ai.research

import com.marvis.ai.ai.OpenRouterRepository
import com.marvis.ai.live.FreeApis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Autonomous research, FREE sources only:  PLAN -> GATHER (in parallel) -> SYNTHESISE.
 *
 *  1. PLAN: three search angles are made locally (no AI call: free models allow only about 50 requests a day).
 *  2. GATHER: each angle is looked up in parallel in Wikipedia, DuckDuckGo instant answers and Google News RSS
 *     (or GNews / NewsData.io if you added their free key), plus GitHub for programming topics.
 *     A source that fails or returns nothing is simply skipped.
 *  3. SYNTHESISE: ONE free-model call writes a spoken summary and a structured report using ONLY what was found,
 *     and Marvis appends the list of sources actually used.
 */
class ResearchEngine(private val repo: OpenRouterRepository, private val apis: FreeApis) {

    data class Finding(val source: String, val title: String, val text: String, val url: String?)
    data class Report(val topic: String, val summary: String, val body: String, val sourcesUsed: List<String>)

    private val techTopic = Regex("\\b(code|coding|programming|library|framework|sdk|api|open source|github|python|kotlin|java|javascript|typescript|rust|android|software|developer|algorithm|machine learning)\\b", RegexOption.IGNORE_CASE)

    /** @param wikiLang Wikipedia language code (en, hi, ja...). @param languageName language the report is written in. */
    suspend fun run(topic: String, languageName: String, wikiLang: String, progress: (String) -> Unit): Report = coroutineScope {
        val queries = listOf(topic, "$topic latest news", "$topic pros and cons")
        progress("Searching ${queries.size} angles in Wikipedia, DuckDuckGo and the news")

        val gate = Semaphore(3)                                   // at most 3 lookups at once
        val tech = techTopic.containsMatchIn(topic)
        val jobs = ArrayList<kotlinx.coroutines.Deferred<List<Finding>>>()
        for (q in queries) {
            jobs += async { gate.withPermit { wiki(q, wikiLang) } }
            jobs += async { gate.withPermit { duck(q) } }
            jobs += async { gate.withPermit { news(q) } }
        }
        if (tech) jobs += async { gate.withPermit { github(topic) } }
        val findings = jobs.awaitAll().flatten().distinctBy { it.source + it.title }
        if (findings.isEmpty()) throw IllegalStateException("none of the free sources returned anything. Check your internet connection")

        val bySource = findings.groupingBy { it.source }.eachCount().entries.joinToString(", ") { "${it.key} ${it.value}" }
        progress("Found ${findings.size} results ($bySource). Writing the report")
        synthesise(topic, findings, languageName)
    }

    // ---------------- sources ----------------

    private suspend fun <T> safe(default: T, block: suspend () -> T): T =
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { default }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private suspend fun news(q: String): List<Finding> = safe(emptyList()) {
        val heads = apis.news(q, 4)
        if (heads.isEmpty()) emptyList()
        else listOf(Finding("News", q, heads.joinToString("\n") { "- ${it.title}" + if (it.source.isNotBlank()) " (${it.source})" else "" }, null))
    }

    private suspend fun wiki(q: String, lang: String): List<Finding> = safe(emptyList()) {
        val host = "https://$lang.wikipedia.org"
        val search = apis.get("$host/w/api.php?action=query&list=search&srsearch=${enc(q)}&srlimit=2&format=json") ?: return@safe emptyList()
        val hits = JSONObject(search).optJSONObject("query")?.optJSONArray("search") ?: return@safe emptyList()
        val out = ArrayList<Finding>()
        for (i in 0 until minOf(2, hits.length())) {
            val title = hits.getJSONObject(i).optString("title")
            if (title.isBlank()) continue
            val sum = apis.get("$host/api/rest_v1/page/summary/${enc(title.replace(' ', '_'))}") ?: continue
            val j = JSONObject(sum)
            val text = j.optString("extract")
            if (text.isNotBlank()) {
                out += Finding("Wikipedia", title, text.take(1000), j.optJSONObject("content_urls")?.optJSONObject("desktop")?.optString("page"))
            }
        }
        out
    }

    private suspend fun duck(q: String): List<Finding> = safe(emptyList()) {
        val body = apis.get("https://api.duckduckgo.com/?q=${enc(q)}&format=json&no_html=1&skip_disambig=1") ?: return@safe emptyList()
        val j = JSONObject(body)
        val out = ArrayList<Finding>()
        val abs = j.optString("AbstractText")
        if (abs.isNotBlank()) out += Finding("DuckDuckGo", j.optString("Heading").ifBlank { q }, abs.take(1000), j.optString("AbstractURL").ifBlank { null })
        val related = j.optJSONArray("RelatedTopics")
        if (related != null) {
            val texts = (0 until minOf(3, related.length())).mapNotNull { related.optJSONObject(it)?.optString("Text")?.takeIf { t -> t.isNotBlank() } }
            if (texts.isNotEmpty()) out += Finding("DuckDuckGo", "Related to $q", texts.joinToString("\n") { "- $it" }.take(900), null)
        }
        out
    }

    private suspend fun github(topic: String): List<Finding> = safe(emptyList()) {
        val repos = apis.githubRepos(topic, 4)
        if (repos.isEmpty()) emptyList()
        else listOf(Finding("GitHub", "Top repositories for $topic",
            repos.joinToString("\n") { "- ${it.name} (${it.stars} stars${if (it.language.isNotBlank()) ", ${it.language}" else ""}): ${it.description}" },
            "https://github.com/search?q=${enc(topic)}&type=repositories"))
    }

    // ---------------- synthesise ----------------

    private suspend fun synthesise(topic: String, findings: List<Finding>, languageName: String): Report {
        val material = findings.mapIndexed { i, f ->
            "[${i + 1}] ${f.source} - ${f.title}\n${f.text.take(1200)}"
        }.joinToString("\n\n").take(12_000)

        val c = repo.ask(
            system = "You are a careful research analyst. Write in $languageName. Use ONLY the numbered findings; if sources disagree " +
                "or the data is thin, say so. Output exactly two parts.\n" +
                "SUMMARY: 4 to 6 plain sentences that can be read aloud (no markdown, no lists).\n" +
                "REPORT: a markdown report with the headings Overview, Key findings (bullet points with facts), " +
                "Different viewpoints and caveats, and What to do next. Do not write a sources section.",
            user = "Topic: $topic\n\nFindings:\n$material", maxTokens = 1500, effort = "low")

        val text = c.text
        val s = text.indexOf("SUMMARY:", ignoreCase = true)
        val r = text.indexOf("REPORT:", ignoreCase = true)
        val summary = if (s >= 0 && r > s) text.substring(s + 8, r).trim()
                      else text.split(Regex("(?<=[.!?])\\s+")).take(4).joinToString(" ").trim()
        val body = (if (r >= 0) text.substring(r + 7) else text).trim()

        val used = findings.map { f -> "${f.source}: ${f.title}" + (f.url?.let { " ($it)" } ?: "") }.distinct()
        val full = body + "\n\n## Sources used\n" + used.joinToString("\n") { "- $it" }
        return Report(topic, summary, full, used)
    }
}
