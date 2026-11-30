package com.androidharness.app.companion

import com.androidharness.app.evolve.DayUsage
import com.androidharness.app.evolve.ModelUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P18 step 1 — [CompanionDigest]: the digest is deterministic, carries
 * the real numbers (quota hits, calls, tokens), and never exceeds its
 * 2.000-character cap, even with huge inputs.
 */
class CompanionDigestTest {

    private fun snapshot(
        automationSummary: String = "Backup harian — COMPLETED, 2026-11-30 08:00",
        evolveLastRun: String = "",
        quotaHits: Long = 2L,
        calls: Long = 3L,
        lastError: String? = "Quota hit on nemotron",
        memorySummary: String? = null,
    ) = CompanionStateSnapshot(
        nowMillis = 1_795_000_000_000L,
        automationSummary = automationSummary,
        evolveLastRun = evolveLastRun,
        usageToday = DayUsage("2026-11-30", mapOf(
            "nvidia/nemotron" to ModelUsage(promptTokens = 100, completionTokens = 50, calls = calls, quotaHits = quotaHits),
        )),
        lastError = lastError,
        workspaceSummary = "2 project",
        memorySummary = memorySummary,
    )

    @Test
    fun `digest carries the real numbers`() {
        val text = CompanionDigest.build(snapshot())
        assertTrue(text.contains("3 panggilan"))
        assertTrue(text.contains("150 token"))
        assertTrue(text.contains("2 quota hit"))
        assertTrue(text.contains("Backup harian — COMPLETED"))
        assertTrue(text.contains("Quota hit on nemotron"))
        assertTrue(text.contains("2 project"))
    }

    @Test
    fun `empty sources say so plainly`() {
        val text = CompanionDigest.build(snapshot(automationSummary = "", lastError = null))
        assertTrue(text.contains("belum pernah jalan"))
        assertTrue(text.contains("belum ada run"))
        assertTrue(text.contains("tidak ada"))
    }

    @Test
    fun `digest never exceeds the cap`() {
        val huge = snapshot(automationSummary = "x".repeat(5000), lastError = "y".repeat(5000))
        assertTrue(CompanionDigest.build(huge).length <= CompanionDigest.MAX_CHARS)
    }

    @Test
    fun `initial reflection quotes global memory`() {
        val reflection = CompanionDigest.initialReflection("Suka kopi. Punya HP Redmi.")
        assertTrue(reflection.contains("Suka kopi"))
    }

    @Test
    fun `initial reflection admits empty memory`() {
        val reflection = CompanionDigest.initialReflection(null)
        assertTrue(reflection.contains("belum ada"))
        val blank = CompanionDigest.initialReflection("   ")
        assertTrue(blank.contains("belum ada"))
    }

    @Test
    fun `initial reflection is capped`() {
        val reflection = CompanionDigest.initialReflection("z".repeat(5000))
        assertTrue(reflection.length <= 900)
    }
}
