package com.androidharness.app.companion

import com.androidharness.app.data.AppSettings
import com.androidharness.app.evolve.DayUsage
import com.androidharness.app.evolve.ModelUsage
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P18 step 2 — [CompanionThinkLoop.think]: the when-to-speak gate in
 * every condition. Speak needs ALL of: observer score >= 7, reflector
 * importance >= 7, the SEND_MESSAGE permission, no quiet hours, and no
 * companion message in the last 4 hours. Anything else is silence with
 * an audited reason, and master OFF leaves no trace at all.
 */
class CompanionThinkLoopTest {

    private val root: File = Files.createTempDirectory("companion-think").toFile()
    // Today at noon local time (not a fixed date): CompanionMetrics
    // computes "today" from the real clock, so fake audit events must
    // fall on the real today for the daily-cost assertion to hold.
    private val now: Long = ZonedDateTime.now(ZoneId.systemDefault())
        .withHour(12).withMinute(0).withSecond(0).withNano(0).toInstant().toEpochMilli()
    private val hour = 60L * 60 * 1000

    private class FakeDeps(
        var enabled: Boolean = true,
        var permissions: Set<String> = setOf("send_message"),
        var sessionId: String? = "s1",
        var failed: Boolean = true,
        var quotaHits: Long = 0,
    ) : CompanionHost.Deps {
        val sessions = LinkedHashMap<String, MutableList<String>>()
        init { sessions["s1"] = mutableListOf() }

        override suspend fun settings(): AppSettings =
            AppSettings(companionEnabled = enabled, companionPermissions = permissions, companionSessionId = sessionId)

        override suspend fun setCompanionSessionId(id: String) { sessionId = id }
        override suspend fun findSession(id: String): Boolean = sessions.containsKey(id)
        override suspend fun createSession(title: String): String = "never"
        override suspend fun addAssistantMessage(sessionId: String, text: String) {
            sessions.getValue(sessionId) += text
        }

        override suspend fun collectSnapshot(): CompanionStateSnapshot = CompanionStateSnapshot(
            nowMillis = 1_795_000_000_000L,
            automationSummary = if (failed) "Backup — FAILED, 2026-11-30 11:00" else "Backup — COMPLETED, 2026-11-30 11:00",
            evolveLastRun = "",
            usageToday = DayUsage("2026-11-30",
                if (quotaHits > 0) mapOf("p/m" to ModelUsage(quotaHits = quotaHits)) else emptyMap()),
            lastError = if (failed) "disk penuh" else null,
            workspaceSummary = "1 project",
            memorySummary = "Suka kopi.",
        )
    }

    private fun json(speak: Boolean, importance: Int) =
        """{"speak": $speak, "message": "Backup gagal.", "reason": "run gagal", "action": null, "importance": $importance}"""

    private class FakeCaller(var text: String) : ReflectorCaller {
        var calls = 0
        override suspend fun call(systemPrompt: String, userText: String): ReflectorCallResult {
            calls++
            return ReflectorCallResult(text, 123L)
        }
    }

    private fun loop(
        deps: FakeDeps,
        caller: ReflectorCaller,
        localTime: (Long) -> Pair<Int, Int> = { _ -> 12 to 0 },
    ): CompanionThinkLoop = CompanionThinkLoop(
        deps, CompanionAuditLog.at(root), CompanionReflector(caller),
        clock = { now }, localTime = localTime,
    )

    private fun events() = CompanionAuditLog.at(root).readAll()

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `master OFF leaves no trace`() = runBlocking {
        val deps = FakeDeps(enabled = false)
        val caller = FakeCaller(json(true, 9))
        assertEquals(ThinkResult.Disabled, loop(deps, caller).think(CompanionSignal.SWEEP))
        assertEquals(0, caller.calls)
        assertFalse(File(root, "companion/audit.jsonl").exists())
        assertTrue(deps.sessions.getValue("s1").isEmpty())
    }

    @Test
    fun `low observer score stays silent without a model call`() = runBlocking {
        val deps = FakeDeps(failed = false)
        val caller = FakeCaller(json(true, 9))
        val result = loop(deps, caller).think(CompanionSignal.RUN_COMPLETED)
        assertTrue(result is ThinkResult.Silent)
        assertEquals(0, caller.calls)
        assertTrue(deps.sessions.getValue("s1").isEmpty())
        assertTrue(events().any { it.kind == CompanionAuditLog.KIND_DECISION && it.detail.contains("below") })
    }

    @Test
    fun `daily cap stays silent without a model call`() = runBlocking {
        val audit = CompanionAuditLog.at(root)
        repeat(6) {
            audit.append(CompanionAuditEvent(now - 1000, CompanionAuditLog.KIND_DECISION,
                "reflector call: speak=false, importance=2, reason=x"))
        }
        val caller = FakeCaller(json(true, 9))
        val result = loop(FakeDeps(), caller).think(CompanionSignal.SWEEP)
        assertTrue(result is ThinkResult.Silent)
        assertEquals(0, caller.calls)
        assertTrue(events().any { it.detail.contains("daily reflector cap") })
    }

