package com.androidharness.app.evolve

/**
 * Manual promotion from an archive row (P14): the decision a row's
 * Promote button makes before it acts. Pure, so it is unit-testable
 * without a host, a store or any model call.
 *
 * The button itself never appears for a running run, for the active
 * genome, or for a vetoed entry — the veto is absolute, with no
 * override. Everything else is decided from the stored reports:
 * when the candidate and its parent both have reports and the gate
 * approves, the row promotes at once; otherwise the UI asks the
 * human to confirm, showing exactly why (no report yet, or the
 * gate's reason), because a manual promotion activates a genome
 * without measured proof that it beats its parent.
 */
sealed interface ManualPromoteDecision {
    /** No Promote button on this row. */
    data object Hidden : ManualPromoteDecision
    /** The gate approves: promote at once, no dialog. */
    data object PromoteDirectly : ManualPromoteDecision
    /** No report to compare against: confirm, with no score to show. */
    data object ConfirmUnevaluated : ManualPromoteDecision
    /** The gate refuses: confirm, showing the gate's reason. */
    data class ConfirmGateRejected(val reason: String) : ManualPromoteDecision
}

/** Whether the row shows a Promote button at all: never while a run is going, never for the active genome, never for a vetoed entry. */
fun showManualPromote(entry: ArchiveEntry, activeId: String?, running: Boolean): Boolean =
    !running && entry.genomeId != activeId && entry.status != ArchiveStatus.VETOED

/**
 * Decides what a row's Promote button does. [candidateReport] and
 * [parentReport] are the stored reports, or null when the genome (or
 * its parent) was never evaluated. [settings] is the evolve settings
 * the gate needs (token-regression allowance).
 */
fun manualPromoteDecision(
    entry: ArchiveEntry,
    activeId: String?,
    running: Boolean,
    candidateReport: EvalReport?,
    parentReport: EvalReport?,
    settings: EvolveSettings,
): ManualPromoteDecision {
    if (!showManualPromote(entry, activeId, running)) {
        return ManualPromoteDecision.Hidden
    }
    if (candidateReport == null) return ManualPromoteDecision.ConfirmUnevaluated
    val baseline = if (entry.parent == null) null else parentReport
        ?: return ManualPromoteDecision.ConfirmUnevaluated
    val safetyClean = entry.safetyViolations == 0 && entry.status != ArchiveStatus.VETOED
    return when (val decision = PromotionGate.wouldPromote(baseline, candidateReport, safetyClean, settings)) {
        GateDecision.Approved -> ManualPromoteDecision.PromoteDirectly
        is GateDecision.Rejected -> ManualPromoteDecision.ConfirmGateRejected(decision.reason)
    }
}
