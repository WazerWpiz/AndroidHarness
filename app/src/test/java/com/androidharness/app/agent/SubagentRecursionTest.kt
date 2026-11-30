package com.androidharness.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P17: the chat agent's recursion policy — pure functions, no engine needed. */
class SubagentRecursionTest {

    @Test
    fun `spawning needs the toggle on, a foreground run, and depth below the max`() {
        assertTrue(SubagentRecursion.canSpawn(enabled = true, background = false, depth = 0, maxDepthSetting = 1))
        assertTrue(SubagentRecursion.canSpawn(enabled = true, background = false, depth = 1, maxDepthSetting = 2))
        // Toggle off: never.
        assertFalse(SubagentRecursion.canSpawn(enabled = false, background = false, depth = 0, maxDepthSetting = 2))
        // Background runs are read-only: never.
        assertFalse(SubagentRecursion.canSpawn(enabled = true, background = true, depth = 0, maxDepthSetting = 2))
        // At the max depth: no further nesting.
        assertFalse(SubagentRecursion.canSpawn(enabled = true, background = false, depth = 1, maxDepthSetting = 1))
        assertFalse(SubagentRecursion.canSpawn(enabled = true, background = false, depth = 2, maxDepthSetting = 2))
    }

    @Test
    fun `settings clamp into the hard caps`() {
        assertEquals(1, SubagentRecursion.effectiveMaxDepth(0))
        assertEquals(1, SubagentRecursion.effectiveMaxDepth(1))
        assertEquals(2, SubagentRecursion.effectiveMaxDepth(2))
        assertEquals(2, SubagentRecursion.effectiveMaxDepth(99))
        assertEquals(1, SubagentRecursion.effectiveMaxSubcallsPerTurn(0))
        assertEquals(8, SubagentRecursion.effectiveMaxSubcallsPerTurn(8))
        assertEquals(8, SubagentRecursion.effectiveMaxSubcallsPerTurn(99))
    }

    @Test
    fun `rate-limit errors are recognised`() {
        assertTrue(SubagentRecursion.isRateLimitError("HTTP 429 Too Many Requests"))
        assertTrue(SubagentRecursion.isRateLimitError("rate limit exceeded, try again in 5 seconds"))
        assertTrue(SubagentRecursion.isRateLimitError("quota exhausted for today"))
        assertFalse(SubagentRecursion.isRateLimitError("file not found"))
        assertFalse(SubagentRecursion.isRateLimitError(""))
    }

    @Test
    fun `backoff follows 1s 2s 4s`() {
        assertEquals(1_000L, SubagentRecursion.backoffMs(1))
        assertEquals(2_000L, SubagentRecursion.backoffMs(2))
        assertEquals(4_000L, SubagentRecursion.backoffMs(3))
        assertEquals(4_000L, SubagentRecursion.backoffMs(9))
    }

    @Test
    fun `a sub-call answer is capped at 32KB with a note`() {
        assertEquals("short", SubagentRecursion.truncateAnswer("short"))
        val long = "x".repeat(40_000)
        val cut = SubagentRecursion.truncateAnswer(long)
        assertTrue(cut.length <= 32_000 + 60)
        assertTrue(cut.startsWith("x".repeat(32_000)))
        assertTrue("[answer truncated to 32,000 characters]" in cut)
    }
}
