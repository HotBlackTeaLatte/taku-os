package org.agentos.agent.home.assistant

import org.json.JSONObject

/**
 * Budgets for unprompted screen remarks in one Live Talk session. Two layers: the vision evaluation
 * (at most one in flight, at least [MIN_EVAL_INTERVAL_MS] apart, at most [MAX_EVALS_PER_10_MIN] in any
 * ten minutes, whether or not it decides to speak) and the spoken remark (cooldown, `maxPer10Min`,
 * exponential back-off while remarks are ignored, no topic twice in ten minutes). Its [json] is the
 * non-private diagnostic Live Talk publishes; it never holds screen content.
 */
internal class LiveProactiveGate(private val clock: () -> Long) {
  var style = "off"; private set
  var cooldownSec = 45; private set
  var maxPer10Min = 4; private set
  /** The engine can watch the screen (system build with CAPTURE_VIDEO_OUTPUT). */
  var available = false; private set
  private var unavailableReason = "NOT_CONNECTED"
  private val evals = ArrayDeque<Long>()
  private val spoken = ArrayDeque<Long>()
  private val topics = LinkedHashMap<String, Long>()
  private var lastEvalAt = Long.MIN_VALUE / 2
  private var lastSpokenAt = 0L
  var inFlight = false; private set
  var consecutiveIgnores = 0; private set
  var cooldownUntil = 0L; private set
  /** A remark waiting to learn whether the user answers it within [REPLY_WINDOW_MS]. */
  private var replyDeadline = 0L
  var lastOutcome = "none"; private set
  var lastReason = ""; private set

  fun configure(style: String, cooldownSec: Int, maxPer10Min: Int, available: Boolean, reason: String) {
    this.style = style; this.cooldownSec = cooldownSec; this.maxPer10Min = maxPer10Min
    this.available = available; unavailableReason = reason.ifBlank { if (available) "" else "UNAVAILABLE" }
    if (style == "off") note("off", "STYLE_OFF")
  }

  /** Lost connection or session end: nothing is in flight and nothing can be evaluated. */
  fun disconnected() { available = false; unavailableReason = "NOT_CONNECTED"; inFlight = false; replyDeadline = 0L }

  /**
   * Reserves one evaluation now, or returns why not. [blocker] is the conversation's own reason to stay
   * quiet (locked, someone speaking, a task being sent, media, standby).
   */
  fun admit(blocker: String?): String? {
    val now = clock()
    tick()
    prune(now)
    val reason = when {
      style == "off" -> "STYLE_OFF"
      !available -> unavailableReason
      blocker != null -> blocker
      inFlight -> "EVALUATION_IN_FLIGHT"
      now < cooldownUntil -> "COOLDOWN"
      spoken.size >= maxPer10Min -> "SPOKEN_BUDGET"
      now - lastEvalAt < MIN_EVAL_INTERVAL_MS -> "EVALUATION_INTERVAL"
      evals.size >= MAX_EVALS_PER_10_MIN -> "EVALUATION_BUDGET"
      else -> null
    }
    if (reason != null) { note("skipped", reason); return reason }
    inFlight = true; lastEvalAt = now; evals.addLast(now)
    note("evaluating", "")
    return null
  }

  /** The evaluation finished; [outcome] and [reason] are diagnostic only. */
  fun evaluated(outcome: String, reason: String) { inFlight = false; note(outcome, reason) }

  fun recentTopics(): List<String> { prune(clock()); return topics.keys.toList().takeLast(8) }
  fun duplicate(topicKey: String): Boolean { prune(clock()); return topicKey.isNotBlank() && topicKey in topics }

  /** The engine spoke the remark. */
  fun spoke(topicKey: String) {
    val now = clock()
    spoken.addLast(now); lastSpokenAt = now
    if (topicKey.isNotBlank()) topics[topicKey] = now
    replyDeadline = now + REPLY_WINDOW_MS
    cooldownUntil = now + cooldownMs()
    note("spoken", "")
  }

  /** The user spoke or typed: a remark answered within the window resets the back-off. */
  fun userActivity() {
    if (replyDeadline != 0L && clock() <= replyDeadline) {
      replyDeadline = 0L; consecutiveIgnores = 0
      cooldownUntil = lastSpokenAt + cooldownMs()
    }
  }

  /** A remark nobody answered within the window counts as ignored and doubles the cooldown (≤ 300 s). */
  fun tick() {
    if (replyDeadline != 0L && clock() > replyDeadline) {
      replyDeadline = 0L
      consecutiveIgnores++
      cooldownUntil = lastSpokenAt + cooldownMs()
    }
  }

  fun cooldownMs(): Long = minOf(MAX_COOLDOWN_SEC.toLong(), cooldownSec.toLong() shl minOf(consecutiveIgnores, 8)) * 1000L

  fun note(outcome: String, reason: String) { lastOutcome = outcome; lastReason = reason }

  private fun prune(now: Long) {
    while (evals.isNotEmpty() && now - evals.first() >= WINDOW_MS) evals.removeFirst()
    while (spoken.isNotEmpty() && now - spoken.first() >= WINDOW_MS) spoken.removeFirst()
    topics.entries.removeAll { now - it.value >= WINDOW_MS }
  }

  fun json(): JSONObject {
    val now = clock()
    prune(now)
    return JSONObject().put("style", style).put("available", available)
      .put("lastOutcome", lastOutcome).put("lastReason", lastReason)
      .put("spokenInWindow", spoken.size).put("evalsInWindow", evals.size)
      .put("consecutiveIgnores", consecutiveIgnores).put("cooldownUntilMs", if (cooldownUntil > now) cooldownUntil else JSONObject.NULL)
  }

  companion object {
    const val MIN_EVAL_INTERVAL_MS = 15_000L
    const val MAX_EVALS_PER_10_MIN = 16
    const val WINDOW_MS = 600_000L
    const val REPLY_WINDOW_MS = 15_000L
    const val MAX_COOLDOWN_SEC = 300
    /** An evaluation answered later than this is about a screen the user has already left. */
    const val EVALUATION_DEADLINE_MS = 4_000L
    val STYLES = listOf("off", "helpful", "companion")
  }
}
