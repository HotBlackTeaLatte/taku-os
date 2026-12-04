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

    /**
     * Reads the broker and reconciles; true only if both succeeded. Call off the main thread. A
     * failed read proves nothing about the cards, so it leaves every notification as it is; the
     * broker sends again until a reconcile succeeds.
     */
    @JvmStatic
    fun refresh(context: Context): Boolean {
        val reply = try {
            NativeClient.exchange(JSONObject().put("op", "pendingPhoneQuestions"), 5_000)
        } catch (_: Exception) {
            return false
        }
        val pending = reply.optJSONArray("requests") ?: return false
        reconcile(context, TaskQuestionPlan.parse(pending))
        return true
    }

    @JvmStatic
    fun reconcile(context: Context, questions: List<Question>) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(context, manager)
        val showing = manager.activeNotifications.mapNotNull { it.tag }.filter { it.startsWith(TAG_PREFIX) }.toSet()
        val (post, cancel) = TaskQuestionPlan.plan(questions, showing)
        for (tag in cancel) manager.cancel(tag, ID)
        for (question in post) manager.notify(TAG_PREFIX + question.key, ID, build(context, question))
    }

    private fun ensureChannel(context: Context, manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.task_questions_channel),
            NotificationManager.IMPORTANCE_HIGH).apply {
            description = context.getString(R.string.task_questions_channel_description)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
    }

    private fun build(context: Context, question: Question): Notification {
        val title = context.getString(if (question.confirmation) R.string.task_question_confirm_title else R.string.task_question_title)
        val open = Intent(context, PanelActivity::class.java)
            .setData(Uri.fromParts("taku-question", question.key, null))
            .putExtra("conversationId", question.threadId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val link = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE)
        // The lock screen shows only that Taku is asking; the question itself needs an unlock.
        val public = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(context.getString(R.string.task_question_title))
            .build()
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(question.text)
            .setStyle(Notification.BigTextStyle().bigText(question.text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setContentIntent(link)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .build()
    }
}
