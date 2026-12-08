package com.androidharness.app.sessionmemory

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The review inbox (Part A): lessons the extractor proposed, waiting
 * for the person to approve or reject them in the Lessons card. This
 * is NOT a second lesson store — nothing here is ever read by the
 * proposer or any agent. Only an approved lesson enters
 * [com.androidharness.app.evolve.LessonStore]; a rejected one is
 * discarded. The file survives process death, like the Lessons card's
 * own store, and a missing or corrupt file reads as empty.
 */
@Serializable
data class PendingLesson(
    val id: String,
    val text: String,
    val sessionId: String,
    val createdAt: Long = 0L,
)

@Serializable
private data class PendingLessonFile(
    val lessons: List<PendingLesson> = emptyList(),
)

class PendingLessonStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Pending lessons, newest first. */
    @Synchronized
    fun list(): List<PendingLesson> =
        snapshot().lessons.sortedByDescending { it.createdAt }

    /**
     * Queue one extracted lesson for review. Returns null when the
     * text is blank or the same lesson is already waiting — the
     * extractor may run again over the same session after a restart,
     * and a duplicate must never show as a second card.
     */
    @Synchronized
    fun add(text: String, sessionId: String, now: Long = System.currentTimeMillis()): PendingLesson? {
        val clean = text.replace('\n', ' ').replace(Regex("\\s+"), " ")
            .trim().take(MAX_PENDING_TEXT_CHARS)
        if (clean.isBlank()) return null
        val current = snapshot()
        if (current.lessons.any { it.text.equals(clean, ignoreCase = true) }) return null
        // Strictly increasing timestamps: two lessons queued in the same
        // millisecond must still sort newest-first, deterministically —
        // otherwise the order depends on clock granularity (flaky test
        // found by Goku's own run: both adds in one ms, sort saw equal
        // keys and the test's reversed() read them backwards).
        val stamp = maxOf(now, (current.lessons.maxOfOrNull { it.createdAt } ?: 0L) + 1)
        val lesson = PendingLesson(
            id = "pending-" + UUID.randomUUID().toString().take(8),
            text = clean, sessionId = sessionId, createdAt = stamp,
        )
        write(current.copy(lessons = (current.lessons + lesson).takeLast(MAX_PENDING)))
        return lesson
    }

    /** Discard one pending lesson (rejected, or approved and saved). */
    @Synchronized
    fun remove(id: String) {
        val current = snapshot()
        if (current.lessons.none { it.id == id }) return
        write(current.copy(lessons = current.lessons.filterNot { it.id == id }))
    }

    private fun snapshot(): PendingLessonFile = runCatching {
        file.takeIf { it.isFile }?.readText()
            ?.let { json.decodeFromString(PendingLessonFile.serializer(), it) }
    }.getOrNull() ?: PendingLessonFile()

    private fun write(snapshot: PendingLessonFile) {
        runCatching {
            val parent = file.parentFile ?: throw IOException("No folder for ${file.name}.")
            parent.mkdirs()
            val temporary = File(parent, file.name + ".tmp")
            FileOutputStream(temporary).use { out ->
                out.write(json.encodeToString(PendingLessonFile.serializer(), snapshot).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!temporary.renameTo(file)) {
                if (file.exists() && !file.delete()) {
                    temporary.delete()
                    throw IOException("Could not replace ${file.name}.")
                }
                if (!temporary.renameTo(file)) {
                    temporary.delete()
                    throw IOException("Could not save ${file.name}.")
                }
            }
        }
    }

    companion object {
        /** Pending lessons kept at once; oldest drop out first. */
        const val MAX_PENDING = 20
        const val MAX_PENDING_TEXT_CHARS = 280

        fun at(dir: File): PendingLessonStore =
            PendingLessonStore(File(dir, "pending-lessons.json"))
    }
}
