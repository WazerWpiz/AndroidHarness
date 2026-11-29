package com.androidharness.app.evolve

import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P13 — the evolve usage / quota meter ([EvolveUsageStore]): observed
 * usage per day per model, quota hits and fallback hops counted
 * separately, old days pruned, and a corrupt file that reads as empty
 * instead of crashing anything.
 */
class EvolveUsageStoreTest {

    private val root: File = Files.createTempDirectory("usage").toFile()
    private val store = EvolveUsageStore.at(root)

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `recorded calls read back per day and model`() {
        store.recordCall("harness", "model-a", promptTokens = 100, completionTokens = 50)
        store.recordCall("harness", "model-a", promptTokens = 20, completionTokens = 10)
        store.recordCall("nvidia", "model-b", promptTokens = 7, completionTokens = 3)

        val today = store.today()
        val a = today.models["harness/model-a"]!!
        assertEquals(120L, a.promptTokens)
        assertEquals(60L, a.completionTokens)
        assertEquals(2L, a.calls)
        val b = today.models["nvidia/model-b"]!!
        assertEquals(7L, b.promptTokens)
        assertEquals(1L, b.calls)
        assertEquals(today.date, LocalDate.now().toString())
    }

    @Test
    fun `quota hits and hops are counted separately from calls`() {
        store.recordCall("harness", "model-a", promptTokens = 10, completionTokens = 5)
        store.recordQuotaHit("harness", "model-a")
        store.recordQuotaHit("harness", "model-a")
        store.recordHop("harness", "model-a")

        val usage = store.today().models["harness/model-a"]!!
        assertEquals(1L, usage.calls)
        assertEquals(2L, usage.quotaHits)
        assertEquals(1L, usage.fallbackHops)
    }

    @Test
    fun `days older than 30 are pruned on write`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val oldDay = LocalDate.now().minusDays(40).toString()
        val stale = EvolveUsage(
            days = mapOf(
                oldDay to DayUsage(oldDay),
                LocalDate.now().toString() to DayUsage(LocalDate.now().toString()),
            ),
        )
        File(root, "usage.json").writeText(json.encodeToString(EvolveUsage.serializer(), stale))

        store.recordCall("harness", "model-a", promptTokens = 1, completionTokens = 1)

        val days = store.snapshot().days
        assertFalse(days.containsKey(oldDay))
        assertTrue(days.containsKey(LocalDate.now().toString()))
    }

    @Test
    fun `a corrupt or missing file reads as empty and never crashes`() {
        assertEquals(EvolveUsage(), EvolveUsageStore.at(File(root, "missing")).snapshot())

        File(root, "usage.json").writeText("not json {{{")
        assertEquals(EvolveUsage(), store.snapshot())
        assertEquals(emptyMap<String, ModelUsage>(), store.today().models)

        // Recording still works after a corrupt read: the file is replaced.
        store.recordCall("harness", "model-a", promptTokens = 3, completionTokens = 2)
        assertEquals(1L, store.today().models["harness/model-a"]?.calls)
    }

    @Test
    fun `quota heuristic catches the failures the app actually sees`() {
        assertTrue(isQuotaFailureMessage("Harness free quota limit has been exhausted"))
        assertTrue(isQuotaFailureMessage("quota exceeded"))
        assertTrue(isQuotaFailureMessage("HTTP 429 Too Many Requests"))
        assertTrue(isQuotaFailureMessage("insufficient_quota"))
        assertTrue(isQuotaFailureMessage("usage limit reached"))
        assertFalse(isQuotaFailureMessage("connection reset by peer"))
        assertFalse(isQuotaFailureMessage("Model returned an empty response for PROPOSER"))
        assertFalse(isQuotaFailureMessage(""))
    }
}
