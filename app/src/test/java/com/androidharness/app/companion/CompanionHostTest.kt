package com.androidharness.app.companion

import com.androidharness.app.data.AppSettings
import com.androidharness.app.evolve.DayUsage
import com.androidharness.app.evolve.ModelUsage
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P18 step 1 — [CompanionHost.wake]:
 * (a) toggle OFF writes nothing anywhere;
 * (b) first ON creates the chat, reads the digest, writes observation +
 *     initial reflection to the audit log and exactly one intro message,
 *     with no notification channel involved;
 * (c) permissions default to all OFF;
 * (d) OFF then ON again keeps the permissions and reuses the old chat.
 */
class CompanionHostTest {

    private val root: File = Files.createTempDirectory("companion-host").toFile()

    private class FakeDeps(
        var enabled: Boolean = false,
        var permissions: Set<String> = emptySet(),
        var sessionId: String? = null,
        var memory: String? = "Suka kopi.",
    ) : CompanionHost.Deps {
        val sessions = LinkedHashMap<String, MutableList<String>>()
        var createdTitles = mutableListOf<String>()
        private var nextId = 1

        override suspend fun settings(): AppSettings =
            AppSettings(companionEnabled = enabled, companionPermissions = permissions, companionSessionId = sessionId)

        override suspend fun setCompanionSessionId(id: String) {
            sessionId = id
        }

        override suspend fun findSession(id: String): Boolean = sessions.containsKey(id)

        override suspend fun createSession(title: String): String {
            val id = "session-${nextId++}"
            sessions[id] = mutableListOf()
            createdTitles += title
            return id
        }

        override suspend fun addAssistantMessage(sessionId: String, text: String) {
            sessions.getValue(sessionId) += text
        }

        override suspend fun collectSnapshot(): CompanionStateSnapshot = CompanionStateSnapshot(
            nowMillis = 1_795_000_000_000L,
            automationSummary = "Backup harian — COMPLETED, 2026-11-30 08:00",
            evolveLastRun = "",
            usageToday = DayUsage("2026-11-30", mapOf(
                "nvidia/nemotron" to ModelUsage(promptTokens = 100, completionTokens = 50, calls = 3, quotaHits = 2),
            )),
            lastError = null,
            workspaceSummary = "2 project",
            memorySummary = memory,
        )
    }

    private fun host(deps: FakeDeps): CompanionHost =
        CompanionHost(deps, CompanionAuditLog.at(root)) { 1_795_000_000_000L }

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `a - toggle OFF writes nothing`() = runBlocking {
        val deps = FakeDeps(enabled = false)
        val result = host(deps).wake()
        assertEquals(CompanionHost.WakeResult.Disabled, result)
        assertTrue(deps.sessions.isEmpty())
        assertFalse(File(root, "companion/audit.jsonl").exists())
    }

    @Test
    fun `b - first ON creates chat, digest, audit and one intro message`() = runBlocking {
        val deps = FakeDeps(enabled = true)
        val result = host(deps).wake()
        assertTrue(result is CompanionHost.WakeResult.Awakened)
        val sessionId = (result as CompanionHost.WakeResult.Awakened).sessionId
        assertEquals("Companion", deps.createdTitles.single())
        assertEquals(sessionId, deps.sessionId)
        // Exactly one message in the chat, and it is the intro — no notification involved.
        assertEquals(listOf(CompanionHost.INTRO_MESSAGE), deps.sessions.getValue(sessionId))
        // Audit log: observation (with the digest) + reflection (from GLOBAL memory) + message.
        val events = CompanionAuditLog.at(root).readAll()
        assertEquals(3, events.size)
        assertEquals(CompanionAuditLog.KIND_OBSERVATION, events[0].kind)
        assertTrue(events[0].detail.contains("2 quota hit"))
        assertTrue(events[0].detail.contains("Backup harian — COMPLETED"))
        assertEquals(CompanionAuditLog.KIND_REFLECTION, events[1].kind)
        assertTrue(events[1].detail.contains("Suka kopi"))
        assertEquals(CompanionAuditLog.KIND_MESSAGE, events[2].kind)
    }

    @Test
    fun `c - permissions default to all OFF`() {
        val defaults = AppSettings()
        assertFalse(defaults.companionEnabled)
        assertTrue(defaults.companionPermissions.isEmpty())
        assertEquals(6, CompanionPermission.all.size)
        CompanionPermission.all.forEach { assertFalse(it.id in defaults.companionPermissions) }
        assertEquals(null, defaults.companionSessionId)
    }

    @Test
    fun `d - OFF then ON again keeps permissions and reuses the old chat`() = runBlocking {
        val deps = FakeDeps(enabled = true, permissions = setOf("read_status", "send_message"))
        val first = host(deps).wake() as CompanionHost.WakeResult.Awakened
        // Turn OFF: wake does nothing, audit untouched.
        deps.enabled = false
        assertEquals(CompanionHost.WakeResult.Disabled, host(deps).wake())
        assertEquals(3, CompanionAuditLog.at(root).readAll().size)
        // Turn ON again: same chat, same permissions, no second greeting.
        deps.enabled = true
        val second = host(deps).wake()
        assertEquals(CompanionHost.WakeResult.Resumed(first.sessionId), second)
        assertEquals(1, deps.sessions.size)
        assertEquals(1, deps.sessions.getValue(first.sessionId).size)
        assertEquals(setOf("read_status", "send_message"), deps.settings().companionPermissions)
        val events = CompanionAuditLog.at(root).readAll()
        assertEquals(4, events.size)
        assertEquals(CompanionAuditLog.KIND_OBSERVATION, events[3].kind)
        assertTrue(events[3].detail.contains("chat lama"))
    }

    @Test
    fun `missing session id recreates the chat`() = runBlocking {
        val deps = FakeDeps(enabled = true, sessionId = "gone")
        val result = host(deps).wake()
        assertTrue(result is CompanionHost.WakeResult.Awakened)
        val id = (result as CompanionHost.WakeResult.Awakened).sessionId
        assertTrue(id != "gone")
        assertEquals(id, deps.sessionId)
        assertEquals(1, deps.sessions.size)
    }
}
