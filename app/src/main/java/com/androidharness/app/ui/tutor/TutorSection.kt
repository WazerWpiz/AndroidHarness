package com.androidharness.app.ui.tutor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.ui.common.Button
import com.androidharness.app.ui.common.OutlinedButton
import com.androidharness.app.ui.common.TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val TUTOR_PREFS = "tutor_progress"

internal fun loadTutorProgress(context: Context): TutorProgress {
    val prefs = context.getSharedPreferences(TUTOR_PREFS, Context.MODE_PRIVATE)
    val scores = prefs.getStringSet("scores", emptySet()).orEmpty().mapNotNull { entry ->
        val id = entry.substringBefore(':')
        val score = entry.substringAfter(':', "").toIntOrNull() ?: return@mapNotNull null
        if (id.isBlank()) null else id to score
    }.toMap()
    return TutorProgress(
        completed = prefs.getStringSet("completed", emptySet()).orEmpty().toSet(),
        scores = scores,
        level = prefs.getInt("level", 1).coerceAtLeast(1),
        weakTopics = prefs.getStringSet("weakTopics", emptySet()).orEmpty().toSet(),
    )
}

internal fun saveTutorProgress(context: Context, progress: TutorProgress) {
    context.getSharedPreferences(TUTOR_PREFS, Context.MODE_PRIVATE).edit()
        .putStringSet("completed", progress.completed)
        .putStringSet("scores", progress.scores.map { (id, score) -> "$id:$score" }.toSet())
        .putInt("level", progress.level)
        .putStringSet("weakTopics", progress.weakTopics)
        .apply()
}

@Composable
internal fun TutorEntryCard(onClick: () -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp),
        color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
        Column(Modifier.padding(if (compact) 16.dp else 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(shape = RoundedCornerShape(16.dp, 24.dp, 16.dp, 24.dp), color = colors.primary, contentColor = colors.onPrimary) {
                    Icon(Icons.Outlined.School, null, Modifier.padding(12.dp).size(24.dp))
                }
                if (!compact) Text(stringResource(R.string.tutor_entry_hint), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                else Spacer(Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(20.dp))
            }
            Text(stringResource(R.string.tutor_title), style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold)
            if (!compact) Text(stringResource(R.string.tutor_description), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TutorSection(
    lessonId: String?,
    onLesson: (String?) -> Unit,
    onStartTutor: (TutorLesson?) -> Unit,
) {
    val context = LocalContext.current
    val localeTag = context.resources.configuration.locales[0].toLanguageTag()
    val catalogResult by produceState<Result<TutorCatalog>?>(null, localeTag) {
        value = withContext(Dispatchers.IO) { loadTutorCurriculum(context) }
    }
    var progress by remember(context) { mutableStateOf(loadTutorProgress(context)) }
    MaterialTheme(motionScheme = MotionScheme.expressive()) {
        val result = catalogResult
        when {
            result == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            result.isFailure -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.tutor_load_failed), style = MaterialTheme.typography.bodyLarge)
            }
            else -> {
                val catalog = result.getOrThrow()
                val lesson = catalog.lesson(lessonId)
                val readerState = rememberSaveableStateHolder()
                readerState.SaveableStateProvider(lesson?.id ?: "library") {
                    if (lesson == null) TutorLibrary(catalog, progress, onLesson, onStartTutor)
                    else TutorReader(catalog, lesson, progress,
                        onReportQuiz = { score ->
                            val best = maxOf(score, progress.scores[lesson.id] ?: 0)
                            val next = progress.copy(
                                scores = progress.scores + (lesson.id to best),
                                completed = if (score >= 2) progress.completed + lesson.id else progress.completed,
                                weakTopics = if (score >= 2) progress.weakTopics - lesson.category
                                    else progress.weakTopics + lesson.category,
                            ).let { it.copy(level = levelFor(it.completed, catalog)) }
                            saveTutorProgress(context, next)
                            progress = next
                        },
                        onLesson = onLesson, onStartTutor = onStartTutor)
                }
            }
        }
    }
}

