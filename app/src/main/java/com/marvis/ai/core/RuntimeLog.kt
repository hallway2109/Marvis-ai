package com.marvis.ai.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The slim live log on the home screen: what the agent is doing right now ("location synced", "clipboard read",
 * "skill: humanizer"). Short lines only. It NEVER holds clipboard text, passwords, codes or anything private.
 */
object RuntimeLog {
    data class Line(val ts: Long, val tag: String, val text: String)

    private val _lines = MutableStateFlow<List<Line>>(emptyList())
    val lines: StateFlow<List<Line>> = _lines.asStateFlow()

    @Synchronized
    fun add(tag: String, text: String) {
        val clean = text.replace('\n', ' ').take(90)
        _lines.value = (_lines.value + Line(System.currentTimeMillis(), tag, clean)).takeLast(40)
    }
}
