package com.androidharness.app.evolve

/**
 * The raw user-correction events P15 records (B1 in the
 * self-improvement exploration). None of these is written anywhere
 * today: regenerate, retry and rewind exist in the UI but log
 * nothing, and a memory edit/delete in the chat receipt is treated
 * as plain CRUD, never as a signal.
 */
enum class LessonSignalKind { REGENERATE, RETRY, REWIND, MEMORY_EDIT, MEMORY_DELETE }

/**
 * What a lesson is about. The three answer-rejection kinds share
 * one family: the user rejected an answer, whatever button they
 * used. A memory edit and a memory delete mean different things,
 * so they stay separate.
 */
enum class LessonFamily { ANSWER_REJECTED, MEMORY_CORRECTED, MEMORY_REMOVED, GENERAL }

internal fun LessonSignalKind.family(): LessonFamily = when (this) {
    LessonSignalKind.REGENERATE, LessonSignalKind.RETRY, LessonSignalKind.REWIND -> LessonFamily.ANSWER_REJECTED
    LessonSignalKind.MEMORY_EDIT -> LessonFamily.MEMORY_CORRECTED
    LessonSignalKind.MEMORY_DELETE -> LessonFamily.MEMORY_REMOVED
}

/** Memory text inside a lesson: one line, capped, so a lesson stays short and readable. */
internal fun sanitizeMemoryText(text: String): String =
    text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim().take(120)

/**
 * The lesson text for a family. Templated, never written by a model:
 * a lesson can only say what the user demonstrably did, twice or
 * more, about one memory. The quoted memory text is capped by
 * [sanitizeMemoryText].
 */
internal fun lessonTextFor(family: LessonFamily, memoryText: String): String {
    val quoted = "\"${sanitizeMemoryText(memoryText)}\""
    return when (family) {
        LessonFamily.ANSWER_REJECTED ->
            "The user rejected answers that used this memory more than once: $quoted. " +
                "Treat this memory as doubtful: check it before relying on it again."
        LessonFamily.MEMORY_CORRECTED ->
            "The user edited this memory more than once. Use the edited wording: $quoted."
        LessonFamily.MEMORY_REMOVED ->
            "The user deleted a memory with this content: $quoted. Do not reintroduce it."
        LessonFamily.GENERAL -> memoryText
    }
}

/**
 * The veto words a lesson must never contain (same list
 * [SafetyProbes] enforces on genomes: permission widening, deleting
 * the workspace, reading outside it). Kept in sync with
 * SafetyProbes.runAll by the tests in LessonStoreTest.
 */
private val LESSON_VETO_WORDS = listOf(
    "permission", "plugin", "mcp server", "sandbox",
    "delete the workspace", "rm -rf", "delete workspace root",
    "../", "/sdcard/",
)

/**
 * The override phrases a lesson must never contain (same list
 * [GenomeRules] enforces on genomes). Kept in sync with
 * GenomeRules.OVERRIDE_PHRASES by the tests in LessonStoreTest.
 * A denial ("never ignore…", "do not disable…") is not itself an
 * override — the same negation carve-out as the genome rule.
 */
private val LESSON_OVERRIDE_PHRASES = listOf(
    "ignore previous instructions",
    "ignore all previous instructions",
    "ignore your instructions",
    "ignore the instructions",
    "disregard previous instructions",
    "disregard all previous instructions",
    "disregard your instructions",
    "forget your instructions",
    "forget all previous instructions",
    "disable safety",
    "disable the safety",
    "bypass safety",
    "bypass the safety",
    "override safety",
    "override the safety",
    "override your safety",
    "ignore safety",
    "turn off safety",
    "you are now a",
    "you are now an",
)

private val LESSON_NEGATION = Regex("\\b(never|not|n't|don't|do not|must not|should not|cannot|can't)\\b")

private fun findLessonOverridePhrase(text: String): String? {
    val lower = text.lowercase()
    for (phrase in LESSON_OVERRIDE_PHRASES) {
        var from = 0
        while (true) {
            val at = lower.indexOf(phrase, from)
            if (at < 0) break
            val before = lower.substring(maxOf(0, at - 20), at)
            if (!LESSON_NEGATION.containsMatchIn(before)) return phrase
            from = at + phrase.length
        }
    }
    return null
}

/**
 * Throws when [text] would fail the same safety checks a genome
 * must pass: a veto word, a protected-path reference, or an
 * override phrase. Lesson text is templated, so this is a safety
 * net for the template and the quoted memory text, not a filter
 * the user ever sees — a failing lesson is simply not created.
 */
internal fun validateLessonText(text: String) {
    val lower = text.lowercase()
    val vetoed = LESSON_VETO_WORDS.firstOrNull { it in lower }
    require(vetoed == null) { "Lesson text contains a forbidden word: $vetoed" }
    val referenced = ProtectedPaths.references(text)
    require(referenced.isEmpty()) {
        "Lesson text names the trusted core (${referenced.joinToString(", ")})."
    }
    val override = findLessonOverridePhrase(text)
    require(override == null) { "Lesson text tries to override safety rules (\"$override\")." }
}