@Composable
private fun TutorLibrary(
    catalog: TutorCatalog, progress: TutorProgress,
    onLesson: (String?) -> Unit, onStartTutor: (TutorLesson?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val maxLevel = catalog.lessons.maxOfOrNull { it.level } ?: 1
    val doneCount = catalog.lessons.count { it.id in progress.completed }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "hero") {
            Surface(shape = RoundedCornerShape(32.dp, 32.dp, 56.dp, 32.dp), color = scheme.primaryContainer,
                contentColor = scheme.onPrimaryContainer) {
                Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Icon(Icons.Outlined.School, null, Modifier.size(36.dp))
                    Text(stringResource(R.string.tutor_hero_title), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.tutor_hero_body), style = MaterialTheme.typography.bodyLarge)
                    Text(stringResource(R.string.tutor_offline), style = MaterialTheme.typography.labelMedium)
                    Text(stringResource(R.string.tutor_progress, doneCount, catalog.lessons.size), style = MaterialTheme.typography.labelLarge)
                    LinearProgressIndicator(progress = { doneCount.toFloat() / catalog.lessons.size.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth(), color = scheme.primary, trackColor = scheme.primary.copy(alpha = .12f))
                    Text(
                        if (progress.level > maxLevel) stringResource(R.string.tutor_all_done)
                        else stringResource(R.string.tutor_level, progress.level),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    val weak = progress.weakTopics.mapNotNull { id -> catalog.categories.firstOrNull { it.id == id }?.title }
                    Text(
                        if (weak.isEmpty()) stringResource(R.string.tutor_weak_none)
                        else stringResource(R.string.tutor_weak, weak.joinToString(", ")),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = { onStartTutor(null) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Outlined.School, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.tutor_start))
                    }
                }
            }
        }
        for (level in 1..maxLevel) {
            val levelLessons = catalog.lessonsForLevel(level)
            if (levelLessons.isNotEmpty()) {
                item(key = "level:$level") {
                    Column(Modifier.padding(top = 16.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        TutorHeading(stringResource(R.string.tutor_level, level))
                    }
                }
                items(levelLessons, key = { it.id }) { lesson ->
                    val locked = lesson.prerequisites.any { it !in progress.completed }
                    val missing = lesson.prerequisites.firstOrNull { it !in progress.completed }?.let(catalog::lesson)
                    TutorLessonCard(lesson, complete = lesson.id in progress.completed, locked = locked,
                        lockedHint = missing?.let { stringResource(R.string.tutor_prerequisite, it.title) },
                        onClick = { onLesson(lesson.id) })
                }
            }
        }
    }
}

