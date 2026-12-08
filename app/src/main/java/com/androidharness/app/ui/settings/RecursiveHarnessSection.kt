package com.androidharness.app.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.data.ChatModelChoice
import com.androidharness.app.evolve.Archive
import com.androidharness.app.evolve.ArchiveEntry
import com.androidharness.app.evolve.ArchiveStatus
import com.androidharness.app.evolve.DayUsage
import com.androidharness.app.evolve.Doctor
import com.androidharness.app.evolve.DoctorStatus
import com.androidharness.app.evolve.EvalReport
import com.androidharness.app.evolve.EvalSuite
import com.androidharness.app.evolve.EvolveRole
import com.androidharness.app.evolve.EvolveRunPhase
import com.androidharness.app.evolve.EvolveSettings
import com.androidharness.app.evolve.EvolveUsageStore
import com.androidharness.app.evolve.GenomeBackup
import com.androidharness.app.evolve.LastRun
import com.androidharness.app.evolve.Lesson
import com.androidharness.app.evolve.ManualPromoteDecision
import com.androidharness.app.evolve.PromotionGate
import com.androidharness.app.sessionmemory.PendingLesson
import com.androidharness.app.evolve.manualPromoteDecision
import com.androidharness.app.evolve.showManualPromote
import com.androidharness.app.evolve.RealProjectEvaluator
import com.androidharness.app.evolve.TaskStatus
import com.androidharness.app.llm.effectiveApiKey
import com.androidharness.app.ui.chat.components.ModelPickerSheet
import com.androidharness.app.ui.common.AppLinearProgressIndicator
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * An open manual-promote confirmation dialog (P14): the row, the
 * decision that opened it, and whether the parent — not the
 * candidate — is the one without a report.
 */
private data class ManualPromoteDialog(
    val entry: ArchiveEntry,
    val decision: ManualPromoteDecision,
    val parentMissing: Boolean,
)

