package com.androidharness.app.companion

import com.androidharness.app.evolve.DayUsage
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * P18 step 1 — the state digest. A deterministic, read-only summary of
 * what is happening in the app, built WITHOUT any model call. The
 * observer (step 2) reads this; step 1 only writes it to the audit log
 * once, when the companion first wakes.
 *
 * The digest is capped at [MAX_CHARS] characters so a future think loop
 * can never be flooded by it. Everything here is a fact read from an
 * existing store — never a guess, never a model judgement.
 */
data class CompanionStateSnapshot(
    val nowMillis: Long,
    /** Last automation history entry, e.g. "Backup harian — COMPLETED, 2 jam lalu". Empty when nothing ever ran. */
    val automationSummary: String = "",
    /** Last evolution run, e.g. "3/22 tugas, selesai 10:15". Empty when no run ever finished. */
    val evolveLastRun: String = "",
    /** Today's observed evolve usage (calls, tokens, quota hits). */
    val usageToday: DayUsage,
    /** Last failure message, if any (automation FAILED/BLOCKED or an evolve error). */
    val lastError: String? = null,
    /** Workspace context, e.g. "2 project". */
    val workspaceSummary: String = "",
    /** GLOBAL long-term memory block, already truncated by the collector. Null when memory is off or empty. */
    val memorySummary: String? = null,
)

object CompanionDigest {
    /** Hard cap on the digest text; the future think loop reads at most this much. */
    const val MAX_CHARS = 2000

    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun formatTime(millis: Long): String =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault()).format(timeFormat)

    /** Build the digest text from a snapshot. Pure and deterministic. */
    fun build(snapshot: CompanionStateSnapshot): String {
        val usage = snapshot.usageToday
        val quotaHits = usage.models.values.sumOf { it.quotaHits }
        val calls = usage.models.values.sumOf { it.calls }
        val tokens = usage.models.values.sumOf { it.promptTokens + it.completionTokens }
        val lines = listOf(
            "Waktu: ${formatTime(snapshot.nowMillis)}",
            "Automation terakhir: ${snapshot.automationSummary.ifBlank { "belum pernah jalan" }}",
            "Evolusi terakhir: ${snapshot.evolveLastRun.ifBlank { "belum ada run" }}",
            "Pemakaian hari ini: $calls panggilan, $tokens token, $quotaHits quota hit",
            "Error terakhir: ${snapshot.lastError?.take(300)?.ifBlank { "tidak ada" } ?: "tidak ada"}",
            "Workspace: ${snapshot.workspaceSummary.ifBlank { "tidak diketahui" }}",
        )
        return lines.joinToString("\n").take(MAX_CHARS)
    }

    /**
     * The ONE initial reflection, written when the companion first wakes.
     * Deterministic: it quotes what GLOBAL memory actually says (or says
     * plainly that memory is empty). No model is involved, so this is a
     * mechanical summary, not reasoning — step 2's reflector replaces it
     * with real reflection.
     */
    fun initialReflection(memorySummary: String?): String {
        val known = memorySummary?.trim().orEmpty()
        return if (known.isBlank()) {
            "Yang saya ketahui tentangmu sejauh ini: belum ada — memori GLOBAL kosong, saya akan belajar dari percakapan."
        } else {
            "Yang saya ketahui tentangmu sejauh ini: ${known.take(800)}"
        }
    }
}