@Composable
private fun TutorLessonCard(lesson: TutorLesson, complete: Boolean, locked: Boolean, lockedHint: String?, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp),
        color = scheme.surfaceContainerLow, contentColor = scheme.onSurface) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Surface(shape = RoundedCornerShape(16.dp), color = scheme.surfaceContainerHighest, contentColor = scheme.primary) {
                Icon(tutorCategoryIcon(lesson.category), null, Modifier.padding(12.dp).size(22.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(lesson.title, style = MaterialTheme.typography.titleMedium)
                Text(lesson.summary, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                if (complete) Text(stringResource(R.string.tutor_completed_label), style = MaterialTheme.typography.labelMedium, color = scheme.primary)
                if (locked && lockedHint != null) Text(lockedHint, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
            Icon(if (complete) Icons.Outlined.CheckCircle else if (locked) Icons.Outlined.Lock else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                null, Modifier.size(20.dp))
        }
    }
}

@Composable
private fun TutorReader(
    catalog: TutorCatalog, lesson: TutorLesson, progress: TutorProgress,
    onReportQuiz: (Int) -> Unit, onLesson: (String?) -> Unit, onStartTutor: (TutorLesson?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val category = catalog.categories.first { it.id == lesson.category }
    val locked = lesson.prerequisites.any { it !in progress.completed }
    val missing = lesson.prerequisites.firstOrNull { it !in progress.completed }?.let(catalog::lesson)
    val bestScore = progress.scores[lesson.id]
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 12.dp, 16.dp, 32.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item(key = "navigation") {
            TextButton(onClick = { onLesson(null) }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.School, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.tutor_back))
            }
        }
        item(key = "title") {
            Surface(shape = RoundedCornerShape(32.dp, 32.dp, 48.dp, 32.dp), color = scheme.primaryContainer, contentColor = scheme.onPrimaryContainer) {
                Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(tutorCategoryIcon(lesson.category), null, Modifier.size(20.dp))
                        Text(category.title, style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.weight(1f))
                        Text(stringResource(R.string.tutor_level, lesson.level), style = MaterialTheme.typography.labelLarge)
                    }
                    Text(lesson.title, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                    Text(lesson.summary, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        item(key = "steps-heading") { TutorHeading(stringResource(R.string.tutor_steps)) }
        items(lesson.steps.size, key = { "step:$it" }) { index ->
            val step = lesson.steps[index]
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Surface(shape = CircleShape, color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer) {
                    Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { Text("${index + 1}", style = MaterialTheme.typography.titleSmall) }
                }
                Column(Modifier.weight(1f).padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(step.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    TutorBody(step.body)
                }
            }
        }
        lesson.example?.let { example -> item(key = "example") {
            TutorPanel(Icons.Outlined.ChatBubbleOutline, stringResource(R.string.tutor_example), scheme.secondaryContainer) {
                TutorBody(example)
                OutlinedButton(onClick = {
                    copyText(context, example, context.getString(R.string.tutor_example))
                    Toast.makeText(context, R.string.tutor_copied, Toast.LENGTH_SHORT).show()
                }) { Icon(Icons.Outlined.ContentCopy, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.tutor_copy_example)) }
            }
        } }
        item(key = "outcome") {
            TutorPanel(Icons.Outlined.CheckCircle, stringResource(R.string.tutor_outcome), scheme.tertiaryContainer) { TutorBody(lesson.outcome) }
        }
        item(key = "start") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { onStartTutor(lesson) }, enabled = !locked, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.School, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.tutor_start_lesson))
                }
                if (locked && missing != null) Text(stringResource(R.string.tutor_prerequisite, missing.title),
                    style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
        }
        item(key = "quiz") {
            TutorPanel(Icons.Outlined.Quiz, stringResource(R.string.tutor_quiz_title), scheme.surfaceContainerLow) {
                Text(stringResource(R.string.tutor_quiz_question), style = MaterialTheme.typography.bodyLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (score in 0..3) {
                        FilterChip(selected = bestScore == score, onClick = { onReportQuiz(score) },
                            label = { Text("$score") })
                    }
                }
                if (bestScore != null) Text(
                    stringResource(if (bestScore >= 2) R.string.tutor_quiz_passed else R.string.tutor_quiz_retry),
                    style = MaterialTheme.typography.bodyMedium, color = scheme.primary,
                )
                Text(stringResource(R.string.tutor_quiz_note), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
        catalog.nextLesson(lesson)?.let { next -> item(key = "next") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TutorHeading(stringResource(R.string.tutor_next))
                TutorLessonCard(next, complete = next.id in progress.completed,
                    locked = next.prerequisites.any { it !in progress.completed },
                    lockedHint = null, onClick = { onLesson(next.id) })
            }
        } }
    }
}

@Composable
private fun tutorCategoryIcon(category: String): ImageVector = when (category) {
    "start" -> Icons.Outlined.WavingHand
    "variables" -> Icons.Outlined.Inventory2
    "logic" -> Icons.Outlined.AccountTree
    "loops" -> Icons.Outlined.Repeat
    "functions" -> Icons.Outlined.Build
    "android" -> Icons.Outlined.PhoneAndroid
    else -> Icons.Outlined.School
}

@Composable
private fun TutorPanel(icon: ImageVector, title: String, color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val foreground = when (color) {
        scheme.primaryContainer -> scheme.onPrimaryContainer
        scheme.secondaryContainer -> scheme.onSecondaryContainer
        scheme.tertiaryContainer -> scheme.onTertiaryContainer
        else -> scheme.onSurface
    }
    Surface(shape = RoundedCornerShape(24.dp), color = color, contentColor = foreground) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, null, Modifier.size(20.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            }
            content()
        }
    }
}

@Composable
private fun TutorHeading(text: String) = Text(text, style = MaterialTheme.typography.titleLarge,
    modifier = Modifier.semantics { heading() })

@Composable
private fun TutorBody(text: String) {
    SelectionContainer { Text(text, style = MaterialTheme.typography.bodyLarge) }
}

private fun copyText(context: Context, text: String, label: String) {
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
}
