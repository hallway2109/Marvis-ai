package com.marvis.ai.core.security

import android.content.Context
import org.json.JSONException
import org.json.JSONObject

/**
 * Reads the build-time encrypted assets (assets/vault/<name>.enc). There are no plaintext skills anywhere on storage:
 * files are decrypted in RAM by the native library, handed to the caller as a byte array, and wiped when the caller is
 * done. Honest limit: this is protection against unzipping the APK. Anything the app can decrypt at runtime, a
 * determined attacker with a debugger on a rooted phone can also reach.
 */
class SkillVault(private val ctx: Context) {

    private fun readAsset(file: String): ByteArray? = try { ctx.assets.open("vault/$file").use { it.readBytes() } } catch (e: Exception) { null }

    /** Skill ids present in the APK (e.g. "humanizer", "youtube-watch"). */
    fun skillIds(): List<String> =
        (ctx.assets.list("vault") ?: emptyArray()).filter { it.startsWith("skills__") && it.endsWith("__SKILL.md.enc") }
            .map { it.removePrefix("skills__").removeSuffix("__SKILL.md.enc") }.sorted()

    /**
     * Decrypts ONE skill (its SKILL.md first, then its reference files) into a single byte array, passes it to [block],
     * and zeroes every buffer afterwards, even when [block] throws. Returns null if the skill is missing or fails to decrypt.
     */
    suspend fun <T> withSkill(skillId: String, block: suspend (ByteArray) -> T): T? {
        val prefix = "skills__${skillId}__"
        val files = (ctx.assets.list("vault") ?: emptyArray()).filter { it.startsWith(prefix) && it.endsWith(".enc") }
            .sortedWith(compareByDescending<String> { it.endsWith("__SKILL.md.enc") }.thenBy { it })
        if (files.isEmpty()) return null

        val parts = ArrayList<ByteArray>()
        var assembled: ByteArray? = null
        try {
            for (f in files) {
                val logical = f.removeSuffix(".enc")
                val blob = readAsset(f) ?: return null
                val plain = NativeVault.decrypt(logical, blob)
                blob.fill(0)
                if (plain == null) return null
                if (!logical.endsWith("__SKILL.md")) {
                    parts += "\n\n## Reference: ${logical.removePrefix(prefix).removeSuffix(".md")}\n".toByteArray()
                }
                parts += plain
            }
            // One exact-size buffer: no growable stream that could keep stale copies. The parts are wiped straight away.
            assembled = ByteArray(parts.sumOf { it.size })
            var off = 0
            for (p in parts) { System.arraycopy(p, 0, assembled, off, p.size); off += p.size; p.fill(0) }
            return block(assembled)
        } finally {
            parts.forEach { it.fill(0) }
            assembled?.fill(0)
        }
    }

    /** Developer-bundled utility keys (Tavily, GitHub), decrypted only when a request needs one. */
    fun utilityKey(name: String): String? {
        val blob = readAsset("keys.json.enc") ?: return null
        val plain = NativeVault.decrypt("keys.json", blob)
        blob.fill(0)
        if (plain == null) return null
        return try {
            JSONObject(String(plain, Charsets.UTF_8)).optString(name).takeIf { it.isNotBlank() }
        } catch (e: JSONException) { null } finally { plain.fill(0) }
    }
}
