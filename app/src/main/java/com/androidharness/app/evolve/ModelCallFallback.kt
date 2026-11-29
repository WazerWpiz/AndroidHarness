package com.androidharness.app.evolve

import kotlinx.coroutines.CancellationException

/**
 * The hop loop for evolve model calls (P13).
 *
 * The app already has auto-fallback for the normal agent path
 * ([com.androidharness.app.llm.FallbackProvider]), but the evolve path
 * never used it: [AppModelCaller] called one fixed model per role and a
 * quota failure ended the run. This helper is the evolve side of the
 * same idea, kept small and unit-testable: it takes an ordered target
 * list and an attempt function, and returns the first success.
 *
 * Rules, all of them load-bearing:
 * - Targets are tried in order. The first non-blank success wins, and
 *   its [ModelCallResult.model] pin names the model that ACTUALLY
 *   answered, so reports stay honest about which model did the work.
 * - A [ModelCallFailed] from one target moves to the next. A blank
 *   result is treated the same way — a model that answers empty has
 *   not answered at all — whether the attempt throws or returns blank.
 * - [CancellationException] is rethrown immediately and NEVER hops to
 *   another target: stopping a run must stop it, not spend more quota.
 * - When every target fails, the LAST failure is thrown, so the caller
 *   reports the most recent reason, not the first.
 * - [onHop] runs with each fallback target before it is attempted, so
 *   the caller can record the hop (usage meter) without the helper
 *   knowing about storage. It is never called for the first target.
 *
 * The helper knows nothing about providers, keys or the network: the
 * attempt function owns all of that, which is what makes this testable
 * without an AppContainer.
 */
suspend fun <T> callWithFallbacks(
    targets: List<T>,
    attempt: suspend (T) -> ModelCallResult,
    onHop: (T) -> Unit = {},
): ModelCallResult {
    require(targets.isNotEmpty()) { "At least one model target is required." }
    var lastFailure: ModelCallFailed? = null
    for ((index, target) in targets.withIndex()) {
        if (index > 0) onHop(target)
        val result = try {
            attempt(target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelCallFailed) {
            lastFailure = e
            null
        }
        if (result != null) {
            if (result.text.isNotBlank()) return result
            lastFailure = ModelCallFailed("Model returned an empty response.")
        }
    }
    throw lastFailure ?: ModelCallFailed("All model call targets failed.")
}
