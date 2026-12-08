package com.androidharness.app.sessionmemory

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.evolve.EvolveModelCaller
import com.androidharness.app.evolve.EvolveRole
import com.androidharness.app.evolve.LessonStore
import com.androidharness.app.evolve.ModelCallResult
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Part A — the coordinator end to end: a greeting-only session
 * extracts nothing; a tool-using session queues 1–3 lessons for
 * review and never re-extracts the same work; approving saves into
 * the existing LessonStore, rejecting discards.
 */
class SessionMemoryCoordinatorTest {

    private val root: File = Files.createTempDirectory("session-memory").toFile()
    private val recorder = SessionTraceRecorder.at(File(root, "session-traces"))
    private val pending = PendingLessonStore.at(File(root, "session-traces"))
    private val lessonStore = LessonStore.at(File(root, "evolve"))
    private val sessionId = "123e4567-e89b-12d3-a456-426614174000"

    private class FakeCaller(var answer: String = "") : EvolveModelCaller {
        var calls = 0
        override suspend fun isConfigured(role: EvolveRole): Boolean = true
        override suspend fun complete(
            role: EvolveRole, system: String, user: String, maxOutputTokens: Int,
        ): ModelCallResult {
            calls++
            return ModelCallResult(answer, 10L, 5L, "test/model")
        }
    }

    private fun coordinator(caller: EvolveModelCaller?) = SessionMemoryCoordinator(
        recorder = recorder,
        pendingStore = pending,
        lessonStore = lessonStore,
        modelCaller = { caller },
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun recordGreeting() {
        recorder.recordMessage(sessionId, ChatMessage(role = Role.USER, text = "hi", createdAt = 1000L))
        recorder.recordMessage(sessionId, ChatMessage(role = Role.ASSISTANT, text = "Hi!", createdAt = 2000L))
    }

    private fun recordToolWork() {
        recorder.recordMessage(sessionId, ChatMessage(role = Role.USER, text = "fix the crash", createdAt = 1000L))
        val call = ToolCallData(id = "c1", name = "read_file", argumentsJson = """{"path":"a.kt"}""")
        recorder.recordMessage(sessionId, ChatMessage(
            role = Role.ASSISTANT, text = "", toolCalls = listOf(call), createdAt = 2000L,
        ))
        recorder.recordFileEdit(sessionId, "a.kt", 3, 1)
    }

    @Test
    fun `a greeting-only session extracts nothing`() = runBlocking {
        recordGreeting()
        val caller = FakeCaller(answer = "- Something.")
        coordinator(caller).extractNow(sessionId)
        assertEquals(0, caller.calls)
        assertTrue(pending.list().isEmpty())
    }

    @Test
    fun `a tool-using session queues the extracted lessons`() = runBlocking {
        recordToolWork()
        val caller = FakeCaller(answer = "- Run the tests before claiming done.\n- Use tabs for indentation.")
        coordinator(caller).extractNow(sessionId)
        assertEquals(1, caller.calls)
        assertEquals(
            listOf("Run the tests before claiming done.", "Use tabs for indentation."),
            pending.list().reversed().map { it.text },
        )
    }

    @Test
    fun `the same tool work is never extracted twice`() = runBlocking {
        recordToolWork()
        val caller = FakeCaller(answer = "- Run the tests before claiming done.")
        val coordinator = coordinator(caller)
        coordinator.extractNow(sessionId)
        coordinator.extractNow(sessionId)
        assertEquals(1, caller.calls)
        assertEquals(1, pending.list().size)
    }

    @Test
    fun `new tool work after an extraction triggers one more extraction`() = runBlocking {
        recordToolWork()
        val caller = FakeCaller(answer = "- Run the tests before claiming done.")
        val coordinator = coordinator(caller)
        coordinator.extractNow(sessionId)
        recorder.recordFileEdit(sessionId, "b.kt", 1, 0)
        caller.answer = "- Check the build output, not the daemon warning."
        coordinator.extractNow(sessionId)
        assertEquals(2, caller.calls)
        assertEquals(2, pending.list().size)
    }

    @Test
    fun `no model caller means silent, and the work is retried later`() = runBlocking {
        recordToolWork()
        var caller: EvolveModelCaller? = null
        val coordinator = SessionMemoryCoordinator(
            recorder = recorder,
            pendingStore = pending,
            lessonStore = lessonStore,
            modelCaller = { caller },
            scope = CoroutineScope(Dispatchers.Unconfined),
        )
        coordinator.extractNow(sessionId)
        assertTrue(pending.list().isEmpty())
        // The watermark did not advance: a caller arriving later still sees the work.
        val fake = FakeCaller(answer = "- Run the tests before claiming done.")
        caller = fake
        coordinator.extractNow(sessionId)
        assertEquals(1, fake.calls)
        assertEquals(1, pending.list().size)
    }

    @Test
    fun `a lesson already in the store is not queued again`() = runBlocking {
        lessonStore.addSessionLesson("Run the tests before claiming done.", sessionId)
        recordToolWork()
        val caller = FakeCaller(answer = "- Run the tests before claiming done.")
        coordinator(caller).extractNow(sessionId)
        assertTrue(pending.list().isEmpty())
    }

    @Test
    fun `approve saves into the LessonStore and clears the inbox`() = runBlocking {
        recordToolWork()
        val caller = FakeCaller(answer = "- Run the tests before claiming done.")
        val coordinator = coordinator(caller)
        coordinator.extractNow(sessionId)
        val id = pending.list().single().id
        assertTrue(coordinator.approveLesson(id))
        assertTrue(pending.list().isEmpty())
        val lessons = lessonStore.activeLessons()
        assertEquals(1, lessons.size)
        assertEquals("Run the tests before claiming done.", lessons.single().text)
        // The saved lesson is reused by the existing proposer path.
        assertEquals(listOf("Run the tests before claiming done."), lessonStore.lessonsForProposer().map { it.text })
        assertFalse(coordinator.approveLesson(id))
    }

    @Test
    fun `reject discards and never touches the LessonStore`() = runBlocking {
        recordToolWork()
        val caller = FakeCaller(answer = "- Run the tests before claiming done.")
        val coordinator = coordinator(caller)
        coordinator.extractNow(sessionId)
        val id = pending.list().single().id
        assertTrue(coordinator.rejectLesson(id))
        assertTrue(pending.list().isEmpty())
        assertTrue(lessonStore.activeLessons().isEmpty())
        assertFalse(coordinator.rejectLesson(id))
    }
}
