package com.marvis.ai.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONException
import org.json.JSONObject

/**
 * One saved login. [pkg] (and [host] for browsers) are remembered at save time so the password is only ever typed into
 * the same app or website it came from. A phishing screen in another app gets nothing.
 */
data class VaultEntry(val label: String, val username: String, val password: String, val pkg: String, val host: String)

/**
 * Encrypted password vault: EncryptedSharedPreferences, whose keys and values are AES-256 encrypted with a master key held
 * in the Android Keystore. If encryption can't be set up on a phone, the vault is simply unavailable. It never falls back
 * to plain text. Passwords are never logged, never shown in captions, never sent to the AI.
 */
class VaultStore(ctx: Context) {
    private val prefs: SharedPreferences? = try {
        val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(ctx, "marvis_vault", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    } catch (e: Exception) { null }

    val available: Boolean get() = prefs != null

    private val _labels = MutableStateFlow(readLabels())
    /** Only the service names, never the secrets. */
    val labels: StateFlow<List<String>> = _labels.asStateFlow()

    private fun norm(label: String) = label.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

    fun save(e: VaultEntry): Boolean {
        val p = prefs ?: return false
        val n = norm(e.label)
        if (n.isEmpty() || e.password.isEmpty()) return false
        val j = JSONObject().put("label", e.label.trim()).put("u", e.username).put("p", e.password)
            .put("pkg", e.pkg).put("host", e.host)
        p.edit().putString("e:$n", j.toString()).apply()
        _labels.value = readLabels()
        return true
    }

    /** Exact name first; otherwise a single unambiguous partial match ("face" -> Facebook). Never guesses between two. */
    fun get(label: String): VaultEntry? {
        val p = prefs ?: return null
        val n = norm(label)
        if (n.isEmpty()) return null
        p.getString("e:$n", null)?.let { return parse(it) }
        if (n.length < 3) return null
        val hits = p.all.entries.filter { (k, v) ->
            k.startsWith("e:") && v is String && (k.removePrefix("e:").contains(n) || n.contains(k.removePrefix("e:")))
        }
        return if (hits.size == 1) parse(hits.first().value as String) else null
    }

    /** Is there already a saved login for this app? (Used to avoid nagging.) */
    fun hasPackage(pkg: String): Boolean =
        prefs?.all?.values?.any { (it as? String)?.let { s -> parse(s)?.pkg == pkg } == true } == true

    fun delete(label: String): Boolean {
        val p = prefs ?: return false
        val e = get(label) ?: return false
        p.edit().remove("e:${norm(e.label)}").apply()
        _labels.value = readLabels()
        return true
    }

    private fun readLabels(): List<String> =
        prefs?.all?.entries?.filter { it.key.startsWith("e:") }
            ?.mapNotNull { (it.value as? String)?.let { s -> parse(s)?.label } }?.sorted() ?: emptyList()

    private fun parse(s: String): VaultEntry? = try {
        val j = JSONObject(s)
        VaultEntry(j.optString("label"), j.optString("u"), j.optString("p"), j.optString("pkg"), j.optString("host"))
    } catch (e: JSONException) { null }
}
