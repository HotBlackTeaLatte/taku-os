package org.agentos.assistant

import org.json.JSONArray
import org.json.JSONObject

/** Which question notifications should show, from the broker's pending list. No Android types. */
object TaskQuestionPlan {
    const val TAG_PREFIX = "task-question:"
    private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** What a pending card shows: the key that identifies it and the thread that opens it. */
    data class Question(val key: String, val threadId: String, val confirmation: Boolean, val text: String)

    /** Parses the broker's `pendingPhoneQuestions` reply; malformed entries are skipped, not shown. */
    @JvmStatic
    fun parse(pending: JSONArray?): List<Question> {
        if (pending == null) return emptyList()
        return buildList {
            for (i in 0 until pending.length()) {
                val request = pending.optJSONObject(i) ?: continue
                val key = request.optString("key")
                val params = request.optJSONObject("params") ?: continue
                val thread = params.optString("threadId")
                if (!UUID.matches(key) || !UUID.matches(thread)) continue
                val confirmation = request.optString("method") == "phone/confirmAction"
                val arguments = params.optJSONObject("arguments") ?: JSONObject()
                add(Question(key, thread, confirmation, arguments.optString(if (confirmation) "title" else "question").take(160)))
            }
        }
    }

    /** Questions to post and tags to cancel, given the tags already showing. */
    @JvmStatic
    fun plan(questions: List<Question>, showing: Set<String>): Pair<List<Question>, Set<String>> {
        val wanted = questions.associateBy { TAG_PREFIX + it.key }
        return wanted.filterKeys { it !in showing }.values.toList() to
            showing.filter { it.startsWith(TAG_PREFIX) && it !in wanted }.toSet()
    }
}
