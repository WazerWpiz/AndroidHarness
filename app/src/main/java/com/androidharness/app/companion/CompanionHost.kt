package com.androidharness.app.companion

import com.androidharness.app.AppContainer
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.evolve.EvolveUsageStore
import com.androidharness.app.evolve.GenomeStore
import com.androidharness.app.data.AppSettings
import java.io.File
import kotlinx.coroutines.flow.first

/**
 * P18 step 1 — the silent host. No model call, no WorkManager sweep, no
 * think loop (those are step 2). What it does, and only when the master
 * toggle is ON:
 *
 * - First enable ("wake"): read the state digest once, write the
 *   observation + one initial reflection (from GLOBAL memory) to the
 *   audit log, create the companion's own chat once, and write exactly
 *   ONE introduction message into that chat. No notification, no sound,
 *   no vibration.
 * - Re-enable: reuse the old chat, write one "resumed" observation to
 *   the audit log, and stay silent — no second introduction.
 * - Disabled: do nothing at all. [wake] returns [WakeResult.Disabled]
 *   and writes NOTHING to the audit log, so "toggle OFF → no trace"
 *   is verifiable.
 *
 * The host never touches the master toggle or the permission list — those
 * are user-only (see [CompanionPermission]). It cannot enable itself.
 */
class CompanionHost(
    private val deps: Deps,
    private val audit: CompanionAuditLog,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** Everything the host needs from the app, behind one seam so unit tests can fake it. */
    interface Deps {
        suspend fun settings(): AppSettings
        suspend fun setCompanionSessionId(id: String)
        suspend fun findSession(id: String): Boolean
        suspend fun createSession(title: String): String
        suspend fun addAssistantMessage(sessionId: String, text: String)
        suspend fun collectSnapshot(): CompanionStateSnapshot
    }

    sealed interface WakeResult {
        /** Master toggle is OFF — nothing was read, written or created. */
        data object Disabled : WakeResult
        /** Toggle was turned back ON; the old chat is reused, no new greeting. */
        data class Resumed(val sessionId: String) : WakeResult
        /** First ever enable: chat created, digest read, intro written. */
        data class Awakened(val sessionId: String) : WakeResult
    }

    suspend fun wake(): WakeResult {
        val settings = deps.settings()
        if (!settings.companionEnabled) return WakeResult.Disabled
        val existingId = settings.companionSessionId
        if (existingId != null && deps.findSession(existingId)) {
            audit.append(CompanionAuditEvent(clock(), CompanionAuditLog.KIND_OBSERVATION,
                "Companion dinyalakan lagi; memakai chat lama."))
            return WakeResult.Resumed(existingId)
        }
        val sessionId = deps.createSession(CHAT_TITLE)
        deps.setCompanionSessionId(sessionId)
        val snapshot = deps.collectSnapshot()
        audit.append(CompanionAuditEvent(clock(), CompanionAuditLog.KIND_OBSERVATION,
            "Bangun pertama kali.\n${CompanionDigest.build(snapshot)}"))
        audit.append(CompanionAuditEvent(clock(), CompanionAuditLog.KIND_REFLECTION,
            CompanionDigest.initialReflection(snapshot.memorySummary)))
        deps.addAssistantMessage(sessionId, INTRO_MESSAGE)
        audit.append(CompanionAuditEvent(clock(), CompanionAuditLog.KIND_MESSAGE,
            "Pesan perkenalan ditulis ke chat pendamping."))
        return WakeResult.Awakened(sessionId)
    }

    companion object {
        const val CHAT_TITLE = "Companion"

        /** The one and only message step 1 ever writes into the chat. */
        const val INTRO_MESSAGE = "I'm active. I'll only speak when something matters."
    }
}

/** The real [CompanionHost.Deps]: reads the live app state, nothing else. */
class ContainerCompanionDeps(private val c: AppContainer) : CompanionHost.Deps {
    override suspend fun settings(): AppSettings = c.settings.settings.first()

    override suspend fun setCompanionSessionId(id: String) {
        c.settings.setCompanionSessionId(id)
    }

    override suspend fun findSession(id: String): Boolean = c.sessions.session(id) != null

    override suspend fun createSession(title: String): String = c.sessions.createSession(title)

    override suspend fun addAssistantMessage(sessionId: String, text: String) {
        c.sessions.addMessage(sessionId, ChatMessage(role = Role.ASSISTANT, text = text))
    }

    override suspend fun collectSnapshot(): CompanionStateSnapshot {
        val now = System.currentTimeMillis()
        val history = c.automation.repository.history.value
        val last = history.maxByOrNull { it.startedAt }
        val automationSummary = last?.let {
            val at = it.finishedAt ?: it.startedAt
            "${it.title} — ${it.status.name}, ${CompanionDigest.formatTime(at)}"
        }.orEmpty()
        val lastError = history
            .filter { it.status.name == "FAILED" || it.status.name == "BLOCKED" }
            .maxByOrNull { it.startedAt }
            ?.message?.takeIf { it.isNotBlank() }
        val evolveRoot = File(c.appContext.filesDir, "evolve")
        val lastRun = runCatching { GenomeStore(evolveRoot).lastRun() }.getOrNull()
        val evolveLastRun = lastRun?.let {
            val summary = it.summary.ifBlank { "run selesai" }
            if (it.finishedAt > 0) "$summary (${CompanionDigest.formatTime(it.finishedAt)})" else summary
        }.orEmpty()
        val usage = EvolveUsageStore.at(evolveRoot).today()
        val projects = runCatching { c.workspace.projects.first() }.getOrNull().orEmpty()
        val workspaceSummary = when (projects.size) {
            0 -> "tidak ada project"
            1 -> "1 project"
            else -> "${projects.size} project"
        }
        val memory = runCatching {
            c.memory.promptBlock(null, maxChars = 800, countUse = false)
        }.getOrNull()
        return CompanionStateSnapshot(
            nowMillis = now,
            automationSummary = automationSummary,
            evolveLastRun = evolveLastRun,
            usageToday = usage,
            lastError = lastError,
            workspaceSummary = workspaceSummary,
            memorySummary = memory,
        )
    }
}
