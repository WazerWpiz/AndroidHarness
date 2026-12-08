package com.androidharness.app.sessionmemory

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Part A — the review inbox: extracted lessons wait here for
 * approve/reject, duplicates never queue twice, the file survives
 * a restart, and a corrupt file reads as empty.
 */
class PendingLessonStoreTest {

    private val root: File = Files.createTempDirectory("pending").toFile()
    private val store = PendingLessonStore.at(root)

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `add then list returns newest first`() {
        val first = store.add("Run the tests first.", "session-1", now = 1000L)
        val second = store.add("Use tabs for indentation.", "session-1", now = 2000L)
        assertTrue(first != null && second != null)
        val listed = store.list()
        assertEquals(listOf(second!!.id, first!!.id), listed.map { it.id })
        assertEquals("session-1", listed[0].sessionId)
    }

    @Test
    fun `the same text never queues twice`() {
        store.add("Run the tests first.", "session-1", now = 1000L)
        assertNull(store.add("run the tests first.", "session-2", now = 2000L))
        assertEquals(1, store.list().size)
    }

    @Test
    fun `blank text is refused`() {
        assertNull(store.add("   ", "session-1"))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `remove drops only that lesson`() {
        val kept = store.add("Run the tests first.", "session-1")!!
        val dropped = store.add("Use tabs for indentation.", "session-1")!!
        store.remove(dropped.id)
        assertEquals(listOf(kept.id), store.list().map { it.id })
        store.remove("no-such-id")
        assertEquals(1, store.list().size)
    }

    @Test
    fun `the queue survives a new store instance and caps at twenty`() {
        for (i in 0 until 25) {
            store.add("Lesson number $i.", "session-1", now = 1000L + i)
        }
        val reopened = PendingLessonStore.at(root)
        val listed = reopened.list()
        assertEquals(PendingLessonStore.MAX_PENDING, listed.size)
        assertEquals("Lesson number 24.", listed.first().text)
        assertTrue(listed.none { it.text == "Lesson number 0." })
    }

    @Test
    fun `a corrupt file reads as empty`() {
        File(root, "pending-lessons.json").writeText("{ not json")
        assertTrue(PendingLessonStore.at(root).list().isEmpty())
    }
}
