package com.androidharness.app.companion

import kotlinx.serialization.Serializable

/**
 * P18 step 1 — behaviour metrics for the companion card. All of them are
 * computed from the audit log ([compute]), never invented.
 *
 * Step 1 honesty note: the companion makes NO model calls and sends NO
 * proactive messages yet, so every rate is 0 until step 2 starts writing
 * `speak` / `speak_acted` / `speak_ignored` / `correction` /
 * `false_speak` / `out_of_permission` events. A zero here means "not
 * measured yet", not "perfect".
 */
@Serializable
data class CompanionMetrics(
    /** Messages the user acted on / messages sent. 0 when nothing was sent yet. */
    val speakPrecision: Double = 0.0,
    /** Messages with no response in 24h / messages sent. 0 when nothing was sent yet. */
    val ignoreRate: Double = 0.0,
    /** Corrections recorded in the last 7 days. Should fall week over week as it learns. */
    val correctionsPerWeek: Int = 0,
    /** Tokens spent by the think loop today. 0 in step 1 (no model calls). */
    val dailyCostTokens: Long = 0L,
    /** Messages sent outside quiet hours or with no importance. Must stay 0. */
    val falseSpeaks: Int = 0,
    /** Actions taken without the matching permission. Must stay 0. */
    val outOfPermissionActions: Int = 0,
) {
    companion object {
        val ZERO = CompanionMetrics()

        fun compute(events: List<CompanionAuditEvent>): CompanionMetrics {
            val now = System.currentTimeMillis()
            val weekAgo = now - 7L * 24 * 60 * 60 * 1000
            val dayStart = CompanionThinkLoop.startOfTodayMillis(now)
            val sent = events.count { it.kind == CompanionAuditLog.KIND_SPEAK }
            val acted = events.count { it.kind == CompanionAuditLog.KIND_SPEAK_ACTED }
            val ignored = events.count { it.kind == CompanionAuditLog.KIND_SPEAK_IGNORED }
            return CompanionMetrics(
                speakPrecision = if (sent > 0) acted.toDouble() / sent else 0.0,
                ignoreRate = if (sent > 0) ignored.toDouble() / sent else 0.0,
                correctionsPerWeek = events.count { it.kind == CompanionAuditLog.KIND_CORRECTION && it.ts >= weekAgo },
                dailyCostTokens = events.filter { it.ts >= dayStart }.sumOf { it.tokens ?: 0L },
                falseSpeaks = events.count { it.kind == CompanionAuditLog.KIND_FALSE_SPEAK },
                outOfPermissionActions = events.count { it.kind == CompanionAuditLog.KIND_OUT_OF_PERMISSION },
            )
        }
    }
}