/**
 * Settings → Coding → Recursive harness, on its own page. The runner is real: the proposer
 * model writes candidate genomes, the worker model does the live benchmark
 * tasks under each candidate, and the critic verifies the results. A run
 * proposes, evaluates and archives; only a candidate that meets the gate
 * rule is offered for promotion, and promotion still needs a tap on the
 * approval card below — never automatic, never from a tool. Any archived
 * genome can also be promoted by hand from its row (P14): the gate's
 * verdict is shown first, and a vetoed genome can never be promoted.
 * If no model is configured for the proposer or the worker, the run
 * refuses instead of scoring anything fake.
 *
 * Presentation (P13): the section is grouped into Material3 cards with
 * status chips, so the state of the harness is visible at a glance. The
 * cards only rearrange what was already here; every behaviour, string
 * and button is the same as before.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecursiveHarnessSection(container: AppContainer) {
    val context = LocalContext.current
    val host = container.evolveHost
    val scope = rememberCoroutineScope()
    val providers by container.providers.providers.collectAsStateWithLifecycle(initialValue = emptyList())
    val catalogs by container.providers.catalogs.collectAsStateWithLifecycle(initialValue = emptyMap())
    var evolveSettings by remember { mutableStateOf(host.settings) }
    var pickingRole by remember { mutableStateOf<EvolveRole?>(null) }
    // Fallback picking (P13): a second picking state that opens the same
    // ModelPickerSheet, but adds the choice to the role's fallback list
    // instead of replacing its primary.
    var pickingFallbackFor by remember { mutableStateOf<EvolveRole?>(null) }
    var entries by remember { mutableStateOf<List<ArchiveEntry>>(emptyList()) }
    var activeLabel by remember { mutableStateOf<String?>(null) }
    // The active genome's id, for the per-row delete guard (P9).
    var activeId by remember { mutableStateOf<String?>(null) }
    // The run lives in the host, not in this screen: leaving Settings does
    // not stop it, and coming back shows its live state.
    val runState by host.runState.collectAsStateWithLifecycle(initialValue = null)
    val running = runState?.running == true
    var localError by remember { mutableStateOf<String?>(null) }
    var promotableText by remember { mutableStateOf<String?>(null) }
    var backupMessage by remember { mutableStateOf<String?>(null) }
    var backupBusy by remember { mutableStateOf(false) }
    // Usage meter (P13): today's observed usage, reloaded with the rest
    // of the section. The store lives in the same evolve directory as
    // the genomes; the caller records into the same file.
    val usageStore = remember { EvolveUsageStore.at(File(context.filesDir, "evolve")) }
    var usageToday by remember { mutableStateOf<DayUsage?>(null) }
    // Lessons (P15): corrections the user made twice or more, as
    // texts for the next candidate. Loaded with the rest of the
    // section; the store lives in the same evolve directory.
    var lessons by remember { mutableStateOf<List<Lesson>>(emptyList()) }
    // Signal counter (P15-fix): how many correction signals have
    // been recorded in total, so recording is visible even before
    // any signal repeats enough to become a lesson.
    var signalCount by remember { mutableStateOf(0L) }
    // Pending lessons (Part A, session memory): extracted from
    // sessions that used tools, waiting for approve/reject here.
    // Nothing pending is read by the proposer.
    var pendingLessons by remember { mutableStateOf<List<PendingLesson>>(emptyList()) }
    // Archive rows expand in place (P13): the collapsed row shows the
    // label and score; the detail lines appear on tap.
    var expandedEntryId by remember { mutableStateOf<String?>(null) }
    // Manual promote (P14): the row whose confirmation dialog is open,
    // if any, with the decision that opened it.
    var promoteDialog by remember { mutableStateOf<ManualPromoteDialog?>(null) }
    // Toolchain (P7): what the test runner reports right now. Read once
    // at composition and again on refresh; the runner's getter reads the
    // Linux environment marker live, so no restart is needed to pick up
    // an install.
    var toolchainReady by remember { mutableStateOf(RealProjectEvaluator.commandRunner.toolchainReady) }
    // Full run report (P7, persisted in P8): the latest run's best
    // candidate — the promotable one when there is one, else the newest
    // archived candidate — with its per-task report and its parent's
    // scores. The pointer lives in storage (last-run.json), so the
    // block loads after an app restart with no run this session.
    var reportEntry by remember { mutableStateOf<ArchiveEntry?>(null) }
    var reportCandidate by remember { mutableStateOf<EvalReport?>(null) }
    var reportParent by remember { mutableStateOf<EvalReport?>(null) }
    var lastRun by remember { mutableStateOf<LastRun?>(null) }
    // Doctor preflight (P8): the latest check results, for the checklist.
    val doctor by host.doctorState.collectAsStateWithLifecycle(initialValue = null)
    var doctorBusy by remember { mutableStateOf(false) }

    LaunchedEffect(runState?.promotableId) {
        val id = runState?.promotableId
        promotableText = if (id == null) null else withContext(Dispatchers.IO) {
            val genome = host.store.load(id)
            val report = host.store.report(id)
            buildString {
                append(genome?.label?.ifBlank { id } ?: id)
                report?.let { append(" — %.0f%%".format(it.successRate * 100)) }
            }
        }
    }

    fun modelLabel(choice: ChatModelChoice?): String {
        if (choice == null) return context.getString(R.string.recursive_harness_model_fallback)
        val name = providers.firstOrNull { it.id == choice.providerId }?.name ?: choice.providerId
        return "$name · ${choice.model}"
    }

    fun roleTitle(role: EvolveRole): String = when (role) {
        EvolveRole.PROPOSER -> context.getString(R.string.recursive_harness_proposer)
        EvolveRole.WORKER -> context.getString(R.string.recursive_harness_worker)
        EvolveRole.CRITIC -> context.getString(R.string.recursive_harness_critic)
    }

    // Score text for the report block: "75% (holdout 67%)".
    fun scoreText(successRate: Double, holdoutScore: Double?): String = buildString {
        append("%.0f%%".format(successRate * 100))
        holdoutScore?.let { append(" (holdout ").append("%.0f%%".format(it * 100)).append(")") }
    }

    /** Replace one role's fallback list; the host normalizes (dedupe, cap 4) on save. */
    fun updateFallbacks(role: EvolveRole, fallbacks: List<ChatModelChoice>) {
        val updated = when (role) {
            EvolveRole.PROPOSER -> evolveSettings.copy(proposerFallbacks = fallbacks)
            EvolveRole.WORKER -> evolveSettings.copy(workerFallbacks = fallbacks)
            EvolveRole.CRITIC -> evolveSettings.copy(criticFallbacks = fallbacks)
        }
        host.updateSettings(updated)
        evolveSettings = host.settings
    }

    suspend fun refresh() {
        withContext(Dispatchers.IO) {
            entries = host.archive.entries().sortedByDescending { it.createdAt }
            activeId = host.store.active()?.genomeId
            activeLabel = host.store.active()?.let { active ->
                host.store.load(active.genomeId)?.label?.ifBlank { active.genomeId }
            }
            toolchainReady = RealProjectEvaluator.commandRunner.toolchainReady
            lastRun = host.store.lastRun()
            usageToday = usageStore.today()
            lessons = host.lessonStore.activeLessons()
            signalCount = host.lessonStore.totalSignals()
            pendingLessons = container.sessionMemory.pendingLessons()
        }
    }

    /** Promote one archive row by hand (P14): the same gate call as the run's approval card, with the same error handling — a failure shows as text, never a crash. */
    fun promoteEntry(entry: ArchiveEntry) {
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.Default) {
                    host.gate.promote(entry.genomeId, PromotionGate.Approval("you"))
                }
            }.getOrElse { Result.failure(it) }
            if (result.isSuccess) {
                refresh()
            } else {
                localError = result.exceptionOrNull()?.message
                    ?: context.getString(R.string.recursive_harness_run_failed)
            }
        }
    }

    // Full run report (P7, persisted in P8): the candidate comes from
    // the stored last-run pointer, falling back to the newest archived
    // candidate when the last run produced none; nothing when the
    // archive is empty. The block's EXISTENCE no longer depends on the
    // session's run state — only the P6 live-progress block does.
    val reportGenomeId = lastRun?.candidateId ?: entries.firstOrNull()?.genomeId
    LaunchedEffect(reportGenomeId) {
        if (reportGenomeId == null) {
            reportEntry = null
            reportCandidate = null
            reportParent = null
        } else {
            withContext(Dispatchers.IO) {
                val entry = host.archive.entries().firstOrNull { it.genomeId == reportGenomeId }
                reportEntry = entry
                reportCandidate = host.store.report(reportGenomeId)
                reportParent = entry?.parent?.let { host.store.report(it) }
            }
        }
    }

    LaunchedEffect(host) { refresh() }

    // The archive gains entries while a run is going; reload when it ends.
    LaunchedEffect(runState?.running) {
        if (runState?.running == false && runState != null) refresh()
    }

    // Live progress (P6): the elapsed clock ticks once a second from the
    // run's start, which the host records; nothing here is estimated.
    var elapsedSeconds by remember { mutableStateOf(0L) }
    LaunchedEffect(running, runState?.startedAtMs) {
        val start = runState?.startedAtMs
        if (!running || start == null) return@LaunchedEffect
        while (true) {
            elapsedSeconds = (System.currentTimeMillis() - start) / 1000
            delay(1000)
        }
    }

    // Backup (P5): one JSON file with every genome, its report, the
    // archive and the active pointer, saved outside the app through the
    // system file picker — so a reinstall can never wipe a genome.
    // Import restores only through the existing checks and never
    // activates anything; a tampered file is refused with a clear message.
    val suggestedBackupName = remember {
        "androidharness-genomes-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".json"
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupMessage = null
        localError = null
        backupBusy = true
        scope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val backup = GenomeBackup.build(host.store, host.archive)
                    GenomeBackup.encode(backup) to backup
                }
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                        it.write(prepared.first)
                    }
                }
                backupMessage = context.getString(
                    R.string.recursive_harness_export_done,
                    prepared.second.genomes.size, prepared.second.reports.size, prepared.second.entries.size,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                localError = context.getString(R.string.recursive_harness_backup_failed, e.message ?: "")
            } finally {
                backupBusy = false
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        backupMessage = null
        localError = null
        backupBusy = true
        scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalArgumentException(context.getString(R.string.recursive_harness_backup_open_failed))
                    val backup = GenomeBackup.decode(GenomeBackup.readBackupText(stream))
                    GenomeBackup.importInto(host.store, host.archive, backup)
                }
                backupMessage = buildString {
                    append(context.getString(
                        R.string.recursive_harness_import_done,
                        outcome.importedGenomes, outcome.importedReports, outcome.importedEntries, outcome.skippedGenomes,
                    ))
                    if (outcome.recomputed.isNotEmpty()) {
                        append(" ")
                        append(context.getString(
                            R.string.recursive_harness_import_recomputed,
                            outcome.recomputed.take(3).joinToString("; "),
                        ))
                    }
                    if (outcome.refusedGenomes.isNotEmpty()) {
                        append(" ")
                        append(context.getString(
                            R.string.recursive_harness_import_refused,
                            outcome.refusedGenomes.take(3).joinToString("; "),
                        ))
                    }
                }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                localError = context.getString(R.string.recursive_harness_backup_failed, e.message ?: "")
            } finally {
                backupBusy = false
            }
        }
    }

    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.recursive_harness_title), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.recursive_harness_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // (1) Status: the active genome, the caps, and the on/off
            // switch. When on, the agent follows the active genome's
            // instructions and enabled skills; when off, the agent
            // behaves as shipped. Runs work either way — evolving only
            // produces candidates, it never changes agent behavior by itself.
            EvolveCard(title = stringResource(R.string.recursive_harness_card_status)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.recursive_harness_active), fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium)
                    Text(activeLabel ?: stringResource(R.string.recursive_harness_none), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    stringResource(R.string.recursive_harness_caps),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            stringResource(R.string.recursive_harness_enabled),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            stringResource(R.string.recursive_harness_enabled_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = evolveSettings.enabled,
                        onCheckedChange = { checked ->
                            val updated = evolveSettings.copy(enabled = checked)
                            host.updateSettings(updated)
                            evolveSettings = updated
                        },
                    )
                }
            }

            // (2) Models: a real model per role, picked here. Unset means
            // the app's active provider and model, like the planner does.
            // Under each primary, its fallback targets (P13): models the
            // caller tries in order when the primary fails or answers
            // blank. A chip's x removes it; Add fallback opens the same
            // model picker to add one. At most 4 per role.
            EvolveCard(title = stringResource(R.string.recursive_harness_card_roles)) {
                listOf(EvolveRole.PROPOSER, EvolveRole.WORKER, EvolveRole.CRITIC).forEach { role ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                roleTitle(role),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                modelLabel(evolveSettings.choiceFor(role)),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(2f),
                            )
                            TextButton(onClick = { pickingRole = role }, enabled = !running) {
                                Text(stringResource(R.string.recursive_harness_change))
                            }
                        }
                        Text(
                            stringResource(R.string.recursive_harness_fallbacks),
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val fallbacks = evolveSettings.fallbacksFor(role)
                            fallbacks.forEach { choice ->
                                InputChip(
                                    selected = true,
                                    onClick = { updateFallbacks(role, fallbacks - choice) },
                                    enabled = !running,
                                    label = {
                                        Text(
                                            modelLabel(choice),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 200.dp),
                                        )
                                    },
                                    trailingIcon = {
                                        Icon(
                                            Icons.Filled.Close,
                                            context.getString(R.string.recursive_harness_fallback_remove, modelLabel(choice)),
                                            Modifier.size(14.dp),
                                        )
                                    },
                                )
                            }
                            if (fallbacks.size < EvolveSettings.MAX_FALLBACK_TARGETS) {
                                AssistChip(
                                    onClick = { pickingFallbackFor = role },
                                    enabled = !running,
                                    label = { Text(stringResource(R.string.recursive_harness_fallback_add)) },
                                )
                            }
                        }
                    }
                }
            }

            // (3) Usage today (P13): observed evolve usage per model —
            // tokens, calls, quota hits, fallback hops — plus a warning
            // line for any model that hit its quota limit today. The
            // provider's real quota ceiling is not published, so this
            // shows observed usage only, never a remaining quota or a
            // percent of quota.
            EvolveCard(title = stringResource(R.string.recursive_harness_card_usage)) {
                val day = usageToday
                if (day == null || day.models.isEmpty()) {
                    Text(
                        stringResource(R.string.recursive_harness_usage_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    day.models.entries
                        .sortedByDescending { it.value.promptTokens + it.value.completionTokens }
                        .forEach { (key, modelUsage) ->
                            Text(
                                context.getString(
                                    R.string.recursive_harness_usage_row,
                                    key,
                                    modelUsage.promptTokens + modelUsage.completionTokens,
                                    modelUsage.calls,
                                    modelUsage.quotaHits,
                                    modelUsage.fallbackHops,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (modelUsage.quotaHits > 0) {
                                Text(
                                    context.getString(
                                        R.string.recursive_harness_usage_quota_warning,
                                        key,
                                        modelUsage.quotaHits,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                }
                Text(
                    stringResource(R.string.recursive_harness_usage_limit_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // (3b) Lessons (P15): corrections the user made twice or
            // more, written as short texts for the next candidate. The
            // toggle decides whether the proposer reads them; recording
            // never stops. Each row shows how many candidates used the
            // lesson and how many of those were promoted — the only
            // measurement of whether a lesson helped. Delete removes
            // the lesson for good: it needs fresh repeats to come back.
            EvolveCard(title = stringResource(R.string.recursive_harness_card_lessons)) {
                Text(
                    stringResource(R.string.recursive_harness_lessons_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            stringResource(R.string.recursive_harness_lessons_enabled),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            stringResource(R.string.recursive_harness_lessons_enabled_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = evolveSettings.lessonsEnabled,
                        onCheckedChange = { checked ->
                            val updated = evolveSettings.copy(lessonsEnabled = checked)
                            host.updateSettings(updated)
                            evolveSettings = updated
                        },
                    )
                }
                // Signal counter (P15-fix): recording is visible here
                // even before any signal repeats enough to become a
                // lesson, so the card never looks dead while signals
                // are being recorded.
                Text(
                    stringResource(R.string.recursive_harness_lessons_signals, signalCount, lessons.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Pending lessons (Part A, session memory): extracted
                // from sessions that used tools, shown here for review
                // in the same card as the approved lessons. Approve
                // saves into the LessonStore; reject discards. Nothing
                // pending is ever read by the proposer.
                if (pendingLessons.isNotEmpty()) {
                    Text(
                        stringResource(R.string.recursive_harness_pending_lessons_title),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        stringResource(R.string.recursive_harness_pending_lessons_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    pendingLessons.forEach { pending ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(pending.text, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                context.getString(
                                    R.string.recursive_harness_pending_lesson_from,
                                    pending.sessionId.take(8),
                                    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(pending.createdAt)),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                container.sessionMemory.approveLesson(pending.id)
                                            }
                                            refresh()
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.ui_approve))
                                }
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                container.sessionMemory.rejectLesson(pending.id)
                                            }
                                            refresh()
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.recursive_harness_pending_reject))
                                }
                            }
                        }
                    }
                }
                if (lessons.isEmpty()) {
                    Text(
                        stringResource(R.string.recursive_harness_lessons_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    lessons.forEach { lesson ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(lesson.text, style = MaterialTheme.typography.bodyMedium)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    context.getString(
                                        R.string.recursive_harness_lessons_used,
                                        lesson.usedInCandidates,
                                        lesson.promotedWith,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) { host.lessonStore.deleteLesson(lesson.id) }
                                            refresh()
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.recursive_harness_archive_delete))
                                }
                            }
                        }
                    }
                }
            }

            // (4) Doctor preflight (P8): the checklist from the last run
            // or the last manual check. Each row shows what was checked
            // and how it came out, as a status chip; a Fix button appears
            // where a fix exists and reuses the existing flows — the
            // Linux environment install/update for toolchain items, the
            // model picker for key and ping items. A failed model ping
            // blocks a run; a missing toolchain switches it to the lite
            // suite. The toolchain line lives here because it decides
            // which suite the Doctor selects.
            EvolveCard(title = stringResource(R.string.recursive_harness_doctor_title)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(R.string.recursive_harness_doctor_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            if (doctorBusy || running) return@TextButton
                            val caller = host.modelCaller
                            if (caller == null) {
                                localError = context.getString(R.string.recursive_harness_run_failed)
                                return@TextButton
                            }
                            doctorBusy = true
                            localError = null
                            scope.launch {
                                try {
                                    withContext(Dispatchers.Default) {
                                        host.runDoctor(caller, File(context.filesDir, "evolve/work"))
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    localError = e.message
                                } finally {
                                    doctorBusy = false
                                }
                            }
                        },
                        enabled = !doctorBusy && !running,
                    ) {
                        Text(
                            stringResource(
                                if (doctorBusy) R.string.recursive_harness_doctor_checking
                                else R.string.recursive_harness_doctor_run,
                            ),
                        )
                    }
                }
                // Toolchain (P7): what the test runner reports — never a claim
                // that the toolchain was verified working. When it is missing,
                // the run uses the lite suite (16 live tasks, no real tasks).
                Text(
                    stringResource(
                        if (toolchainReady) R.string.recursive_harness_toolchain_ready
                        else R.string.recursive_harness_toolchain_missing,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val doctorResult = doctor
                if (doctorResult == null) {
                    Text(
                        stringResource(R.string.recursive_harness_doctor_never),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        context.getString(
                            R.string.recursive_harness_doctor_suite,
                            if (doctorResult.suiteId == EvalSuite.LITE.suiteId) "lite" else "full",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    doctorResult.blockReason?.let {
                        Text(
                            context.getString(R.string.recursive_harness_doctor_blocked, it),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    doctorResult.checks.forEach { check ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                buildString {
                                    append(check.title)
                                    check.value?.let { append(" (").append(it).append(")") }
                                    if (check.detail.isNotBlank()) append(": ").append(check.detail.take(200))
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            DoctorStatusChip(check.status)
                            if (check.status == DoctorStatus.FAIL || check.status == DoctorStatus.WARN) {
                                val role = Doctor.roleForCheck(check.id)
                                when {
                                    Doctor.isToolchainCheck(check.id) -> TextButton(
                                        onClick = {
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) {
                                                        val linuxEnv = container.linuxEnv
                                                        if (!linuxEnv.isReady) {
                                                            linuxEnv.install(linuxEnv.fullPackages).getOrThrow()
                                                        } else {
                                                            linuxEnv.updateEnvironment()
                                                        }
                                                    }
                                                    refresh()
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    localError = e.message
                                                }
                                            }
                                        },
                                        enabled = !running,
                                    ) {
                                        Text(stringResource(R.string.recursive_harness_doctor_fix))
                                    }
                                    role != null -> TextButton(
                                        onClick = { pickingRole = role },
                                        enabled = !running,
                                    ) {
                                        Text(stringResource(R.string.recursive_harness_doctor_fix))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // (5) Run: one evolution run, then an approval card for the
            // winner. The run lives in the host (app scope): leaving this
            // screen does not stop it, and coming back shows its live state.
            EvolveCard(title = stringResource(R.string.recursive_harness_card_run)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Button(
                        onClick = {
                            if (running) return@Button
                            val caller = host.modelCaller
                            if (caller == null) {
                                localError = context.getString(R.string.recursive_harness_run_failed)
                                return@Button
                            }
                            localError = null
                            host.startRun(caller, File(context.filesDir, "evolve/work"))
                        },
                        enabled = !running,
                    ) {
                        Text(stringResource(R.string.recursive_harness_run))
                    }
                    if (running) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.recursive_harness_running), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { host.cancelRun() }) {
                            Text(stringResource(R.string.recursive_harness_stop))
                        }
                    }
                }
                // Gate-feasibility refusal (P11): the run was not started
                // because the benchmark is saturated. Offered only here, so
                // a saturated refusal never silently becomes a run — the
                // person has to ask for it.
                if (runState?.saturated == true && !running) {
                    TextButton(
                        onClick = {
                            val caller = host.modelCaller ?: return@TextButton
                            localError = null
                            host.startRun(caller, File(context.filesDir, "evolve/work"), allowSaturated = true)
                        },
                    ) {
                        Text(stringResource(R.string.recursive_harness_run_anyway))
                    }
                }
                runState?.summary?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // Live progress (P6): shown only while the run is going, from
                // the host's state — so leaving Settings and coming back shows
                // the same live state. Counts and the current phase only: no
                // percent-complete and no ETA, because the total work is not
                // knowable in advance (budget, stagnation and quota can stop a
                // run early). The final summary above stays once it finishes.
                // The budget bar (P13) shows tokens used against the run
                // budget as a fraction spent — never a percent-complete or
                // an ETA of the run itself.
                if (running) {
                    runState?.let { progress ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                buildString {
                                    append(
                                        context.getString(
                                            R.string.recursive_harness_progress_generation,
                                            progress.generation, progress.maxGenerations,
                                        ),
                                    )
                                    append(" · ")
                                    append(
                                        when (progress.phase) {
                                            EvolveRunPhase.CHECKING -> context.getString(R.string.recursive_harness_progress_checking)
                                            EvolveRunPhase.PROPOSING -> context.getString(R.string.recursive_harness_progress_proposing)
                                            EvolveRunPhase.EVALUATING -> context.getString(R.string.recursive_harness_progress_evaluating)
                                            EvolveRunPhase.SCORING -> context.getString(R.string.recursive_harness_progress_scoring)
                                            EvolveRunPhase.DONE, null -> context.getString(R.string.recursive_harness_progress_proposing)
                                        },
                                    )
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                buildString {
                                    append(
                                        context.getString(
                                            R.string.recursive_harness_progress_candidate,
                                            progress.candidateIndex.coerceAtLeast(1), progress.maxCandidates,
                                        ),
                                    )
                                    val name = progress.candidateLabel?.ifBlank { null } ?: progress.candidateId
                                    if (name != null) {
                                        append(" · ").append(name)
                                    }
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                buildString {
                                    append(
                                        context.getString(
                                            R.string.recursive_harness_progress_tokens,
                                            progress.tokensUsed, progress.tokenBudget,
                                        ),
                                    )
                                    append(" · ")
                                    append(
                                        context.getString(
                                            R.string.recursive_harness_progress_elapsed,
                                            "%02d:%02d".format(elapsedSeconds / 60, elapsedSeconds % 60),
                                        ),
                                    )
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (progress.tokenBudget > 0) {
                                AppLinearProgressIndicator(
                                    progress = {
                                        (progress.tokensUsed.toFloat() / progress.tokenBudget.toFloat())
                                            .coerceIn(0f, 1f)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (progress.proposalFailures > 0) {
                                Text(
                                    buildString {
                                        append(
                                            context.getString(
                                                R.string.recursive_harness_progress_failures,
                                                progress.proposalFailures,
                                            ),
                                        )
                                        progress.lastFailureReason?.let {
                                            append(" — ")
                                            append(context.getString(R.string.recursive_harness_progress_last_failure, it))
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (progress.finishedCandidates.isNotEmpty()) {
                                Text(
                                    stringResource(R.string.recursive_harness_progress_finished),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                progress.finishedCandidates.forEach { finished ->
                                    Text(
                                        "${finished.label.ifBlank { finished.genomeId }} — ${"%.0f%%".format(finished.successRate * 100)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // (6) Full run report (P7, persisted in P8): one candidate at
            // a time, at most 22 tasks — the promotable candidate when
            // there is one, else the newest archived candidate. The
            // candidate comes from the stored last-run pointer, so the
            // block is there after an app restart with no run this
            // session. No invented numbers: parent scores come from the
            // parent's stored report, or the block says the parent was
            // never evaluated. An INVALID report is marked as such and
            // is never a promotion candidate. Each task shows its status
            // as a chip (P13); the detail text is unchanged.
            if (reportEntry != null) {
                val entry = reportEntry!!
                EvolveCard(title = stringResource(R.string.recursive_harness_report_title)) {
                    Text(
                        entry.label.ifBlank { entry.genomeId },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    reportCandidate?.let { candidate ->
                        Text(
                            context.getString(
                                R.string.recursive_harness_report_candidate,
                                scoreText(candidate.successRate, candidate.holdoutScore),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // P17: the suite grew to 22 tasks (v4), so a v3
                        // score and a v4 score are different denominators.
                        Text(
                            context.getString(
                                R.string.recursive_harness_report_suite,
                                candidate.suiteVersion,
                                candidate.tasks.size,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (reportParent != null && reportParent!!.suiteVersion != candidate.suiteVersion) {
                            Text(
                                context.getString(
                                    R.string.recursive_harness_report_suite_changed,
                                    reportParent!!.suiteVersion,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!candidate.valid) {
                            Text(
                                context.getString(
                                    R.string.recursive_harness_report_invalid,
                                    candidate.invalidReason ?: "",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (candidate.seeds.size > 1) {
                            Text(
                                context.getString(
                                    R.string.recursive_harness_report_seeds,
                                    candidate.seeds.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (reportParent != null) {
                        Text(
                            context.getString(
                                R.string.recursive_harness_report_parent,
                                entry.parent ?: "",
                                scoreText(reportParent!!.successRate, reportParent!!.holdoutScore),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            stringResource(R.string.recursive_harness_report_parent_none),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        entry.gateReason?.let {
                            context.getString(R.string.recursive_harness_report_gate, it)
                        } ?: stringResource(R.string.recursive_harness_report_ready),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    reportCandidate?.let { candidate ->
                        val training = candidate.tasks.filter { !it.holdout }
                        val holdout = candidate.tasks.filter { it.holdout }
                        if (training.isNotEmpty()) {
                            Text(
                                context.getString(
                                    R.string.recursive_harness_report_training,
                                    training.count { it.passed }, training.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            training.forEach { task ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    TaskStatusChip(task.resolvedStatus)
                                    Text(
                                        buildString {
                                            append(task.taskId)
                                            if (task.detail.isNotBlank()) append(" — ").append(task.detail.take(200))
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                        if (holdout.isNotEmpty()) {
                            Text(
                                context.getString(
                                    R.string.recursive_harness_report_holdout,
                                    holdout.count { it.passed }, holdout.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            holdout.forEach { task ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    TaskStatusChip(task.resolvedStatus)
                                    Text(
                                        buildString {
                                            append(task.taskId)
                                            if (task.detail.isNotBlank()) append(" — ").append(task.detail.take(200))
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            (runState?.error ?: localError)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            runState?.promotableId?.let { id ->
                EvolveCard {
                    Text(
                        stringResource(R.string.recursive_harness_promotable),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        promotableText ?: id,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            scope.launch {
                                val result = runCatching {
                                    withContext(Dispatchers.Default) {
                                        host.gate.promote(id, PromotionGate.Approval("you"))
                                    }
                                }.getOrElse { Result.failure(it) }
                                if (result.isSuccess) {
                                    host.dismissPromotable()
                                    refresh()
                                } else {
                                    localError = result.exceptionOrNull()?.message
                                        ?: context.getString(R.string.recursive_harness_run_failed)
                                }
                            }
                        }) {
                            Text(stringResource(R.string.recursive_harness_promote))
                        }
                        TextButton(onClick = { host.dismissPromotable() }) {
                            Text(stringResource(R.string.recursive_harness_dismiss))
                        }
                    }
                }
            }

            // (7) Backup (P5): one JSON file with every genome, its
            // report, the archive and the active pointer, saved outside
            // the app through the system file picker.
            EvolveCard(title = stringResource(R.string.recursive_harness_card_backup)) {
                Text(
                    stringResource(R.string.recursive_harness_backup_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { exportLauncher.launch(suggestedBackupName) },
                        enabled = !backupBusy,
                    ) {
                        Text(stringResource(R.string.recursive_harness_export))
                    }
                    Button(
                        onClick = { importLauncher.launch(arrayOf("application/json")) },
                        enabled = !backupBusy,
                    ) {
                        Text(stringResource(R.string.recursive_harness_import))
                    }
                }
                backupMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }

            // (8) Archive (P9): the list keeps the best 10 entries plus
            // the active genome's lineage and the last run's candidate;
            // older rows are pruned automatically after each run. Rows
            // expand in place (P13): tap a row to see its detail lines —
            // id, parent, hypothesis, gate reason — and its promote and
            // delete buttons. Deleting a row only removes it from the
            // list; the genome and its report stay saved and exportable.
            // Promoting a row (P14) activates that genome by hand: the
            // gate's verdict is checked first, and a vetoed genome never
            // gets a button at all.
            EvolveCard(title = stringResource(R.string.recursive_harness_card_archive)) {
                Text(
                    stringResource(R.string.recursive_harness_archive_kept),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (entries.isEmpty()) {
                    Text(stringResource(R.string.recursive_harness_empty), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    entries.take(20).forEach { entry ->
                        val expanded = expandedEntryId == entry.genomeId
                        Column(
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { expandedEntryId = if (expanded) null else entry.genomeId }
                                .padding(vertical = 4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    entry.label.ifBlank { entry.genomeId },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                entry.successRate?.let {
                                    Text(
                                        "%.0f%%".format(it * 100),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Text(
                                entry.status.name.lowercase().replaceFirstChar { it.uppercase() },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (expanded) {
                                Text(
                                    entry.genomeId,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                entry.parent?.let {
                                    Text(
                                        "parent $it",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (entry.hypothesis.isNotBlank()) {
                                    Text(entry.hypothesis, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                entry.gateReason?.let { reason ->
                                    Text(
                                        context.getString(R.string.recursive_harness_report_gate, reason),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    // Manual promote (P14): beside Delete, same
                                    // TextButton style. Never for the active
                                    // genome, never while a run is going, never
                                    // for a vetoed entry. On tap, the stored
                                    // reports decide: the gate approves and the
                                    // row promotes at once, otherwise a dialog
                                    // shows exactly why and asks for confirmation.
                                    if (showManualPromote(entry, activeId, running)) {
                                        TextButton(
                                            onClick = {
                                                scope.launch {
                                                    val candidate = withContext(Dispatchers.IO) {
                                                        host.store.report(entry.genomeId)
                                                    }
                                                    val parent = withContext(Dispatchers.IO) {
                                                        entry.parent?.let { host.store.report(it) }
                                                    }
                                                    val decision = manualPromoteDecision(
                                                        entry, activeId, running,
                                                        candidate, parent, evolveSettings,
                                                    )
                                                    when (decision) {
                                                        ManualPromoteDecision.Hidden -> Unit
                                                        ManualPromoteDecision.PromoteDirectly -> promoteEntry(entry)
                                                        ManualPromoteDecision.ConfirmUnevaluated -> promoteDialog =
                                                            ManualPromoteDialog(
                                                                entry, decision,
                                                                parentMissing = candidate != null,
                                                            )
                                                        is ManualPromoteDecision.ConfirmGateRejected -> promoteDialog =
                                                            ManualPromoteDialog(entry, decision, parentMissing = false)
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(stringResource(R.string.recursive_harness_promote))
                                        }
                                    }
                                    // Per-row delete (P9): rows only, never the active
                                    // genome, its lineage, the last run's candidate,
                                    // or a genome with children. The genome and its
                                    // report stay saved and exportable.
                                    if (Archive.canDeleteEntry(entry.genomeId, activeId, lastRun?.candidateId, entries)) {
                                        TextButton(
                                            onClick = {
                                                scope.launch {
                                                    withContext(Dispatchers.IO) { host.archive.remove(entry.genomeId) }
                                                    refresh()
                                                }
                                            },
                                        ) {
                                            Text(stringResource(R.string.recursive_harness_archive_delete))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Text(
                stringResource(R.string.recursive_harness_rule),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }

    // Manual-promote confirmation (P14): only when the gate did not
    // approve outright. The dialog names the exact situation — no
    // report yet, or the gate's reason — and warns that promoting
    // activates the genome without measured proof it beats its
    // parent. Confirm promotes; cancel does nothing.
    promoteDialog?.let { dialog ->
        val label = dialog.entry.label.ifBlank { dialog.entry.genomeId }
        AlertDialog(
            onDismissRequest = { promoteDialog = null },
            title = { Text(stringResource(R.string.recursive_harness_promote_confirm_title, label)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (val decision = dialog.decision) {
                        ManualPromoteDecision.ConfirmUnevaluated -> Text(
                            if (dialog.parentMissing) stringResource(R.string.recursive_harness_promote_parent_unevaluated)
                            else stringResource(R.string.recursive_harness_promote_unevaluated),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        is ManualPromoteDecision.ConfirmGateRejected -> Text(
                            stringResource(
                                R.string.recursive_harness_promote_gate_rejected,
                                decision.reason.take(200),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        else -> Unit
                    }
                    Text(
                        stringResource(R.string.recursive_harness_promote_warning),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    promoteDialog = null
                    promoteEntry(dialog.entry)
                }) { Text(stringResource(R.string.recursive_harness_promote)) }
            },
            dismissButton = {
                TextButton(onClick = { promoteDialog = null }) {
                    Text(stringResource(R.string.settings_action_cancel))
                }
            },
        )
    }

    // One picker for both picking states: replacing a primary
    // (pickingRole) or adding a fallback (pickingFallbackFor). Adding
    // dedupes and caps at 4 through the host's normalize on save; adding
    // a duplicate or the primary itself is a no-op.
    val picking = pickingRole ?: pickingFallbackFor
    picking?.let { role ->
        val isFallbackPick = pickingFallbackFor != null
        val current = if (isFallbackPick) null else evolveSettings.choiceFor(role)
        ModelPickerSheet(
            providers = providers,
            activeProviderId = current?.providerId,
            activeModel = current?.model,
            catalogs = catalogs,
            onDismiss = { pickingRole = null; pickingFallbackFor = null },
            onSelect = { providerId, model ->
                val chosen = model
                    ?: providers.firstOrNull { it.id == providerId }?.model
                    ?: return@ModelPickerSheet
                val updated = if (isFallbackPick) {
                    val choice = ChatModelChoice(providerId, chosen)
                    when (role) {
                        EvolveRole.PROPOSER -> evolveSettings.copy(proposerFallbacks = evolveSettings.proposerFallbacks + choice)
                        EvolveRole.WORKER -> evolveSettings.copy(workerFallbacks = evolveSettings.workerFallbacks + choice)
                        EvolveRole.CRITIC -> evolveSettings.copy(criticFallbacks = evolveSettings.criticFallbacks + choice)
                    }
                } else {
                    when (role) {
                        EvolveRole.PROPOSER -> evolveSettings.copy(proposerModel = ChatModelChoice(providerId, chosen))
                        EvolveRole.WORKER -> evolveSettings.copy(workerModel = ChatModelChoice(providerId, chosen))
                        EvolveRole.CRITIC -> evolveSettings.copy(criticModel = ChatModelChoice(providerId, chosen))
                    }
                }
                host.updateSettings(updated)
                evolveSettings = host.settings
                pickingRole = null
                pickingFallbackFor = null
            },
            onRefreshCatalog = { providerId ->
                val provider = providers.firstOrNull { it.id == providerId }
                val key = container.providers.apiKey(providerId)
                when {
                    provider == null -> context.getString(R.string.ui_unknown_provider)
                    else -> {
                        val usable = provider.effectiveApiKey(key)
                        if (usable.isBlank()) context.getString(R.string.ui_no_api_key_for_this_provider)
                        else when (val result = com.androidharness.app.llm.ModelCatalog.listModels(provider, usable)) {
                            is com.androidharness.app.llm.ModelCatalog.Result.Models -> {
                                container.providers.saveCatalog(providerId, result.models)
                                null
                            }
                            is com.androidharness.app.llm.ModelCatalog.Result.Failed -> result.message
                        }
                    }
                }
            },
            onAddCustomModel = { providerId, model, reasoning ->
                scope.launch { container.providers.addCustomModel(providerId, model, reasoning) }
            },
            onDeleteCustomModel = { providerId, model ->
                scope.launch { container.providers.removeCustomModel(providerId, model) }
            },
            onEnableProvider = { id -> scope.launch { container.providers.setEnabled(id, true) } },
            onManageProviders = { pickingRole = null; pickingFallbackFor = null },
        )
    }
}

/** A card for one group of the Recursive Harness section (P13). */
@Composable
private fun EvolveCard(
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            title?.let {
                Text(it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            content()
        }
    }
}

/**
 * A small status chip. Colours come only from the MaterialTheme
 * colorScheme tokens — no hardcoded colours — so both themes stay
 * readable.
 */
@Composable
private fun StatusChip(text: String, containerColor: Color, contentColor: Color) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

/** The task-result chip for the run report (P13). */
@Composable
private fun TaskStatusChip(status: TaskStatus) {
    val scheme = MaterialTheme.colorScheme
    when (status) {
        TaskStatus.PASS -> StatusChip(
            stringResource(R.string.recursive_harness_report_task_passed),
            scheme.primaryContainer, scheme.onPrimaryContainer,
        )
        TaskStatus.FAIL -> StatusChip(
            stringResource(R.string.recursive_harness_report_task_failed),
            scheme.errorContainer, scheme.onErrorContainer,
        )
        TaskStatus.ERROR -> StatusChip(
            stringResource(R.string.recursive_harness_report_task_error),
            scheme.errorContainer, scheme.onErrorContainer,
        )
        TaskStatus.SKIPPED -> StatusChip(
            stringResource(R.string.recursive_harness_report_task_skipped),
            scheme.secondaryContainer, scheme.onSecondaryContainer,
        )
    }
}

/** The Doctor-check chip for the preflight checklist (P13). */
@Composable
private fun DoctorStatusChip(status: DoctorStatus) {
    val scheme = MaterialTheme.colorScheme
    when (status) {
        DoctorStatus.PASS -> StatusChip(
            stringResource(R.string.recursive_harness_doctor_pass),
            scheme.primaryContainer, scheme.onPrimaryContainer,
        )
        DoctorStatus.FAIL -> StatusChip(
            stringResource(R.string.recursive_harness_doctor_fail),
            scheme.errorContainer, scheme.onErrorContainer,
        )
        DoctorStatus.WARN -> StatusChip(
            stringResource(R.string.recursive_harness_doctor_warn),
            scheme.tertiaryContainer, scheme.onTertiaryContainer,
        )
        DoctorStatus.UNKNOWN -> StatusChip(
            stringResource(R.string.recursive_harness_doctor_unknown),
            scheme.surfaceContainerHighest, scheme.onSurfaceVariant,
        )
    }
}
