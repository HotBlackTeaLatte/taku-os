package org.agentos.assistant

import org.json.JSONArray
import org.json.JSONObject

private var checks = 0
private fun check(value: Boolean, message: String) { checks++; if (!value) throw AssertionError(message) }

private const val THREAD = "10000000-0000-4000-8000-000000000001"
private const val ASK = "a0000000-0000-4000-8000-00000000000a"
private const val CONFIRM = "b0000000-0000-4000-8000-00000000000b"

private fun pending(key: String, method: String, arguments: JSONObject, thread: String = THREAD) = JSONObject()
    .put("key", key).put("method", method).put("askedAt", 1L).put("answerBy", 2L)
    .put("params", JSONObject().put("threadId", thread).put("turnId", "turn").put("arguments", arguments))

fun main() {
    val list = JSONArray()
        .put(pending(ASK, "phone/askUser", JSONObject().put("question", "Which joint?")))
        .put(pending(CONFIRM, "phone/confirmAction", JSONObject().put("title", "Move the arm")))
        .put(pending("not-a-key", "phone/askUser", JSONObject().put("question", "x")))
        .put(pending(ASK.replace('a', 'c'), "phone/askUser", JSONObject().put("question", "x"), thread = "bad-thread"))
        .put(JSONObject().put("key", ASK))
    val questions = TaskQuestionPlan.parse(list)
    check(questions.map { it.key } == listOf(ASK, CONFIRM), "Only well-formed cards become notifications: $questions")
    check(questions[0].text == "Which joint?" && !questions[0].confirmation, "ask_user shows its question")
    check(questions[1].text == "Move the arm" && questions[1].confirmation, "confirm_action shows its title")
    check(questions[0].threadId == THREAD, "The notification opens the question's conversation")
    check(TaskQuestionPlan.parse(null).isEmpty(), "No reply means nothing pending")

    // A new question is posted; one already showing is not re-posted, so it alerts only once.
    val first = TaskQuestionPlan.plan(questions.take(1), emptySet())
    check(first.first.map { it.key } == listOf(ASK) && first.second.isEmpty(), "New question is posted")
    val showing = setOf(TaskQuestionPlan.TAG_PREFIX + ASK, "workspace-revocation-x")
    val again = TaskQuestionPlan.plan(questions, showing)
    check(again.first.map { it.key } == listOf(CONFIRM) && again.second.isEmpty(), "Showing question is left alone: $again")
    // Answered, rejected, turn ended or broker restarted: the card is gone from the list, so it is withdrawn.
    val answered = TaskQuestionPlan.plan(emptyList(), showing)
    check(answered.first.isEmpty() && answered.second == setOf(TaskQuestionPlan.TAG_PREFIX + ASK),
        "Withdraws only question notices: $answered")
    println("TaskQuestionPlanTest: $checks checks passed")
}
