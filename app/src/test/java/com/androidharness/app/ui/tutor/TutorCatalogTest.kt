package com.androidharness.app.ui.tutor

import com.androidharness.app.ui.settings.SettingsPage
import com.androidharness.app.ui.settings.settingsDeepLink
import com.androidharness.app.ui.settings.settingsHomePages
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class TutorCatalogTest {
    private val en = TutorCatalog.parse(File("src/main/assets/tutor/curriculum.json").readText())
    private val id = TutorCatalog.parse(File("src/main/assets/tutor/curriculum-id.json").readText())

    @Test fun bothLocalesShareIdsAndStructure() {
        assertEquals(en.lessons.map { it.id }, id.lessons.map { it.id })
        assertEquals(en.categories.map { it.id }, id.categories.map { it.id })
        assertEquals(en.lessons.map { it.level }, id.lessons.map { it.level })
        assertEquals(en.lessons.map { it.category }, id.lessons.map { it.category })
    }

    @Test fun lessonsAreCompleteAndOrderedBeginnerFirst() {
        val ids = en.lessons.map { it.id }
        val groups = en.categories.map { it.id }
        assertEquals(6, ids.size)
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(groups.size, groups.toSet().size)
        assertEquals(groups.toSet(), en.lessons.map { it.category }.toSet())
        var previousLevel = 0
        en.lessons.forEach { lesson ->
            assertTrue("level never goes backwards: ${lesson.id}", lesson.level >= previousLevel)
            previousLevel = lesson.level
            assertTrue(lesson.id, lesson.level in 1..2)
            assertTrue(lesson.id, lesson.title.isNotBlank() && lesson.summary.isNotBlank())
            assertTrue(lesson.id, lesson.steps.size >= 2 && lesson.steps.all { it.title.isNotBlank() && it.body.isNotBlank() })
            assertTrue(lesson.id, lesson.example?.isNotBlank() == true)
            assertTrue(lesson.id, lesson.outcome.isNotBlank())
            assertTrue(lesson.id, lesson.next == null || lesson.next in ids)
            assertTrue(lesson.id, lesson.prerequisites.all { it in ids && it != lesson.id })
        }
    }

    @Test fun quizzesHaveThreeQuestionsWithThreeChoicesEach() {
        en.lessons.forEach { lesson ->
            assertEquals(lesson.id, 3, lesson.quiz.questions.size)
            lesson.quiz.questions.forEach { question ->
                assertTrue(lesson.id, question.question.isNotBlank())
                assertEquals(lesson.id, 3, question.choices.size)
                assertTrue(lesson.id, question.choices.none(String::isBlank))
                assertTrue(lesson.id, question.answer in 0..2)
                assertTrue(lesson.id, question.explain.isNotBlank())
            }
        }
    }

    @Test fun levelProgressionIsReachable() {
        val ids = en.lessons.map { it.id }
        assertTrue(en.lessons.first().prerequisites.isEmpty())
        en.lessons.forEach { lesson ->
            lesson.prerequisites.forEach { prerequisite ->
                val required = en.lesson(prerequisite)!!
                assertTrue("${lesson.id} requires ${required.id} at the same or an earlier level",
                    required.level <= lesson.level)
                assertTrue("${lesson.id} requires ${required.id} before it in the file",
                    ids.indexOf(required.id) < ids.indexOf(lesson.id))
            }
        }
        assertEquals(1, levelFor(emptySet(), en))
        val levelOneDone = en.lessonsForLevel(1).map { it.id }.toSet()
        assertEquals(2, levelFor(levelOneDone, en))
        assertEquals(3, levelFor(ids.toSet(), en))
    }

    @Test fun tutorPageSitsNextToLearnInStartHere() {
        assertEquals(SettingsPage.LEARN, settingsHomePages.first())
        assertEquals(SettingsPage.TUTOR, settingsHomePages[1])
        assertEquals(SettingsPage.TUTOR, settingsDeepLink("tutor"))
    }

    @Test fun seededTutorProfileIsValidAndSafeForBeginners() {
        val profile = tutorProfile()
        assertEquals("tutor", profile.id)
        assertEquals("Tutor", profile.name)
        assertEquals("study", profile.avatar)
        assertTrue(profile.capabilities.isEmpty())
        assertEquals(com.androidharness.app.data.AgentMemory.PRIVATE, profile.memory)
        assertFalse(profile.sharedHistory)
        assertEquals(listOf("Mulai dari nol", "Lanjutkan pelajaranku", "Kuis cepat", "Jelaskan kode ini"), profile.starters)
        assertTrue(profile.instructions.length in 1_000..8_000)
        val withCurriculum = tutorProfile(listOf(tutorCurriculumKnowledge(en)))
        assertEquals(1, withCurriculum.knowledge.size)
        assertTrue(withCurriculum.knowledge.single().text.length in 1_000..32_000)
    }
}
