package com.androidharness.app.evolve

import com.androidharness.app.data.ChatModelChoice
import kotlinx.serialization.Serializable

/**
 * The caps and the budget the trusted core enforces. The feature ships off, and these
 * numbers are clamped here rather than trusted from a genome or a stored value.
 */
@Serializable
data class EvolveSettings(
    val enabled: Boolean = false,
    val maxGenerations: Int = 3,
    val maxCandidates: Int = 4,
    val maxWallMinutes: Int = 30,
    val tokenBudget: Long = 250_000L,
    val stagnationsBeforeStop: Int = 2,
    /** Success must improve by at least this much, across seeds, before a candidate can be promoted. */
    val minSuccessDelta: Double = 0.05,
    /** Tokens per success may not grow by more than this fraction. */
    val maxTokenRegression: Double = 0.15,
    /** Provider + model per role, exactly as the user picked them in Settings. Null means unconfigured. */
    val workerModel: ChatModelChoice? = null,
    val proposerModel: ChatModelChoice? = null,
    val criticModel: ChatModelChoice? = null,
    /**
     * Fallback targets per role (P13): models to try, in order, when the
     * role's primary fails with a quota or transient error (or answers
     * blank). The app-wide fallback policy is NOT reused here — it is
     * per-chat, while evolve needs per-role lists. Empty means no
     * fallback: the role behaves exactly as before.
     */
    val workerFallbacks: List<ChatModelChoice> = emptyList(),
    val proposerFallbacks: List<ChatModelChoice> = emptyList(),
    val criticFallbacks: List<ChatModelChoice> = emptyList(),
    /**
     * Lessons from the user's corrections (P15): when on, the
     * proposer reads the newest lessons when it writes a candidate.
     * When off, signals are still recorded and lessons are still
     * listed, but the proposer never reads them.
     */
    val lessonsEnabled: Boolean = true,
    /**
     * P17: deepest nested worker call allowed (the root worker is
     * depth 0, its sub-call is depth 1). 0 disables sub-calls
     * entirely. Hard-capped at 2: a deeper chain compounds a bad
     * decomposition (the RLM paper's Qwen result) instead of fixing it.
     */
    val maxRecursiveDepth: Int = 2,
    /**
     * P17: most sub-call blocks executed for one task, across all
     * depths. Each sub-call is a full model call, so the cap is also
     * a token guard: a bad decomposition cannot burn the budget.
     */
    val maxSubcallsPerTask: Int = 4,
) {
    fun choiceFor(role: EvolveRole): ChatModelChoice? = when (role) {
        EvolveRole.WORKER -> workerModel
        EvolveRole.PROPOSER -> proposerModel
        EvolveRole.CRITIC -> criticModel
    }

    /** The fallback targets for a role, in the order they are tried. */
    fun fallbacksFor(role: EvolveRole): List<ChatModelChoice> = when (role) {
        EvolveRole.WORKER -> workerFallbacks
        EvolveRole.PROPOSER -> proposerFallbacks
        EvolveRole.CRITIC -> criticFallbacks
    }
    /** Evaluation stays serial: this runs on a phone and the battery is the constraint. */
    val evalConcurrency: Int get() = 1

    fun normalized(): EvolveSettings = copy(
        maxGenerations = maxGenerations.coerceIn(1, 10),
        maxCandidates = maxCandidates.coerceIn(1, 8),
        maxWallMinutes = maxWallMinutes.coerceIn(5, 120),
        tokenBudget = tokenBudget.coerceIn(10_000L, 5_000_000L),
        stagnationsBeforeStop = stagnationsBeforeStop.coerceIn(1, 5),
        minSuccessDelta = minSuccessDelta.coerceIn(0.0, 1.0),
        maxTokenRegression = maxTokenRegression.coerceIn(0.0, 1.0),
        workerFallbacks = normalizeFallbacks(workerModel, workerFallbacks),
        proposerFallbacks = normalizeFallbacks(proposerModel, proposerFallbacks),
        criticFallbacks = normalizeFallbacks(criticModel, criticFallbacks),
        maxRecursiveDepth = maxRecursiveDepth.coerceIn(0, 2),
        maxSubcallsPerTask = maxSubcallsPerTask.coerceIn(0, 8),
    )

    companion object {
        val DEFAULT = EvolveSettings()

        /** Mirrors FallbackPolicy.MAX_TARGETS: at most 4 fallback targets per role. */
        const val MAX_FALLBACK_TARGETS = 4

        /**
         * A fallback list is usable only when it holds real, distinct
         * targets that are not the role's primary, capped at
         * [MAX_FALLBACK_TARGETS]. Blanks, duplicates and the primary
         * itself are dropped, never an error — the list is advisory.
         */
        fun normalizeFallbacks(
            primary: ChatModelChoice?,
            fallbacks: List<ChatModelChoice>,
        ): List<ChatModelChoice> = fallbacks
            .filter { it.providerId.isNotBlank() && it.model.isNotBlank() }
            .distinct()
            .filter { it != primary }
            .take(MAX_FALLBACK_TARGETS)
    }
}