    @Test
    fun `reflector saying no stays silent`() = runBlocking {
        val deps = FakeDeps()
        val caller = FakeCaller(json(false, 3))
        assertTrue(loop(deps, caller).think(CompanionSignal.RUN_FAILED) is ThinkResult.Silent)
        assertEquals(1, caller.calls)
        assertTrue(deps.sessions.getValue("s1").isEmpty())
    }

    @Test
    fun `invalid reflector JSON stays silent`() = runBlocking {
        val caller = FakeCaller("bukan json")
        assertTrue(loop(FakeDeps(), caller).think(CompanionSignal.RUN_FAILED) is ThinkResult.Silent)
        assertTrue(events().none { it.kind == CompanionAuditLog.KIND_SPEAK })
    }

    @Test
    fun `no provider stays silent`() = runBlocking {
        val caller = ReflectorCaller { _, _ -> throw NoProviderException("no provider configured") }
        val result = loop(FakeDeps(), caller).think(CompanionSignal.RUN_FAILED)
        assertTrue(result is ThinkResult.Silent)
        assertTrue(events().any { it.detail.contains("no provider") })
        assertTrue(events().none { it.kind == CompanionAuditLog.KIND_SPEAK })
    }

    @Test
    fun `low reflector importance stays silent`() = runBlocking {
        val caller = FakeCaller(json(true, 5))
        assertTrue(loop(FakeDeps(), caller).think(CompanionSignal.RUN_FAILED) is ThinkResult.Silent)
        assertTrue(events().any { it.detail.contains("importance 5 below") })
    }

    @Test
    fun `low observer score with high importance stays silent`() = runBlocking {
        // First quota hit scores 6: above the reflect threshold (so the
        // reflector IS called) but below the speak score of 7, so the
        // model cannot talk its way past the code gate.
        val deps = FakeDeps(failed = false, quotaHits = 1)
        val caller = FakeCaller(json(true, 9))
        val result = loop(deps, caller).think(CompanionSignal.QUOTA_HIT)
        assertTrue(result is ThinkResult.Silent)
        assertEquals(1, caller.calls)
        assertTrue(deps.sessions.getValue("s1").isEmpty())
        assertTrue(events().any { it.detail.contains("observer score 6 below 7") })
    }

    @Test
    fun `no send_message permission stays silent`() = runBlocking {
        val deps = FakeDeps(permissions = setOf("read_status"))
        val caller = FakeCaller(json(true, 9))
        assertTrue(loop(deps, caller).think(CompanionSignal.RUN_FAILED) is ThinkResult.Silent)
        assertTrue(events().any { it.detail.contains("send_message permission") })
    }

    @Test
    fun `quiet hours stay silent`() = runBlocking {
        val caller = FakeCaller(json(true, 9))
        val result = loop(FakeDeps(), caller, localTime = { _ -> 22 to 15 }).think(CompanionSignal.RUN_FAILED)
        assertTrue(result is ThinkResult.Silent)
        assertTrue(events().any { it.detail.contains("quiet hours") })
    }

    @Test
    fun `message less than 4 hours ago stays silent`() = runBlocking {
        CompanionAuditLog.at(root).append(
            CompanionAuditEvent(now - 1 * hour, CompanionAuditLog.KIND_SPEAK, "lama"))
        val caller = FakeCaller(json(true, 9))
        assertTrue(loop(FakeDeps(), caller).think(CompanionSignal.RUN_FAILED) is ThinkResult.Silent)
        assertTrue(events().any { it.detail.contains("less than 4 hours") })
    }

    @Test
    fun `missing chat stays silent and creates nothing`() = runBlocking {
        val deps = FakeDeps(sessionId = "gone")
        val caller = FakeCaller(json(true, 9))
        assertTrue(loop(deps, caller).think(CompanionSignal.RUN_FAILED) is ThinkResult.Silent)
        assertEquals(1, deps.sessions.size)
        assertTrue(events().any { it.detail.contains("no companion chat") })
    }

    @Test
    fun `all gates pass speaks once and audits tokens`() = runBlocking {
        val deps = FakeDeps()
        val caller = FakeCaller(json(true, 9))
        val result = loop(deps, caller).think(CompanionSignal.RUN_FAILED)
        assertTrue(result is ThinkResult.Spoke)
        assertEquals(listOf("Backup gagal."), deps.sessions.getValue("s1"))
        val all = events()
        assertEquals(1, all.count { it.kind == CompanionAuditLog.KIND_SPEAK })
        assertEquals(1, all.count { it.kind == CompanionAuditLog.KIND_MESSAGE })
        val call = all.single { it.detail.startsWith(CompanionThinkLoop.REFLECTOR_CALL_PREFIX) }
        assertEquals(123L, call.tokens)
        assertEquals(123L, CompanionMetrics.compute(all).dailyCostTokens)
    }

    @Test
    fun `quiet hours boundary 21-30 is quiet, 06-30 is not`() {
        assertTrue(CompanionThinkLoop.isQuietHour(21, 30))
        assertTrue(CompanionThinkLoop.isQuietHour(2, 0))
        assertTrue(CompanionThinkLoop.isQuietHour(6, 29))
        assertFalse(CompanionThinkLoop.isQuietHour(21, 29))
        assertFalse(CompanionThinkLoop.isQuietHour(6, 30))
        assertFalse(CompanionThinkLoop.isQuietHour(12, 0))
    }
}
