package com.androidharness.app.companion

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * P18 step 1 — the companion's audit log. Every observation, reflection,
 * decision, message and action the companion takes is one JSON line in
 * `filesDir/companion/audit.jsonl`, newest at the end, capped at
 * [MAX_LINES] lines. Without this log the companion may never be claimed
 * "alive": the log is the proof of what it did and why.
 *
 * A missing or corrupt file reads as empty — a bad audit file must never
 * block the app or the Settings screen. Corrupt lines are skipped, not
 * fatal.
 */
@Serializable
data class CompanionAuditEvent(
    val ts: Long,
    /** One of [CompanionAuditLog.KIND_OBSERVATION], [CompanionAuditLog.KIND_REFLECTION], [CompanionAuditLog.KIND_DECISION], [CompanionAuditLog.KIND_MESSAGE], [CompanionAuditLog.KIND_TOGGLE]. */
    val kind: String,
    val detail: String,
    /** Tokens the provider reported for the model call this event records, if any. Null on old lines. */
    val tokens: Long? = null,
)

class CompanionAuditLog(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** All events, oldest first. Empty when the file is missing or unreadable. */
    @Synchronized
    fun readAll(): List<CompanionAuditEvent> {
        if (!file.isFile) return emptyList()
        return runCatching { file.readLines() }.getOrNull().orEmpty()
            .mapNotNull { line -> runCatching { json.decodeFromString(CompanionAuditEvent.serializer(), line) }.getOrNull() }
    }

    /** Append one event, then trim to the newest [MAX_LINES] lines. */
    @Synchronized
    fun append(event: CompanionAuditEvent) {
        val parent = file.parentFile ?: return
        parent.mkdirs()
        val line = json.encodeToString(CompanionAuditEvent.serializer(), event) + "\n"
        runCatching { file.appendText(line) }.onFailure { return }
        val lines = runCatching { file.readLines() }.getOrNull() ?: return
        if (lines.size > MAX_LINES) {
            runCatching { file.writeText(lines.takeLast(MAX_LINES).joinToString("\n", postfix = "\n")) }
        }
    }

    companion object {
        /** Lines of history kept; older lines are dropped on append. */
        const val MAX_LINES = 500

        const val KIND_OBSERVATION = "observation"
        const val KIND_REFLECTION = "reflection"
        const val KIND_DECISION = "decision"
        const val KIND_MESSAGE = "message"
        const val KIND_TOGGLE = "toggle"

        // Written by step 2+ only; step 1 never emits them, so the
        // metrics computed from the log stay honestly zero until then.
        const val KIND_SPEAK = "speak"
        const val KIND_SPEAK_ACTED = "speak_acted"
        const val KIND_SPEAK_IGNORED = "speak_ignored"
        const val KIND_CORRECTION = "correction"
        const val KIND_FALSE_SPEAK = "false_speak"
        const val KIND_OUT_OF_PERMISSION = "out_of_permission"

        fun at(filesDir: File): CompanionAuditLog =
            CompanionAuditLog(File(File(filesDir, "companion"), "audit.jsonl"))
    }
}
