package com.androidharness.app.companion

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P18 step 1 — [CompanionMetrics.compute]: honest zeros while the
 * companion never speaks, and correct rates once speak events exist.
 */
class CompanionMetricsTest {

    private fun event(ts: Long, kind: String) = CompanionAuditEvent(ts, kind, "x")

    @Test
    fun `no speak events means honest zeros`() {
        val metrics = CompanionMetrics.compute(listOf(
            event(1L, CompanionAuditLog.KIND_OBSERVATION),
            event(2L, CompanionAuditLog.KIND_REFLECTION),
            event(3L, CompanionAuditLog.KIND_MESSAGE),
        ))
        assertEquals(CompanionMetrics.ZERO, metrics)
    }

    @Test
    fun `speak rates are real fractions`() {
        val metrics = CompanionMetrics.compute(listOf(
            event(1L, CompanionAuditLog.KIND_SPEAK),
            event(2L, CompanionAuditLog.KIND_SPEAK),
            event(3L, CompanionAuditLog.KIND_SPEAK),
            event(4L, CompanionAuditLog.KIND_SPEAK),
            event(5L, CompanionAuditLog.KIND_SPEAK_ACTED),
            event(6L, CompanionAuditLog.KIND_SPEAK_ACTED),
            event(7L, CompanionAuditLog.KIND_SPEAK_IGNORED),
        ))
        assertEquals(0.5, metrics.speakPrecision, 0.001)
        assertEquals(0.25, metrics.ignoreRate, 0.001)
    }

    @Test
    fun `corrections count only the last 7 days`() {
        val now = System.currentTimeMillis()
        val week = 7L * 24 * 60 * 60 * 1000
        val metrics = CompanionMetrics.compute(listOf(
            event(now - week - 1000, CompanionAuditLog.KIND_CORRECTION),
            event(now - 1000, CompanionAuditLog.KIND_CORRECTION),
            event(now, CompanionAuditLog.KIND_FALSE_SPEAK),
            event(now, CompanionAuditLog.KIND_OUT_OF_PERMISSION),
        ))
        assertEquals(1, metrics.correctionsPerWeek)
        assertEquals(1, metrics.falseSpeaks)
        assertEquals(1, metrics.outOfPermissionActions)
        assertEquals(0L, metrics.dailyCostTokens)
    }
}
