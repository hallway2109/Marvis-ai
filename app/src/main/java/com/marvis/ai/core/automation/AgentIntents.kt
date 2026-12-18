package com.marvis.ai.core.automation

import com.marvis.ai.ai.Intents

enum class ClipMode { RUN, HUMANIZE, SUMMARIZE }
enum class VisionMode { OCR, DESCRIBE }
enum class ProtocolMode(val label: String) { STUDY("Study mode"), GAMING("Gaming mode"), NIGHT("Night protocol"), NORMAL("Normal mode") }

/** Voice commands for the agent features. Parsed locally from the user's own words; the AI model never triggers them. */
sealed interface AgentIntent {
    data class Clipboard(val mode: ClipMode) : AgentIntent
    data class Vision(val mode: VisionMode) : AgentIntent
    data class LearnStart(val name: String) : AgentIntent
    data object LearnStop : AgentIntent
    data object LearnList : AgentIntent
    data class LearnDelete(val name: String) : AgentIntent
    /** [explicit] = the user said "workflow / routine / macro / replay"; otherwise the brain only runs it if such a name exists. */
    data class Replay(val name: String, val explicit: Boolean) : AgentIntent
    data class Protocol(val mode: ProtocolMode) : AgentIntent
}

object AgentParser {
    private val I = RegexOption.IGNORE_CASE
    private val NAME_NOISE = Regex("^(?:the |my |a )?(?:workflow |routine |macro )?(?:called |named |as )?", I)

    private fun clean(name: String) = name.replace(NAME_NOISE, "").trim().take(40)

    fun parse(text: String): AgentIntent? {
        val t = Intents.norm(text)
        if (t.isEmpty() || t.split(' ').size > 14) return null

        // ---- one-word protocol modes
        Regex("^(?:please )?(?:activate |start |enable |switch to |turn on |enter |engage |run )?(study|gaming|game|night)(?: protocol| mode)(?: on)?$").matchEntire(t)?.let {
            return AgentIntent.Protocol(when (it.groupValues[1]) { "study" -> ProtocolMode.STUDY; "night" -> ProtocolMode.NIGHT; else -> ProtocolMode.GAMING })
        }
        if (Regex("^(?:please )?(?:end|exit|stop|disable|deactivate|turn off|leave|cancel) (?:the )?(?:study |gaming |game |night )?(?:protocol|mode)$|^(?:normal|default|regular) mode$|^back to normal$|^end protocol$").matches(t)) {
            return AgentIntent.Protocol(ProtocolMode.NORMAL)
        }

        // ---- Watch & Learn
        Regex("^(?:please )?(?:start )?(?:learning|recording) (?:this )?(.+)$|^(?:please )?learn this (?:as |called |named )?(.+)$|^(?:please )?watch and learn (.+)$").matchEntire(t)?.let { m ->
            val n = clean(m.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty())
            if (n.isNotEmpty() && n !in setOf("mode", "now")) return AgentIntent.LearnStart(n)
        }
        if (Regex("^(?:please )?(?:stop|finish|end|save) (?:learning|recording|the recording|the workflow|this workflow)$|^done learning$").matches(t)) return AgentIntent.LearnStop
        if (Regex("^(?:what|which|list|show)(?: are)?(?: my| all)? (?:workflows|routines|macros)(?: do i have)?$").matches(t)) return AgentIntent.LearnList
        Regex("^(?:please )?(?:delete|remove|forget) (?:the |my )?(?:workflow|routine|macro) (.+)$").matchEntire(t)?.let {
            return AgentIntent.LearnDelete(clean(it.groupValues[1]))
        }
        Regex("^(?:please )?(?:run|replay|play|start|do|execute) (?:the |my )?(?:workflow|routine|macro) (.+)$|^(?:please )?(?:replay|redo) (.+)$").matchEntire(t)?.let { m ->
            val n = clean(m.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty())
            if (n.isNotEmpty()) return AgentIntent.Replay(n, explicit = true)
        }

        // ---- smart clipboard
        if (Regex("^(?:please )?humani[sz]e (?:my |the |this )?(?:clipboard|copied text|copy|text i copied|what i copied|this|it)$").matches(t)) return AgentIntent.Clipboard(ClipMode.HUMANIZE)
        if (Regex("^(?:please )?(?:run|process|use|execute) (?:my |the )?(?:clipboard|copied (?:text|link|code|url)|what i copied)$").matches(t)) return AgentIntent.Clipboard(ClipMode.RUN)
        if (Regex("^(?:please )?(?:summari[sz]e|explain|read|watch|review) (?:my |the |this )?(?:clipboard|copied (?:text|link|code|url|video)|link i copied|video i copied|what i copied)$|^watch (?:this|the copied) (?:video|link)$").matches(t)) return AgentIntent.Clipboard(ClipMode.SUMMARIZE)

        // ---- camera vision (screen questions never reach here: they end in "on my screen")
        if (Regex("^(?:please )?(?:read|scan)(?: this| that| the)?(?: text| page| book| note| notes| paper| sign| document| label| error)(?: to me| aloud)?(?: with (?:the |my )?camera)?$|^what(?: is|s)? written (?:here|on this|there)$|^ocr$|^(?:scan|read) (?:with|using) (?:the |my )?camera$|^camera read$").matches(t)) return AgentIntent.Vision(VisionMode.OCR)
        if (Regex("^what do you see$|^what am i looking at$|^describe (?:this|what you see|the scene|my surroundings|what s in front of me)$|^(?:look|see) (?:at )?(?:this|that|what s in front of me)$|^identify (?:this|that)$|^what is (?:this|that) (?:object|thing|plant|animal|product)$|^what(?: is|s)? in front of me$").matches(t)) return AgentIntent.Vision(VisionMode.DESCRIBE)

        // ---- generic "run <name>" / "do <name>": only meaningful if such a workflow is saved (the brain checks)
        Regex("^(?:please )?(?:run|do|play|replay) (?:the |my )?(.+?)(?: workflow| routine| macro)?$").matchEntire(t)?.let {
            val n = clean(it.groupValues[1])
            if (n.isNotEmpty() && n.split(' ').size <= 4) return AgentIntent.Replay(n, explicit = false)
        }
        return null
    }
}
