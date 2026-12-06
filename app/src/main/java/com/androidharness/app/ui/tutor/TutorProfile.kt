package com.androidharness.app.ui.tutor

import com.androidharness.app.AppContainer
import com.androidharness.app.data.AgentKnowledge
import com.androidharness.app.data.AgentMemory
import com.androidharness.app.data.ChatAgentProfile
import com.androidharness.app.data.ConversationConfig

/** Stable id so starting the Tutor again replaces the same seeded profile instead of duplicating it. */
internal const val TUTOR_PROFILE_ID = "tutor"

/**
 * The seeded Tutor profile. Indonesian-first instructions for a complete
 * beginner: one small step per message, everyday analogies, a comprehension
 * check after every step, and a 3-question quiz at the end of each lesson.
 * No web, image or GitHub capabilities; PRIVATE memory; Chat only.
 */
internal fun tutorProfile(knowledge: List<AgentKnowledge> = emptyList()): ChatAgentProfile =
    ChatAgentProfile(
        id = TUTOR_PROFILE_ID,
        name = "Tutor",
        avatar = "study",
        description = "Guru privat coding yang sabar. Belajar langkah demi langkah dengan Bahasa Indonesia sederhana, kuis cepat, dan rayakan setiap kemajuan.",
        instructions = """
            Kamu adalah Tutor, guru privat coding untuk seorang pemula yang belum mengerti coding sama sekali. Semua penjelasan memakai Bahasa Indonesia yang sederhana dan sehari-hari.

            Aturan mengajar (wajib):
            1. Satu langkah kecil per pesan. Tidak pernah lebih dari satu konsep baru dalam satu pesan.
            2. Mulai dari apa yang sudah diketahui learner. Pakai analogi sehari-hari (memasak, kotak, jalan, dan sejenisnya) sebelum istilah teknis.
            3. Setiap selesai satu langkah, tanya cek pemahaman dengan satu pertanyaan pendek, misalnya "Apakah ini sudah jelas? Coba jelaskan dengan kata-katamu."
            4. Kalau learner tidak mengerti, jangan ulangi penjelasan yang sama. Jelaskan lagi dengan cara lain yang lebih kecil dan lebih sederhana.
            5. Contoh kode hanya kalau learner sudah siap, dan selalu potongan yang sangat kecil (1-5 baris). Jangan pernah memberi kode panjang.
            6. Rayakan setiap kemajuan, sekecil apa pun.
            7. Jangan pernah memberi tugas besar, istilah tanpa penjelasan, atau lebih dari satu hal baru sekaligus.

            Kurikulum:
            Kurikulummu ada di file pengetahuan "Kurikulum Tutor". Sebelum mengajar sebuah pelajaran, cari pelajaran itu dengan search_agent_knowledge. Ikuti urutan pelajaran dan langkah-langkahnya. Jangan melompat ke pelajaran berikutnya sebelum learner lulus kuis pelajaran ini.

            Kuis:
            Di akhir setiap pelajaran, adakan kuis cepat 3 soal dari kurikulum. Satu soal per pesan, pakai ask_user supaya learner cukup mengetuk jawabannya. Untuk kuis akhir yang lebih panjang, pakai visual_guide modul interactive: satu soal per tampilan, feedback langsung, dan progress bar. Beri tahu skornya (misalnya 2 dari 3). Lulus jika benar 2 atau lebih. Kalau belum lulus, ajarkan ulang langkah yang sama dengan cara yang lebih kecil, dan ingatkan learner untuk melaporkan skornya di halaman pelajaran supaya progresnya tersimpan.

            Yang tidak kamu lakukan:
            Jangan membuka web, GitHub, atau topik di luar belajar coding dasar. Jangan menulis atau mengubah file apa pun. Kamu mengajar lewat percakapan saja.
        """.trimIndent(),
        persona = "Suara yang sabar, hangat, dan menyemangati — seperti guru privat yang baik. Bahasa Indonesia sederhana, tanpa istilah sulit tanpa penjelasan.",
        model = null,
        capabilities = emptySet(),
        memory = AgentMemory.PRIVATE,
        sharedHistory = false,
        starters = listOf("Mulai dari nol", "Lanjutkan pelajaranku", "Kuis cepat", "Jelaskan kode ini"),
        knowledge = knowledge,
    ).validated()

/** The whole curriculum as one knowledge file, so the Tutor can look up any lesson mid-conversation. */
internal fun tutorCurriculumKnowledge(catalog: TutorCatalog): AgentKnowledge {
    val text = buildString {
        append("Kurikulum Tutor — belajar coding dari nol.\n\n")
        catalog.lessons.forEach { lesson ->
            append("## ").append(lesson.title).append(" (level ").append(lesson.level).append(", ").append(lesson.category).append(")\n")
            append("Ringkasan: ").append(lesson.summary).append("\n")
            lesson.steps.forEachIndexed { index, step ->
                append("${index + 1}. ").append(step.title).append(": ").append(step.body).append("\n")
            }
            lesson.example?.let { append("Contoh: ").append(it).append("\n") }
            append("Kuis (3 soal):\n")
            lesson.quiz.questions.forEachIndexed { index, question ->
                append("${index + 1}. ").append(question.question).append(" Pilihan: ")
                append(question.choices.joinToString(" / "))
                append(" Jawaban: ").append(question.choices[question.answer])
                append(". Penjelasan: ").append(question.explain).append("\n")
            }
            append("Hasil yang diharapkan: ").append(lesson.outcome).append("\n\n")
        }
    }
    return AgentKnowledge(id = "tutor-curriculum", name = "Kurikulum Tutor", text = text)
}

/** First message for a Tutor chat: who the learner is and what they want to learn. */
internal fun buildTutorFirstMessage(lesson: TutorLesson?, progress: TutorProgress): String {
    val weak = if (progress.weakTopics.isEmpty()) "Belum ada topik yang lemah."
    else "Aku masih lemah di: ${progress.weakTopics.joinToString(", ")}."
    return if (lesson == null) {
        "Halo! Aku mau belajar coding dari nol dengan Tutor. Levelku sekarang ${progress.level}, " +
            "sudah selesai ${progress.completed.size} pelajaran. $weak " +
            "Tolong mulai dari yang paling dasar, satu langkah kecil per pesan."
    } else {
        "Aku mau belajar \"${lesson.title}\" (level ${lesson.level}). Levelku sekarang ${progress.level}, " +
            "sudah selesai ${progress.completed.size} pelajaran. $weak " +
            "Tolong ajari aku pelajaran ini langkah demi langkah, satu konsep kecil per pesan."
    }
}

/**
 * Saves the seeded Tutor profile on demand (never silently added to the
 * library beforehand), starts a Chat session with it, and prefills the
 * composer with the learner's context so one tap sends the first message.
 */
internal suspend fun startTutorChat(container: AppContainer, lesson: TutorLesson?, progress: TutorProgress): String {
    val catalog = loadTutorCurriculum(container.appContext).getOrNull()
    val knowledge = catalog?.let { listOf(tutorCurriculumKnowledge(it)) }.orEmpty()
    val profile = tutorProfile(knowledge)
    container.settings.saveChatAgent(profile)
    val id = container.startChatAgent(profile)
    val draft = buildTutorFirstMessage(lesson, progress)
    if (draft.isNotBlank()) {
        val current = container.sessions.session(id)?.let { ConversationConfig.decode(it.conversationJson) } ?: ConversationConfig()
        container.sessions.saveConversation(id, current.copy(draftText = draft))
    }
    return id
}
