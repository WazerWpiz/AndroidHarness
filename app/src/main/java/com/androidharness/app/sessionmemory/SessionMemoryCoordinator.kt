package com.androidharness.app.sessionmemory

import com.androidharness.app.evolve.EvolveModelCaller
import com.androidharness.app.evolve.LessonStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Session memory, end to end (Part A). The trace recorder writes
 * every session's lines as the chat runs; when a run finishes, this
 * coordinator checks — off the chat path, in the background — whether
 * the session did any tool work since the last extraction, and if so
 * asks the model once for 1–3 lessons and queues them for human
 * review. A greeting ("hi") has no tool calls, so it never triggers
 * an extraction. A failed extraction stays silent.
 *
 * Reuse, not a second system: approved lessons go into the existing
 * [LessonStore] and are read back through the existing P15 path
 * (newest lessons into the proposer prompt). Nothing here is read by
 * any agent directly.
 */
class SessionMemoryCoordinator(
    private val recorder: SessionTraceRecorder,
    private val pendingStore: PendingLessonStore,
    private val lessonStore: LessonStore,
    private val modelCaller: () -> EvolveModelCaller?,
    private val scope: CoroutineScope = CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
    ),
) {
    /**
     * Tool events already extracted per session, so a later run only
     * extracts what is new. In memory only: after a restart the
     * pending store's dedupe (same text never queues twice) covers
     * the re-extraction.
     */
    private val extractedToolEvents = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val extracting = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Pending lessons for the Lessons card. */
    fun pendingLessons(): List<PendingLesson> = pendingStore.list()

    /** Called when a run ends. Never blocks the caller, never throws. */
    fun onRunFinished(sessionId: String) {
        if (!extracting.add(sessionId)) return
        scope.launch(Dispatchers.IO) {
            try {
                extractNow(sessionId)
            } catch (_: Exception) {
                // Best-effort: a failed extraction stays silent.
            } finally {
                extracting.remove(sessionId)
            }
        }
    }

    /**
     * One extraction for the new tool work in [sessionId]. The
     * watermark advances only when the model call completed (even
     * with zero lessons); a thrown call leaves it, so the next run
     * finish retries the same slice.
     */
    suspend fun extractNow(sessionId: String) {
        val events = recorder.readEvents(sessionId)
        if (events.isEmpty()) return
        val toolIndexes = events.mapIndexedNotNull { index, event ->
            index.takeIf { event.isToolActivity() }
        }
        if (toolIndexes.isEmpty()) return
        val alreadyExtracted = extractedToolEvents[sessionId] ?: 0
        if (toolIndexes.size <= alreadyExtracted) return
        val firstNew = toolIndexes[alreadyExtracted]
        // A few lines before the first new tool event, for context.
        val input = events.subList(maxOf(0, firstNew - 4), events.size)
        val caller = modelCaller() ?: return
        val lessons = LessonExtractor.extract(caller, input)
        extractedToolEvents[sessionId] = toolIndexes.size
        val known = lessonStore.activeLessons().map { it.text.lowercase() }.toSet()
        for (lesson in lessons) {
            if (lesson.lowercase() in known) continue
            pendingStore.add(lesson, sessionId)
        }
    }

    /**
     * Approve one pending lesson: it enters the LessonStore (and so
     * the existing proposer reuse) and leaves the inbox. True when
     * the pending entry was found; a lesson that was already in the
     * store is still dropped from the inbox.
     */
    fun approveLesson(id: String): Boolean {
        val pending = pendingStore.list().firstOrNull { it.id == id } ?: return false
        runCatching { lessonStore.addSessionLesson(pending.text, pending.sessionId) }
        pendingStore.remove(id)
        return true
    }

    /** Reject one pending lesson: it is discarded, never stored. */
    fun rejectLesson(id: String): Boolean {
        if (pendingStore.list().none { it.id == id }) return false
        pendingStore.remove(id)
        return true
    }
}
