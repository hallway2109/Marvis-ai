package com.marvis.ai.ai

import org.json.JSONObject

/**
 * Safe string read. org.json on Android returns the TEXT "null" for a JSON null (the model sometimes writes
 * {"query": null}), which then got typed into search boxes and spoken aloud. This returns [def] instead.
 */
fun JSONObject.str(key: String, def: String = ""): String {
    if (!has(key) || isNull(key)) return def
    val v = optString(key, def)
    return if (v.equals("null", ignoreCase = true)) def else v
}
