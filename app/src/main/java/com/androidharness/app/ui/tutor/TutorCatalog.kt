package com.androidharness.app.ui.tutor

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A beginner-first coding curriculum taught by the Tutor in Chat. */
@Serializable
internal data class TutorCatalog(
    val categories: List<TutorCategory>,
    val lessons: List<TutorLesson>,
) {
    fun lesson(id: String?) = lessons.firstOrNull { it.id == id }

    fun lessonsForLevel(level: Int) = lessons.filter { it.level == level }

    fun nextLesson(lesson: TutorLesson) = lessons.firstOrNull { it.id == lesson.next }

    companion object {
        fun parse(text: String): TutorCatalog = Json.decodeFromString(text)
    }
}

@Serializable
internal data class TutorCategory(val id: String, val title: String, val description: String)

@Serializable
internal data class TutorLesson(
    val id: String,
    val category: String,
    /** 1 = no code at all (analogies only); 2 = tiny code snippets. */
    val level: Int,
    val title: String,
    val summary: String,
    val steps: List<TutorStep>,
    val example: String? = null,
    val quiz: TutorQuiz,
    val outcome: String,
    val next: String? = null,
    val prerequisites: List<String> = emptyList(),
)

@Serializable
internal data class TutorStep(val title: String, val body: String)

/** Exactly three quick questions; passing is 2 or more correct. */
@Serializable
internal data class TutorQuiz(val questions: List<TutorQuestion>)

@Serializable
internal data class TutorQuestion(
    val question: String,
    val choices: List<String>,
    /** Index into [choices] of the correct answer. */
    val answer: Int,
    val explain: String,
)

/** What the learner has done with the Tutor; stored in SharedPreferences "tutor_progress". */
internal data class TutorProgress(
    val completed: Set<String> = emptySet(),
    /** Lesson id to best reported quiz score (0..3). */
    val scores: Map<String, Int> = emptyMap(),
    val level: Int = 1,
    /** Category ids the learner is still weak at. */
    val weakTopics: Set<String> = emptySet(),
)

/** The learner's level: one past the highest level whose lessons are all complete. */
internal fun levelFor(completed: Set<String>, catalog: TutorCatalog): Int {
    val maxLevel = catalog.lessons.maxOfOrNull { it.level } ?: 1
    var level = 1
    while (level <= maxLevel && catalog.lessonsForLevel(level).all { it.id in completed }) level++
    return level
}
