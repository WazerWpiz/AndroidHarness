package com.androidharness.app.companion

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * P18 step 2 — the deterministic observer. NO model call: it reads the
 * state snapshot plus the last audit events and scores how important the
 * current situation looks, from RULES (not from a model):
 *
 * - 8: a run/automation FAILED or BLOCKED since the last cycle.
 * - 6: the first quota hit of the day.
 * - 5: a new last error.
 * - 2: a run completed normally.
 * - 0: nothing new.
 *
 * "Since the last cycle" is decided against the most recent observation
 * event in the audit log: its detail holds the previous cycle's digest,
 * so the same failure, error or completed run is never scored twice.
 * Pure and unit-testable (no Android).
 */
object CompanionObserver {
    /** At or above this the reflector is worth one (small) model call. */
    const val REFLECT_THRESHOLD = 5

    /** At or above this the model may be heard at all (see the speak gate). */
    const val SPEAK_SCORE_THRESHOLD = 7

    data class Score(val value: Int, val reason: String)

    fun score(
        snapshot: CompanionStateSnapshot,
        events: List<CompanionAuditEvent>,
        nowMillis: Long,
    ): Score {
        val lastObservation = events.lastOrNull { it.kind == CompanionAuditLog.KIND_OBSERVATION }
        // Only today's digest counts as "already seen": yesterday's quota
        // hits do not make today's first hit any less new.
        val seenToday = lastObservation != null && isSameLocalDay(lastObservation.ts, nowMillis)
        val seen = if (seenToday) lastObservation!!.detail else ""
        val summary = snapshot.automationSummary

        if (summary.contains("FAILED") || summary.contains("BLOCKED")) {
            if (!seen.contains(summary)) return Score(8, "automation failed or blocked")
        }
        val quotaHits = snapshot.usageToday.models.values.sumOf { it.quotaHits }
        if (quotaHits > 0 && quotaHitsIn(seen) == 0L) {
            return Score(6, "first quota hit today")
        }
        val error = snapshot.lastError?.trim().orEmpty()
        if (error.isNotBlank() && !seen.contains(error.take(300))) {
            return Score(5, "new error")
        }
        if (summary.contains("COMPLETED") || summary.contains("PASSED")) {
            if (!seen.contains(summary)) return Score(2, "run completed normally")
        }
        return Score(0, "nothing new")
    }

    private fun quotaHitsIn(detail: String): Long =
        Regex("""(\d+) quota hit""").find(detail)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

    private fun isSameLocalDay(a: Long, b: Long): Boolean {
        val zone = ZoneId.systemDefault()
        val dayA = LocalDateTime.ofInstant(Instant.ofEpochMilli(a), zone).toLocalDate()
        val dayB = LocalDateTime.ofInstant(Instant.ofEpochMilli(b), zone).toLocalDate()
        return dayA == dayB
    }
}
