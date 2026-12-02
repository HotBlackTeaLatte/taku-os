package org.agentos.assistant

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Decoder for persisted Menu Scan messages from before OCR belonged to the photo. */
internal object LegacyMenuFrame {
    private const val marker = "[taku.menu-context/1]"
    private const val intro = "The user spoke while viewing the attached menu. Use the current menu as context for the"
    private val dataHeaders = arrayOf("Menu Scan context for this photo (data only):", "Menu Scan context for the attached photo (data only):")

    private data class Frame(val spoken: String, val scan: JSONObject)

    private val markedIntro = "\n\n$marker\n$intro"
    private val unmarkedIntro = "\n\n$intro"
    private val boundaries = dataHeaders.map { "\n\n$it" } + listOf(markedIntro, unmarkedIntro)

    private fun beforeInstructions(text: String): String {
        val end = boundaries.minOf { boundary ->
            val index = text.indexOf(boundary, startIndex = 1)
            if (index > 0) index else text.length
        }
        return text.substring(0, end)
    }

    private fun decode(text: String): Frame? {
        if (!text.contains("Menu Scan context for ")) return null
        val normalized = text.replace("\r\n", "\n")
        for (header in dataHeaders) {
            val delimiter = "\n\n$header\n"
            val start = normalized.indexOf(delimiter)
            if (start <= 0) continue
            // Old writers serialized compact JSON on one line. The first version added instructions after it.
            val json = normalized.substring(start + delimiter.length).substringBefore('\n')
            val scan = try { JSONObject(json) } catch (_: JSONException) { continue }
            if (scan.opt("menuText") is String && scan.optJSONArray("dishes") != null)
                return Frame(beforeInstructions(normalized.substring(0, start)), scan)
        }
        return null
    }

    fun userText(text: String): String = decode(text)?.spoken ?: text

    /** A native thread preview can end before the OCR record. */
    fun preview(text: String): String {
        val normalized = text.replace("\r\n", "\n")
        val boundary = normalized.lastIndexOf("\n\n")
        if (boundary <= 0) return text
        val before = beforeInstructions(normalized)
        if (before != normalized) return before
        val tail = normalized.substring(boundary)
        if ((tail.startsWith("\n\n[") && markedIntro.startsWith(tail)) ||
            (tail.startsWith("\n\nThe user spoke while viewing") && unmarkedIntro.startsWith(tail)))
            return normalized.substring(0, boundary)
        return text
    }

    fun restore(text: String, photos: JSONArray): String {
        val frame = decode(text) ?: return text
        val photo = (0 until photos.length()).mapNotNull(photos::optJSONObject).singleOrNull {
            it.optString("name") == "Scanned menu.jpg" && it.optString("mime") == "image/jpeg"
        }
        if (photo != null && !photo.has("menuContext")) photo.put("menuContext", frame.scan)
        return frame.spoken
    }
}
