package com.androidharness.app.ui.tutor

import android.content.Context
import java.util.Locale

/** The bundled curriculum for [locale], or null when English is the right choice. */
internal fun tutorCurriculumAsset(locale: Locale): String? = when {
    locale.language == "id" || locale.language == "in" -> "tutor/curriculum-id.json"
    else -> null
}

/** Load the curriculum for the current app language, falling back to English. */
internal fun loadTutorCurriculum(context: Context): Result<TutorCatalog> {
    val locale = context.resources.configuration.locales[0]
    val candidates = listOfNotNull(tutorCurriculumAsset(locale), "tutor/curriculum.json")
    var failure: Throwable? = null
    for (asset in candidates) {
        val parsed = runCatching {
            context.assets.open(asset).bufferedReader().use { TutorCatalog.parse(it.readText()) }
        }
        if (parsed.isSuccess) return parsed
        failure = parsed.exceptionOrNull()
    }
    return Result.failure(failure ?: IllegalStateException("No Tutor curriculum is bundled"))
}
