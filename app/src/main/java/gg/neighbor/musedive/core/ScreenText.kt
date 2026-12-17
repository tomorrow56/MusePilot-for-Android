package gg.neighbor.musedive.core

import org.json.JSONArray
import org.json.JSONObject

data class ScreenElement(
    val text: String,
    val x: Double,
    val y: Double,
    val w: Double,
    val h: Double,
    val clickable: Boolean = false,
    val editable: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("text", text)
        .put("x", kotlin.math.round(x * 10.0) / 10.0)
        .put("y", kotlin.math.round(y * 10.0) / 10.0)
        .put("w", kotlin.math.round(w * 10.0) / 10.0)
        .put("h", kotlin.math.round(h * 10.0) / 10.0)
        .put("clickable", clickable)
}

object ScreenTextMatcher {
    fun normalize(s: String): String = s.trim().lowercase()

    fun findMatches(elements: List<ScreenElement>, label: String): List<ScreenElement> {
        val needle = normalize(label)
        if (needle.isEmpty()) return emptyList()
        val exact = elements.filter { normalize(it.text) == needle }
        if (exact.isNotEmpty()) return exact
        return elements.filter { normalize(it.text).contains(needle) }
    }

    fun findAny(elements: List<ScreenElement>, labels: List<String>): ScreenElement? {
        for (label in labels) {
            val match = findMatches(elements, label).firstOrNull()
            if (match != null) return match
        }
        return null
    }

    fun toJsonArray(elements: List<ScreenElement>): JSONArray {
        val arr = JSONArray()
        for (e in elements) arr.put(e.toJson())
        return arr
    }

    fun fingerprint(elements: List<ScreenElement>): String =
        elements.joinToString("\n") {
            "${it.text}@${it.x.toInt() / 8},${it.y.toInt() / 8}"
        }
}
