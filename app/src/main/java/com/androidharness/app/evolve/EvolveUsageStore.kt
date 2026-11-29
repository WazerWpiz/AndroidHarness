package com.androidharness.app.evolve

import java.io.File
import java.time.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Observed usage for one model on one local day. Tokens and calls count
 * what the provider actually reported for completed evolve calls;
 * quotaHits counts failures that LOOK like a quota failure (see
 * [isQuotaFailureMessage]); fallbackHops counts attempts made on a
 * fallback target — that is, attempts beyond the first target of a call.
 */
@Serializable
data class ModelUsage(
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val calls: Long = 0L,
    val quotaHits: Long = 0L,
    val fallbackHops: Long = 0L,
)

/** One local day (yyyy-MM-dd) of per-model usage, keyed "providerId/model". */
@Serializable
data class DayUsage(
    val date: String,
    val models: Map<String, ModelUsage> = emptyMap(),
)

/** All recorded days, keyed by local date. */
@Serializable
data class EvolveUsage(
    val days: Map<String, DayUsage> = emptyMap(),
)

/**
 * The evolve usage / quota meter (P13): a persistent store of OBSERVED
 * usage, under the evolve directory next to the store and the archive
 * (`usage.json`, atomic writes through [EvolveIo]).
 *
 * Honest limits, stated here and in the UI, not buried:
 * - The provider's real quota ceiling is unknown and undisclosed (the
 *   Harness free quota is hourly, with no published number), so this
 *   store records observed usage and observed quota failures ONLY. It
 *   never produces a "remaining quota" number or a percent-of-quota.
 *   A model that hit quota today is shown as a warning line, not a
 *   fake countdown.
 * - Quota-hit classification is a DISPLAY heuristic only
 *   ([isQuotaFailureMessage]): it is never used for any gate,
 *   promotion, screening or run decision.
 * - Usage data is ephemeral daily stats, NOT genome state: it is NOT
 *   part of [GenomeBackup] export/import, and losing it loses nothing
 *   about any genome.
 *
 * Days older than [MAX_DAYS] are pruned on every write, so the file
 * stays bounded. A missing or corrupt file reads as empty — a bad
 * usage file must never block the harness or the Settings screen.
 */
class EvolveUsageStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** The whole snapshot; empty when the file is missing or corrupt. */
    @Synchronized
    fun snapshot(): EvolveUsage = runCatching {
        EvolveIo.read(file)?.let { json.decodeFromString(EvolveUsage.serializer(), it) }
    }.getOrNull() ?: EvolveUsage()

    /** Today's usage, or an empty day when nothing was recorded yet. */
    @Synchronized
    fun today(): DayUsage = snapshot().days[todayKey()] ?: DayUsage(todayKey())

    /** One completed call, with the provider-reported token counts. */
    @Synchronized
    fun recordCall(providerId: String, model: String, promptTokens: Long, completionTokens: Long) {
        updateForModel(providerId, model) { usage ->
            usage.copy(
                promptTokens = usage.promptTokens + promptTokens,
                completionTokens = usage.completionTokens + completionTokens,
                calls = usage.calls + 1,
            )
        }
    }

    /** One failure that looked like a quota failure, for this model. */
    @Synchronized
    fun recordQuotaHit(providerId: String, model: String) {
        updateForModel(providerId, model) { usage -> usage.copy(quotaHits = usage.quotaHits + 1) }
    }

    /** One attempt made on a fallback target (an attempt beyond the first). */
    @Synchronized
    fun recordHop(providerId: String, model: String) {
        updateForModel(providerId, model) { usage -> usage.copy(fallbackHops = usage.fallbackHops + 1) }
    }

    private fun updateForModel(providerId: String, model: String, transform: (ModelUsage) -> ModelUsage) {
        val key = "$providerId/$model"
        val current = snapshot()
        val dayKey = todayKey()
        val day = current.days[dayKey] ?: DayUsage(dayKey)
        val updated = day.copy(models = day.models + (key to transform(day.models[key] ?: ModelUsage())))
        val days = (current.days + (dayKey to updated)).toMutableMap()
        prune(days)
        EvolveIo.write(file, json.encodeToString(EvolveUsage.serializer(), EvolveUsage(days)))
    }

    private fun prune(days: MutableMap<String, DayUsage>) {
        val cutoff = LocalDate.now().minusDays(MAX_DAYS.toLong())
        days.keys.removeAll { key ->
            runCatching { LocalDate.parse(key) }.getOrNull()?.isBefore(cutoff) ?: true
        }
    }

    companion object {
        /** Days of history kept; older days are pruned on write. */
        const val MAX_DAYS = 30

        fun at(root: File): EvolveUsageStore = EvolveUsageStore(File(root, "usage.json"))
    }
}

private fun todayKey(): String = LocalDate.now().toString()

/**
 * Display heuristic (P13): does this failure message look like a quota
 * failure? Mirrors the quota patterns
 * [com.androidharness.app.llm.FallbackProvider] uses — 429, "quota
 * exceeded|exhausted", insufficient_quota, usage-limit and credit-balance
 * wordings — plus the "quota limit has been exhausted" phrasing the
 * Harness free tier actually returns, which the upstream pattern alone
 * does not catch. Case-insensitive. A match only ever feeds the usage
 * meter's quota-hit count; it never changes what the run does.
 */
private val QUOTA_MESSAGE_PATTERN = Regex(
    "insufficient[_ ]quota|quota.{0,30}(?:exceeded|exhausted|limit)|" +
        "usage limit (?:reached|exceeded)|credit balance.{0,20}(?:low|exhausted)|" +
        "insufficient (?:credits|balance)|\\b429\\b",
    RegexOption.IGNORE_CASE,
)

internal fun isQuotaFailureMessage(message: String): Boolean =
    QUOTA_MESSAGE_PATTERN.containsMatchIn(message)
