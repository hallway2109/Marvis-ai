package com.marvis.ai.core.skills

import android.content.Context
import com.marvis.ai.core.RuntimeLog
import com.marvis.ai.core.automation.ClipMode
import com.marvis.ai.core.network.BrainClient
import com.marvis.ai.core.network.Turn
import com.marvis.ai.core.security.SkillVault
import com.marvis.ai.live.FreeApis

class SkillResult(val ok: Boolean, val output: String, val spoken: String)

/** Picks the ONE skill a request needs. A lightweight keyword router: no extra AI call, nothing else is decrypted. */
object SkillRouter {
    private val YT = Regex("https?://(?:www\\.|m\\.)?(?:youtube\\.com/(?:watch\\?[^\\s]*v=|shorts/|live/)|youtu\\.be/)[\\w-]{6,}[^\\s]*", RegexOption.IGNORE_CASE)
    private val URL = Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE)

    enum class Kind { YOUTUBE, URL, CODE, TEXT }

    fun youtubeUrl(text: String): String? = YT.find(text)?.value
    fun url(text: String): String? = URL.find(text)?.value

    fun kindOf(text: String): Kind {
        val t = text.trim()
        if (YT.containsMatchIn(t)) return Kind.YOUTUBE
        if (URL.matches(t) || (URL.containsMatchIn(t) && t.length < 400)) return Kind.URL
        val codeSignals = listOf("{", "}", ";", "=>", "def ", "fun ", "class ", "import ", "function ", "#include", "</", "()", "->", "```")
        if (t.lines().size > 1 && codeSignals.count { t.contains(it) } >= 3) return Kind.CODE
        return Kind.TEXT
    }

    /** "humanize: <text>" or a pasted YouTube link with "watch/summarize": returns (skillId, payload) or null. */
    fun inline(text: String): Pair<String, String>? {
        Regex("^\\s*(?:please\\s+)?(?:humani[sz]e|make (?:this|it) sound (?:human|natural))[:,]?\\s+(.{20,})$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(text)?.let { return "humanizer" to it.groupValues[1].trim() }
        youtubeUrl(text)?.let { u ->
            if (Regex("\\b(watch|summari[sz]e|what(?:'s| is) (?:this|the) video|explain)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) return "youtube-watch" to u
        }
        return null
    }
}

/**
 * Runs skills. The skill text exists only as decrypted bytes: it is streamed straight into the request body and wiped
 * the moment the answer is back. Smart clipboard: read the clipboard (via the UI-less bridge), route it, run it, and put
 * the result back on the clipboard without opening Marvis.
 */
class SkillEngine(
    private val ctx: Context, private val vault: SkillVault, private val client: BrainClient, private val apis: FreeApis,
) {
    private val base = "You are Marvis's skill runner. Follow the skill below exactly. Answer in the user's language."

    /** Runs one named skill on [payload]. Null if the skill isn't in the vault or fails to decrypt. */
    suspend fun run(skillId: String, payload: String, instruction: String = "Apply the skill to the following content."): String? {
        RuntimeLog.add("skill", "Running skill: $skillId")
        return vault.withSkill(skillId) { bytes ->
            client.complete(listOf(Turn("user", "$instruction\n\n$payload")), base, maxTokens = 900, effort = "low", skill = bytes).text
        }
    }

    suspend fun runClipboard(mode: ClipMode): SkillResult {
        RuntimeLog.add("clipboard", "Reading clipboard")
        val clip = ClipboardBridge.read(ctx)?.trim()
        if (clip.isNullOrEmpty()) return SkillResult(false, "", "Your clipboard is empty.")
        RuntimeLog.add("clipboard", "Clipboard read (${clip.length} characters)")      // never the content itself
        val kind = SkillRouter.kindOf(clip)

        val out: String? = when {
            mode == ClipMode.HUMANIZE -> run("humanizer", clip, "Rewrite this text so it sounds natural.")
            kind == SkillRouter.Kind.YOUTUBE -> {
                val url = SkillRouter.youtubeUrl(clip)!!
                val ctxText = apis.youtubeContext(url) ?: "URL: $url\n(No page details could be fetched.)"
                run("youtube-watch", ctxText, "Explain what this YouTube video is about.")
            }
            kind == SkillRouter.Kind.URL -> {
                val page = apis.readLink(SkillRouter.url(clip)!!)
                if (page == null) null
                else client.ask("Summarize web pages in 4 short sentences a person can listen to. Use only the text given.", page, 400).text
            }
            kind == SkillRouter.Kind.CODE ->
                client.complete(listOf(Turn("user", "Review this code. Name any bug first, then the fix, briefly:\n\n$clip")),
                    "You are a careful senior engineer. Be brief. Put code in fenced blocks.", 900, "low", coding = true).text
            mode == ClipMode.RUN -> run("humanizer", clip, "Rewrite this text so it sounds natural.")
            else -> client.ask("Summarize the text in 3 short sentences. Use only what is given.", clip, 350).text
        }
        if (out.isNullOrBlank()) return SkillResult(false, "", "I couldn't process the clipboard. Check your connection and try again.")
        ClipboardBridge.write(ctx, out)
        RuntimeLog.add("clipboard", "Result copied back to the clipboard")
        return SkillResult(true, out, "Done. The result is on your clipboard.")
    }
}
