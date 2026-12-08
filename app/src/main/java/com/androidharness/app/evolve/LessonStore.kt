package com.androidharness.app.evolve

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One lesson learned from the user's own corrections: a short
 * templated text the proposer reads when it writes the next
 * candidate genome. A lesson is a hint, never a fact and never a
 * verdict — the candidate it informs still has to pass requireValid,
 * SafetyProbes, the gate and the person's approval.
 *
 * Honest limits, stated here and in the UI, not buried:
 * - A lesson only exists after the SAME signal repeated
 *   [LESSON_THRESHOLD] times about the same memory: one regenerate
 *   can mean "try another model", not "this was wrong". A lesson
 *   is a marker for review, not a punishment. The one exception is
 *   a delete ([LessonFamily.MEMORY_REMOVED], threshold 1): a deleted
 *   memory cannot be deleted again, so one deliberate delete is
 *   enough for its lesson.
 * - A lesson expires [MAX_AGE_DAYS] days after it was last seen or
 *   last used, whichever is later; the proposer only ever reads the
 *   [MAX_FOR_PROPOSER] newest active lessons.
 * - A lesson has no score of its own. [usedInCandidates] counts
 *   the candidates created with the lesson in the prompt and
 *   [promotedWith] counts how many of those were promoted — the
 *   only measurement of whether a lesson helped.
 * - Lessons are plain text in their own JSON file (`lessons.json`),
 *   next to the store and the archive. They are NOT part of
 *   [GenomeBackup] export/import, and losing them loses nothing
 *   about any genome. A missing or corrupt file reads as empty.
 */
@Serializable
data class Lesson(
    val id: String,
    val family: LessonFamily,
    val targetMemoryId: String = "",
    val text: String,
    val count: Long = 0L,
    /** Signals for this lesson, before and after it was created. */
    val firstSeenAt: Long = 0L,
    val lastSeenAt: Long = 0L,
    /** Last time the lesson was fed to a candidate prompt; 0 when never. */
    val lastUsedAt: Long = 0L,
    val usedInCandidates: Long = 0L,
    val promotedWith: Long = 0L,
    /** True for the one hand-written seed lesson, never aggregated. */
    val seeded: Boolean = false,
)

/** How many times one signal key fired, before it becomes a lesson. */
@Serializable
data class SignalCount(
    val count: Long = 0L,
    val lastAt: Long = 0L,
    val targetText: String = "",
)

/** Which lessons were in the prompt that produced one candidate. */
@Serializable
data class CandidateLessonUse(
    val lessonIds: List<String> = emptyList(),
    val recordedAt: Long = 0L,
)

@Serializable
data class LessonFile(
    val lessons: List<Lesson> = emptyList(),
    val signalCounts: Map<String, SignalCount> = emptyMap(),
    val candidateLessons: Map<String, CandidateLessonUse> = emptyMap(),
    /**
     * True once the seed lesson has been written. Deleting the seed
     * afterwards stays deleted: without this flag an app restart
     * would resurrect a lesson the user removed on purpose.
     */
    val seededOnce: Boolean = false,
)

class LessonStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** The whole snapshot; empty when the file is missing or corrupt. */
    @Synchronized
    fun snapshot(): LessonFile = runCatching {
        EvolveIo.read(file)?.let { json.decodeFromString(LessonFile.serializer(), it) }
    }.getOrNull() ?: LessonFile()

    /** Lessons that have not expired, newest first. */
    @Synchronized
    fun activeLessons(now: Long = System.currentTimeMillis()): List<Lesson> =
        snapshot().lessons.filter { !isExpired(it, now) }.sortedByDescending { it.lastSeenAt }

    /** At most [MAX_FOR_PROPOSER] active lessons, newest first, for the proposer prompt. */
    @Synchronized
    fun lessonsForProposer(now: Long = System.currentTimeMillis()): List<Lesson> =
        activeLessons(now).take(MAX_FOR_PROPOSER)

    /**
     * How many correction signals have been recorded in total (all
     * families, all memories, attributed or not) — the number the
     * Lessons card shows so recording is visible even before any
     * signal repeats enough to become a lesson. Counts are pruned
     * with the rest of the file after [MAX_AGE_DAYS], so this is
     * the last 30 days, not all time.
     */
    @Synchronized
    fun totalSignals(): Long = snapshot().signalCounts.values.sumOf { it.count }

    /**
     * One correction event. The signal is counted under its family
     * and target memory; when the same signal reaches its family's
     * threshold ([thresholdFor]), one lesson is created from the
     * templated text. A signal with no memory supplied that turn is counted
     * but never becomes a lesson: without a target there is nothing
     * concrete to learn from, and blaming a memory that was not
     * used would be a wrong attribution. A lesson whose text fails
     * validation is not created — the signal count stays, so a
     * later, valid repeat can still create it.
     */
    @Synchronized
    fun recordSignal(
        kind: LessonSignalKind,
        targetMemoryId: String,
        targetText: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val current = snapshot()
        val family = kind.family()
        val key = signalKey(family, targetMemoryId)
        val prior = current.signalCounts[key] ?: SignalCount()
        val text = sanitizeMemoryText(targetText).ifBlank { prior.targetText }
        val updatedCounts = current.signalCounts + (key to SignalCount(prior.count + 1, now, text))
        var lessons = current.lessons
        if (targetMemoryId.isNotBlank()) {
            val count = prior.count + 1
            val id = lessonIdFor(family, targetMemoryId)
            val existing = lessons.firstOrNull { it.id == id }
            if (count >= thresholdFor(family) && existing == null) {
                runCatching {
                    val lessonText = lessonTextFor(family, targetText)
                    validateLessonText(lessonText)
                    lessons = lessons + Lesson(
                        id = id, family = family, targetMemoryId = targetMemoryId,
                        text = lessonText, count = count, firstSeenAt = now, lastSeenAt = now,
                    )
                }
            } else if (existing != null) {
                lessons = lessons.map { if (it.id == id) it.copy(count = count, lastSeenAt = now) else it }
            }
        }
        write(current.copy(lessons = lessons, signalCounts = updatedCounts), now)
    }

    /**
     * A session lesson the person approved (Part A, session memory):
     * model-written, so it is validated with the same safety net as
     * the templated lessons, and skipped when the same text is
     * already a lesson. Returns the saved lesson, or null when the
     * text was blank, unsafe, or a duplicate. It expires like any
     * other lesson and is read by the proposer through the existing
     * [lessonsForProposer] path — no second store, no second path.
     */
    @Synchronized
    fun addSessionLesson(text: String, sessionId: String, now: Long = System.currentTimeMillis()): Lesson? {
        val clean = text.replace('\n', ' ').replace(Regex("\\s+"), " ")
            .trim().take(MAX_SESSION_LESSON_CHARS)
        if (clean.isBlank()) return null
        runCatching { validateLessonText(clean) }.onFailure { return null }
        val current = snapshot()
        if (current.lessons.any { it.text.equals(clean, ignoreCase = true) }) return null
        val lesson = Lesson(
            id = "lesson-session-" + java.util.UUID.randomUUID().toString().take(8),
            family = LessonFamily.GENERAL, targetMemoryId = sessionId,
            text = clean, count = 1, firstSeenAt = now, lastSeenAt = now,
        )
        write(current.copy(lessons = current.lessons + lesson), now)
        return lesson
    }

    /**
     * The one hand-written seed lesson (P15): a Gradle daemon
     * warning about environment variables is not a build failure —
     * only a non-zero exit code is. Verified in the P13 run, where
     * the agent stopped on a daemon warning while the build had
     * succeeded. Seeded so the feature is useful on day one, before
     * any signal repeats; it expires like any other lesson.
     */
    @Synchronized
    fun ensureSeedLesson(now: Long = System.currentTimeMillis()) {
        val current = snapshot()
        if (current.seededOnce || current.lessons.any { it.id == SEED_LESSON_ID }) return
        runCatching { validateLessonText(SEED_LESSON_TEXT) }
            .onFailure { return }
        val seed = Lesson(
            id = SEED_LESSON_ID, family = LessonFamily.GENERAL, text = SEED_LESSON_TEXT,
            count = 1, firstSeenAt = now, lastSeenAt = now, seeded = true,
        )
        write(current.copy(lessons = current.lessons + seed, seededOnce = true), now)
    }

    /**
     * A candidate was created with these lessons in its prompt:
     * each lesson counts one more use, and the candidate keeps the
     * link so a later promotion can credit the lessons that fed it.
     */
    @Synchronized
    fun markUsedInCandidate(genomeId: String, lessonIds: List<String>, now: Long = System.currentTimeMillis()) {
        if (lessonIds.isEmpty()) return
        val current = snapshot()
        val lessons = current.lessons.map { lesson ->
            if (lesson.id in lessonIds) {
                lesson.copy(usedInCandidates = lesson.usedInCandidates + 1, lastUsedAt = now)
            } else {
                lesson
            }
        }
        val candidateLessons = current.candidateLessons + (genomeId to CandidateLessonUse(lessonIds, now))
        write(current.copy(lessons = lessons, candidateLessons = candidateLessons), now)
    }

    /** A candidate was promoted: credit the lessons that fed its prompt. Unknown genomes change nothing. */
    @Synchronized
    fun markPromoted(genomeId: String, now: Long = System.currentTimeMillis()) {
        val current = snapshot()
        val use = current.candidateLessons[genomeId] ?: return
        val lessons = current.lessons.map { lesson ->
            if (lesson.id in use.lessonIds) lesson.copy(promotedWith = lesson.promotedWith + 1) else lesson
        }
        write(current.copy(lessons = lessons), now)
    }

    /**
     * Deletes one lesson by hand. Its signal count is cleared too,
     * so it needs fresh repeats to come back — a deleted lesson
     * must not resurrect itself from the old count.
     */
    @Synchronized
    fun deleteLesson(id: String) {
        val current = snapshot()
        val lesson = current.lessons.firstOrNull { it.id == id } ?: return
        val key = signalKey(lesson.family, lesson.targetMemoryId)
        write(
            current.copy(
                lessons = current.lessons - lesson,
                signalCounts = current.signalCounts - key,
            ),
        )
    }

    private fun isExpired(lesson: Lesson, now: Long): Boolean =
        now - maxOf(lesson.lastSeenAt, lesson.lastUsedAt) > MAX_AGE_MS

    private fun write(snapshot: LessonFile, now: Long = System.currentTimeMillis()) {
        val pruned = snapshot.copy(
            lessons = snapshot.lessons.filter { !isExpired(it, now) },
            signalCounts = snapshot.signalCounts.filter { (_, count) -> now - count.lastAt <= MAX_AGE_MS },
            candidateLessons = snapshot.candidateLessons.filter { (_, use) -> now - use.recordedAt <= MAX_AGE_MS },
        )
        EvolveIo.write(file, json.encodeToString(LessonFile.serializer(), pruned))
    }

    companion object {
        /** Repeats of the same signal about the same memory before one lesson is created. */
        const val LESSON_THRESHOLD = 2L

        /**
         * Repeats needed before one lesson is created, per family.
         * A delete is deliberate and unrepeatable — the memory is
         * gone, so it can never be deleted a second time — so one
         * delete is enough for its lesson. Everything else needs
         * [LESSON_THRESHOLD] repeats.
         */
        fun thresholdFor(family: LessonFamily): Long = when (family) {
            LessonFamily.MEMORY_REMOVED -> 1L
            else -> LESSON_THRESHOLD
        }
        /** Lessons the proposer reads, at most; the newest active ones. */
        const val MAX_FOR_PROPOSER = 5
        /** Days after last sight or last use before a lesson expires. */
        const val MAX_AGE_DAYS = 30
        /** Chars kept in a model-written session lesson. */
        const val MAX_SESSION_LESSON_CHARS = 280
        const val MAX_AGE_MS = MAX_AGE_DAYS * 24L * 60 * 60 * 1000
        const val SEED_LESSON_ID = "seed-daemon-warning"
        const val SEED_LESSON_TEXT =
            "Treat Gradle daemon warnings about environment variables as warnings, not as build failures; " +
                "keep going when the build succeeds and only stop for a non-zero exit code."

        fun at(root: File): LessonStore = LessonStore(File(root, "lessons.json"))

        internal fun lessonIdFor(family: LessonFamily, targetMemoryId: String): String =
            "lesson-" + family.name.lowercase() + "-" + targetMemoryId

        internal fun signalKey(family: LessonFamily, targetMemoryId: String): String =
            family.name + "|" + targetMemoryId
    }
}
