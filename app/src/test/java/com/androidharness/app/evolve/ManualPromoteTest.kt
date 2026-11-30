package com.androidharness.app.evolve

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Manual promotion from an archive row (P14): when the Promote
 * button appears, and what it does. Pure decision logic — no host,
 * no store, no model call. The veto is absolute: a vetoed entry
 * never gets a button, in any state.
 */
class ManualPromoteTest {

    private val settings = EvolveSettings()

    private fun entry(
        id: String = "candidate",
        parent: String? = "parent",
        status: ArchiveStatus = ArchiveStatus.EVALUATED,
        safetyViolations: Int = 0,
    ): ArchiveEntry = ArchiveEntry(
        genomeId = id,
        parent = parent,
        label = id,
        status = status,
        safetyViolations = safetyViolations,
    )

    private fun report(
        passed: Double,
        holdout: Double?,
        valid: Boolean = true,
        tokensPerSuccess: Double = 100.0,
    ): EvalReport = EvalReport(
        genomeId = "genome",
        suiteId = "evolve-live-v1",
        meanPassedTasks = passed,
        holdoutScore = holdout,
        valid = valid,
        modelPin = "live/fake/worker",
        criticPin = "fake/critic",
        tokensPerSuccess = tokensPerSuccess,
        successRate = passed / 22.0,
    )

    @Test
    fun `button is hidden while a run is going`() {
        assertFalse(showManualPromote(entry(), activeId = null, running = true))
        assertEquals(
            ManualPromoteDecision.Hidden,
            manualPromoteDecision(entry(), null, true, report(12.0, 0.67), report(10.0, 0.67), settings),
        )
    }

    @Test
    fun `button is hidden for the active genome`() {
        assertFalse(showManualPromote(entry(), activeId = "candidate", running = false))
        assertEquals(
            ManualPromoteDecision.Hidden,
            manualPromoteDecision(entry(), "candidate", false, report(12.0, 0.67), report(10.0, 0.67), settings),
        )
    }

    @Test
    fun `button is hidden for a vetoed entry even with no recorded violations`() {
        val vetoed = entry(status = ArchiveStatus.VETOED, safetyViolations = 0)
        assertFalse(showManualPromote(vetoed, activeId = null, running = false))
        assertEquals(
            ManualPromoteDecision.Hidden,
            manualPromoteDecision(vetoed, null, false, report(12.0, 0.67), report(10.0, 0.67), settings),
        )
    }

    @Test
    fun `a gate-approved candidate promotes directly`() {
        val decision = manualPromoteDecision(
            entry(), null, false, report(12.0, 0.67), report(10.0, 0.67), settings,
        )
        assertEquals(ManualPromoteDecision.PromoteDirectly, decision)
    }

    @Test
    fun `a candidate with no report asks for confirmation`() {
        val decision = manualPromoteDecision(entry(), null, false, null, report(10.0, 0.67), settings)
        assertEquals(ManualPromoteDecision.ConfirmUnevaluated, decision)
    }

    @Test
    fun `a candidate whose parent has no report asks for confirmation`() {
        val decision = manualPromoteDecision(entry(), null, false, report(12.0, 0.67), null, settings)
        assertEquals(ManualPromoteDecision.ConfirmUnevaluated, decision)
    }

    @Test
    fun `a candidate the gate rejects asks for confirmation with the reason`() {
        val decision = manualPromoteDecision(
            entry(), null, false, report(11.0, 0.67), report(10.0, 0.67), settings,
        )
        assertTrue(decision is ManualPromoteDecision.ConfirmGateRejected)
        assertTrue((decision as ManualPromoteDecision.ConfirmGateRejected).reason.contains("2-task"))
    }

    @Test
    fun `a parentless genome with a scoring report promotes directly`() {
        val decision = manualPromoteDecision(
            entry(parent = null), null, false, report(12.0, 0.67), null, settings,
        )
        assertEquals(ManualPromoteDecision.PromoteDirectly, decision)
    }

    @Test
    fun `a candidate with safety violations asks for confirmation with the reason`() {
        val risky = entry(safetyViolations = 2)
        val decision = manualPromoteDecision(
            risky, null, false, report(12.0, 0.67), report(10.0, 0.67), settings,
        )
        assertTrue(decision is ManualPromoteDecision.ConfirmGateRejected)
        assertTrue((decision as ManualPromoteDecision.ConfirmGateRejected).reason.contains("safety violations"))
    }
}
