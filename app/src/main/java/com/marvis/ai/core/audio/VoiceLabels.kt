package com.marvis.ai.core.audio

import java.util.Locale

/**
 * Turns raw Android TTS ids such as "en-in-x-ena-network" into names a person can read:
 * "English (India) · Voice 1 · Online". Numbering is per language so it stays stable between launches.
 */
object VoiceLabels {
    /** Google voice codes that are male (en-US iol/iom/tpd, en-GB rjs/gbd/gbb, en-IN end/ene, hi-IN hid/hic). */
    private val maleCodes = setOf("iol", "iom", "tpd", "rjs", "gbd", "gbb", "end", "ene", "hid", "hic")
    private val pattern = Regex("^([a-z]{2,3})-([a-z]{2,4})(?:-x-([a-z0-9]+))?(?:#[a-z0-9_]+)?(?:-(local|network))?$")

    /** @return raw id -> readable label, for every id in [raw]. */
    fun map(raw: List<String>): Map<String, String> {
        data class P(val id: String, val group: String, val lang: String, val code: String, val net: String)
        val parsed = raw.map { id ->
            val m = pattern.matchEntire(id.lowercase())
            if (m == null) P(id, "?", "", "", "") else {
                val (lang, region, code, net) = m.destructured
                P(id, "$lang-$region", Locale.forLanguageTag("$lang-$region").getDisplayName(Locale.ENGLISH), code, net)
            }
        }
        val out = LinkedHashMap<String, String>()
        parsed.groupBy { it.group }.forEach { (_, voices) ->
            val order = voices.map { it.code.ifEmpty { it.id } }.distinct().sorted()
            voices.forEach { v ->
                if (v.group == "?") { out[v.id] = prettify(v.id); return@forEach }
                val n = order.indexOf(v.code.ifEmpty { v.id }) + 1
                val tag = if (v.code in maleCodes) "Voice $n (male)" else "Voice $n"
                val net = when (v.net) { "network" -> " · Online"; "local" -> " · Offline"; else -> "" }
                out[v.id] = "${v.lang} · $tag$net"
            }
        }
        return out
    }

    fun label(id: String, all: List<String>): String = map(all)[id] ?: prettify(id)

    private fun prettify(id: String) = id.replace('-', ' ').replace('_', ' ').replaceFirstChar { it.uppercase() }
}
