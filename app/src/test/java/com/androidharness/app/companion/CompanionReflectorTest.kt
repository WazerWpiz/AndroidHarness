package com.androidharness.app.companion

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P18 step 2 — [CompanionReflector]: strict JSON in, silence out on
 * anything off-spec. A missing provider fails silently (no crash, no
 * message); a non-null action is rejected — step 2 never acts.
 */
class CompanionReflectorTest {

    private fun reflectorReturning(text: String, tokens: Long = 42L) =
        CompanionReflector(ReflectorCaller { _, _ -> ReflectorCallResult(text, tokens) })

    private fun json(speak: Boolean, importance: Int, message: String = "Ada yang gagal.") =
        """{"speak": $speak, "message": "$message", "reason": "run gagal", "action": null, "importance": $importance}"""

    @Test
    fun `valid speak reply parses with tokens`() = runBlocking {
        val outcome = reflectorReturning(json(true, 8)).reflect("digest", emptyList(), null)
        assertTrue(outcome is ReflectorOutcome.Decided)
        val decision = (outcome as ReflectorOutcome.Decided).decision
        assertEquals(true, decision.speak)
        assertEquals(8, decision.importance)
        assertEquals("Ada yang gagal.", decision.message)
        assertEquals(42L, decision.tokens)
    }

    @Test
    fun `valid silent reply parses`() = runBlocking {
        val outcome = reflectorReturning(json(false, 3, "")).reflect("digest", emptyList(), null)
        assertTrue(outcome is ReflectorOutcome.Decided)
        assertEquals(false, (outcome as ReflectorOutcome.Decided).decision.speak)
    }

    @Test
    fun `prompt carries digest, reflections and memory`() = runBlocking {
        var seenUser = ""
        val reflector = CompanionReflector(ReflectorCaller { _, user ->
            seenUser = user
            ReflectorCallResult(json(false, 2, ""), 0L)
        })
        reflector.reflect("DIGEST-ABC", listOf("refleksi lama"), "Suka kopi.")
        assertTrue(seenUser.contains("DIGEST-ABC"))
        assertTrue(seenUser.contains("refleksi lama"))
        assertTrue(seenUser.contains("Suka kopi."))
    }

    @Test
    fun `invalid JSON stays silent`() = runBlocking {
        val outcome = reflectorReturning("bukan json sama sekali").reflect("digest", emptyList(), null)
        assertTrue(outcome is ReflectorOutcome.Invalid)
    }

    @Test
    fun `empty reply stays silent`() = runBlocking {
        val outcome = reflectorReturning("   ").reflect("digest", emptyList(), null)
        assertTrue(outcome is ReflectorOutcome.Invalid)
    }

    @Test
    fun `non-null action is rejected`() = runBlocking {
        val text = """{"speak": true, "message": "x", "reason": "y", "action": {"kind": "run"}, "importance": 9}"""
        val outcome = reflectorReturning(text).reflect("digest", emptyList(), null)
        assertTrue(outcome is ReflectorOutcome.Invalid)
    }

    @Test
    fun `importance out of range is rejected`() = runBlocking {
        assertTrue(reflectorReturning(json(true, 11)).reflect("digest", emptyList(), null)
            is ReflectorOutcome.Invalid)
        assertTrue(reflectorReturning(json(true, 0)).reflect("digest", emptyList(), null)
            is ReflectorOutcome.Invalid)
    }

    @Test
    fun `speak true with empty message is rejected`() = runBlocking {
        val outcome = reflectorReturning(json(true, 9, "")).reflect("digest", emptyList(), null)
        assertTrue(outcome is ReflectorOutcome.Invalid)
    }

    @Test
    fun `missing provider fails silently as NoProvider`() = runBlocking {
        val reflector = CompanionReflector(ReflectorCaller { _, _ ->
            throw NoProviderException("no provider configured")
        })
        val outcome = reflector.reflect("digest", emptyList(), null)
        assertTrue(outcome is ReflectorOutcome.NoProvider)
    }

    @Test
    fun `other call failures stay silent as Invalid`() = runBlocking {
        val reflector = CompanionReflector(ReflectorCaller { _, _ ->
            throw RuntimeException("network down")
        })
        val outcome = reflector.reflect("digest", emptyList(), null)
        assertTrue(outcome is ReflectorOutcome.Invalid)
    }
}
