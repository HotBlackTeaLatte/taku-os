package org.agentos.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.agentos.assistant.TaskQuestionPlan.Question
import org.agentos.assistant.TaskQuestionPlan.TAG_PREFIX
import org.json.JSONObject

/**
 * One audible notification per unanswered ask_user / confirm_action card, so a task waiting on
 * the user is heard even when the phone is locked. The broker's pending list is the only source:
 * every reconcile posts what is pending and withdraws everything else.
 */
object TaskQuestionNotifications {
    const val CHANNEL = "task_questions"
    private const val ID = 7
    private const val GROUP = "taku-questions"
    /** Not under [TAG_PREFIX], so reconcile never mistakes it for a question. */
    private const val SUMMARY_TAG = "task-questions-summary"

    /**
     * Reads the broker and reconciles; returns the keys now shown, or null if either step failed.
     * Call off the main thread. A failed read proves nothing about the cards, so it leaves every
     * notification as it is; the broker sends again until a reconcile succeeds.
     */
    @JvmStatic
    fun refresh(context: Context): List<String>? {
        val reply = try {
            NativeClient.exchange(JSONObject().put("op", "pendingPhoneQuestions"), 5_000)
        } catch (_: Exception) {
            return null
        }
        val pending = reply.optJSONArray("requests") ?: return null
        val questions = TaskQuestionPlan.parse(pending)
        reconcile(context, questions)
        return questions.map { it.key }
    }

    @JvmStatic
    fun reconcile(context: Context, questions: List<Question>) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(context, manager)
        val showing = manager.activeNotifications.mapNotNull { it.tag }.filter { it.startsWith(TAG_PREFIX) }.toSet()
        val (post, cancel) = TaskQuestionPlan.plan(questions, showing)
        for (tag in cancel) manager.cancel(tag, ID)
        for (question in post) manager.notify(TAG_PREFIX + question.key, ID, build(context, question))
        // A group without a summary is folded by Android into the app's alerting section, whose
        // collapsed row opens the launcher page; a real summary keeps the questions together and
        // opens the oldest one's conversation.
        if (questions.isEmpty()) manager.cancel(SUMMARY_TAG, ID)
        else if (post.isNotEmpty() || cancel.isNotEmpty() || SUMMARY_TAG !in manager.activeNotifications.mapNotNull { it.tag })
            manager.notify(SUMMARY_TAG, ID, build(context, questions.first(), summary = true))
    }

    private fun ensureChannel(context: Context, manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.task_questions_channel),
            NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.task_questions_channel_description)
        })
    }

    /**
     * The notification never carries the question: whatever the phone's lock-screen setting, it
     * shows only that Taku has a question, and the card itself is read after unlocking. Questions
     * share one group with its own summary, so Android does not fold them into Taku's other notices.
     */
    private fun build(context: Context, question: Question, summary: Boolean = false): Notification {
        val open = Intent(context, PanelActivity::class.java)
            .setData(Uri.fromParts(if (summary) "taku-question-summary" else "taku-question", question.key, null))
            .putExtra("conversationId", question.threadId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val link = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(context.getString(R.string.task_question_title))
            .setContentText(context.getString(R.string.task_question_text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setGroup(GROUP)
            .setGroupSummary(summary)
            // Each question alerts once; the summary never adds a second sound.
            .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            .setContentIntent(link)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .build()
    }
}
