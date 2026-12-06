package com.androidharness.app.companion

import com.androidharness.app.evolve.DayUsage
import com.androidharness.app.evolve.ModelUsage
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P18 step 2 — [CompanionObserver.score]: the deterministic rule table.
 * No model, no Android: a fresh failure is 8, the first quota hit of the
 * day is 6, a new error is 5, a normal completion is 2, and anything
 * already seen in the last observation scores 0.
 */
class CompanionObserverTest {

    private val now: Long = ZonedDateTime.of(2026, 11, 30, 12, 0, 0, 0, ZoneId.systemDefault())
        .toInstant().toEpochMilli()
    private val yesterday: Long = now - 24L * 60 * 60 * 1000

    private fun snapshot(
        summary: String = "",
        error: String? = null,
        quotaHits: Long = 0,
    ) = CompanionStateSnapshot(
        nowMillis = now,
        automationSummary = summary,
        usageToday = DayUsage("2026-11-30", mapOf("p/m" to ModelUsage(quotaHits = quotaHits))),
        lastError = error,
    )

    private fun observation(detail: String, ts: Long = now - 1_000) =
        CompanionAuditEvent(ts, CompanionAuditLog.KIND_OBSERVATION, detail)

    private fun digest(summary: String = "", quotaHits: Long = 0, error: String? = null): String {
        val s = snapshot(summary, error, quotaHits)
        return CompanionDigest.build(s)
    }

    @Test
    fun `fresh failure scores 8`() {
        val score = CompanionObserver.score(snapshot("Backup — FAILED, 2026-11-30 11:00"), emptyList(), now)
        assertEquals(8, score.value)
    }

    @Test
    fun `fresh blocked scores 8`() {
        val score = CompanionObserver.score(snapshot("Backup — BLOCKED, 2026-11-30 11:00"), emptyList(), now)
        assertEquals(8, score.value)
    }

    @Test
    fun `failure already seen scores 0`() {
        val summary = "Backup — FAILED, 2026-11-30 11:00"
        val score = CompanionObserver.score(
            snapshot(summary), listOf(observation(digest(summary))), now)
        assertEquals(0, score.value)
    }

    @Test
    fun `first quota hit today scores 6`() {
        val score = CompanionObserver.score(snapshot(quotaHits = 1), emptyList(), now)
        assertEquals(6, score.value)
    }

    @Test
    fun `second quota hit today scores 0`() {
        val score = CompanionObserver.score(
            snapshot(quotaHits = 2), listOf(observation(digest(quotaHits = 1))), now)
        assertEquals(0, score.value)
    }

    @Test
    fun `quota hit seen only yesterday still scores 6 today`() {
        val score = CompanionObserver.score(
            snapshot(quotaHits = 1), listOf(observation(digest(quotaHits = 2), ts = yesterday)), now)
        assertEquals(6, score.value)
    }

    @Test
    fun `new error scores 5`() {
        val score = CompanionObserver.score(snapshot(error = "disk penuh"), emptyList(), now)
        assertEquals(5, score.value)
    }

    @Test
    fun `error already seen scores 0`() {
        val score = CompanionObserver.score(
            snapshot(error = "disk penuh"), listOf(observation(digest(error = "disk penuh"))), now)
        assertEquals(0, score.value)
    }

    @Test
    fun `normal completion scores 2`() {
        val score = CompanionObserver.score(
            snapshot("Backup — COMPLETED, 2026-11-30 11:00"), emptyList(), now)
        assertEquals(2, score.value)
    }

    @Test
    fun `completion already seen scores 0`() {
        val summary = "Backup — COMPLETED, 2026-11-30 11:00"
        val score = CompanionObserver.score(
            snapshot(summary), listOf(observation(digest(summary))), now)
        assertEquals(0, score.value)
    }

    @Test
    fun `nothing new scores 0`() {
        assertEquals(0, CompanionObserver.score(snapshot(), emptyList(), now).value)
    }

    @Test
    fun `failure beats quota hit and error`() {
        val score = CompanionObserver.score(
            snapshot("Backup — FAILED, 2026-11-30 11:00", error = "disk penuh", quotaHits = 1),
            emptyList(), now)
        assertEquals(8, score.value)
    }
}
