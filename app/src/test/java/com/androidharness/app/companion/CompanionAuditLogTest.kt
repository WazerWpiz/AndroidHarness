package com.androidharness.app.companion

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P18 step 1 — [CompanionAuditLog]: append/read round-trip, the 500-line
 * cap, corrupt lines skipped, missing file reads as empty.
 */
class CompanionAuditLogTest {

    private val root: File = Files.createTempDirectory("companion-audit").toFile()
    private val log = CompanionAuditLog.at(root)

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `missing file reads as empty`() {
        assertTrue(log.readAll().isEmpty())
        assertFalse(File(root, "companion/audit.jsonl").exists())
    }

    @Test
    fun `append and read round-trip in order`() {
        log.append(CompanionAuditEvent(1L, CompanionAuditLog.KIND_OBSERVATION, "first"))
        log.append(CompanionAuditEvent(2L, CompanionAuditLog.KIND_REFLECTION, "second"))
        val events = log.readAll()
        assertEquals(2, events.size)
        assertEquals("first", events[0].detail)
        assertEquals(CompanionAuditLog.KIND_REFLECTION, events[1].kind)
        assertEquals(2L, events[1].ts)
    }

    @Test
    fun `cap keeps the newest 500 lines`() {
        repeat(505) { i -> log.append(CompanionAuditEvent(i.toLong(), CompanionAuditLog.KIND_OBSERVATION, "n=$i")) }
        val events = log.readAll()
        assertEquals(CompanionAuditLog.MAX_LINES, events.size)
        assertEquals("n=5", events.first().detail)
        assertEquals("n=504", events.last().detail)
    }

    @Test
    fun `corrupt lines are skipped, not fatal`() {
        val file = File(root, "companion/audit.jsonl").apply {
            parentFile?.mkdirs()
            writeText("{\"ts\":1,\"kind\":\"observation\",\"detail\":\"good\"}\n{not json\n{\"ts\":2,\"kind\":\"message\",\"detail\":\"also good\"}\n")
        }
        assertTrue(file.exists())
        val events = log.readAll()
        assertEquals(2, events.size)
        assertEquals("good", events[0].detail)
        assertEquals("also good", events[1].detail)
    }
}
