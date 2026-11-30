package com.androidharness.app.devicecontrol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Scripted shell for the runner tests: dumps come from a queue, actions from one canned result. */
internal class FakeDeviceShell(
    var dumpResults: ArrayDeque<DeviceShellResult> = ArrayDeque(),
    var actionResult: DeviceShellResult = DeviceShellResult(0, "", "", false),
) : DeviceShell {
    val commands = mutableListOf<String>()
    private var lastDump: DeviceShellResult = DeviceShellResult(0, UiTreeParserTest.DUMP_A, "", false)

    override suspend fun run(command: String, timeoutMs: Int, sessionId: String?): DeviceShellResult {
        commands += command
        return if (command.startsWith("uiautomator dump")) {
            if (dumpResults.isNotEmpty()) dumpResults.removeFirst().also { lastDump = it } else lastDump
        } else {
            actionResult
        }
    }
}

internal fun dumpOk(xml: String) = DeviceShellResult(0, "UI hierchary dumped to: /data/local/tmp/harness_uiautomator.xml\n$xml", "", false)
internal fun shellFail() = DeviceShellResult(1, "", "uiautomator: command failed", false)
internal fun privilegedDown() = DeviceShellResult(-1, "", "Selected access is unavailable.", false)

/**
 * P16 — [DeviceControlRunner]: dump → find → act → verify, with
 * structured errors (ELEMENT_NOT_FOUND / AMBIGUOUS / NO_CHANGE /
 * TIMEOUT / PRIVILEGED_UNAVAILABLE), an allow-list of three command
 * templates, and a 30-step cap per chat.
 */
class DeviceControlRunnerTest {

    private fun runner(
        shell: DeviceShell,
        enabled: Boolean = true,
    ): DeviceControlRunner = DeviceControlRunner(shell, isEnabled = { enabled }, sleeper = {})

    @Test
    fun `dump command is a fixed template`() {
        val r = runner(FakeDeviceShell())
        assertEquals(
            "uiautomator dump /data/local/tmp/harness_uiautomator.xml && cat /data/local/tmp/harness_uiautomator.xml; rc=\$?; rm -f /data/local/tmp/harness_uiautomator.xml; exit \$rc",
            r.dumpCommand(),
        )
    }

    @Test
    fun `dump returns the compact clickable tree`() = runBlocking {
        val out = runner(FakeDeviceShell()).dump("s1")
        assertTrue(out is DeviceControlOutcome.Ok)
        assertTrue((out as DeviceControlOutcome.Ok).text.contains("1. Settings | id=title"))
    }

    @Test
    fun `dump failure is DUMP_FAILED and privileged refusal is PRIVILEGED_UNAVAILABLE`() = runBlocking {
        val failed = runner(FakeDeviceShell(dumpResults = ArrayDeque(listOf(shellFail())))).dump("s1")
        assertTrue(failed is DeviceControlOutcome.Failed)
        assertEquals(DeviceControlError.DUMP_FAILED, (failed as DeviceControlOutcome.Failed).error)
        val down = runner(FakeDeviceShell(dumpResults = ArrayDeque(listOf(privilegedDown())))).dump("s1")
        assertEquals(DeviceControlError.PRIVILEGED_UNAVAILABLE, (down as DeviceControlOutcome.Failed).error)
    }

    @Test
    fun `tap by text computes the centre from bounds and runs input tap`() = runBlocking {
        val shell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_B))))
        val out = runner(shell).tap("s1", text = "Settings", resourceId = null, expectText = null, expectGone = null)
        assertTrue(out is DeviceControlOutcome.Ok)
        assertTrue(shell.commands.any { it == "input tap 200 220" })
        assertTrue((out as DeviceControlOutcome.Ok).text.contains("Tapped 'Settings' at (200, 220)"))
    }

    @Test
    fun `tap by id tail resolves the same node`() = runBlocking {
        val shell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_B))))
        val out = runner(shell).tap("s1", text = null, resourceId = "title", expectText = null, expectGone = null)
        assertTrue(out is DeviceControlOutcome.Ok)
        assertTrue(shell.commands.any { it == "input tap 200 220" })
    }

    @Test
    fun `tap with both text and id is INVALID_ARGS`() = runBlocking {
        val out = runner(FakeDeviceShell()).tap("s1", text = "Settings", resourceId = "title", expectText = null, expectGone = null)
        assertEquals(DeviceControlError.INVALID_ARGS, (out as DeviceControlOutcome.Failed).error)
    }

    @Test
    fun `tap on a missing element is ELEMENT_NOT_FOUND with the screen attached`() = runBlocking {
        val out = runner(FakeDeviceShell()).tap("s1", text = "Nope", resourceId = null, expectText = null, expectGone = null)
        val failed = out as DeviceControlOutcome.Failed
        assertEquals(DeviceControlError.ELEMENT_NOT_FOUND, failed.error)
        assertTrue(failed.screen.contains("Settings"))
    }

    @Test
    fun `tap on a duplicated label is AMBIGUOUS`() = runBlocking {
        val dup = UiTreeParserTest.DUMP_A.replace("Back", "Settings").replace("com.example:id/icon", "com.example:id/other")
        val shell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(dup))))
        val out = runner(shell).tap("s1", text = "Settings", resourceId = null, expectText = null, expectGone = null)
        assertEquals(DeviceControlError.AMBIGUOUS, (out as DeviceControlOutcome.Failed).error)
        assertTrue(shell.commands.none { it.startsWith("input tap") })
    }

    @Test
    fun `tap that leaves the screen identical is NO_CHANGE`() = runBlocking {
        val shell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_A))))
        val out = runner(shell).tap("s1", text = "Settings", resourceId = null, expectText = null, expectGone = null)
        assertEquals(DeviceControlError.NO_CHANGE, (out as DeviceControlOutcome.Failed).error)
    }

    @Test
    fun `tap with expect_text honours the expectation`() = runBlocking {
        val okShell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_B))))
        val ok = runner(okShell).tap("s1", text = "Settings", resourceId = null, expectText = "Home", expectGone = null)
        assertTrue(ok is DeviceControlOutcome.Ok)
        val badShell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_B))))
        val bad = runner(badShell).tap("s1", text = "Settings", resourceId = null, expectText = "Missing", expectGone = null)
        assertEquals(DeviceControlError.NO_CHANGE, (bad as DeviceControlOutcome.Failed).error)
    }

    @Test
    fun `tap with expect_gone fails while the text lingers`() = runBlocking {
        val shell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_A))))
        val out = runner(shell).tap("s1", text = "Settings", resourceId = null, expectText = null, expectGone = "Settings")
        assertEquals(DeviceControlError.NO_CHANGE, (out as DeviceControlOutcome.Failed).error)
    }

    @Test
    fun `input text is shell-quoted with spaces as percent-s`() = runBlocking {
        val r = runner(FakeDeviceShell())
        assertEquals("input text 'hello%sworld'", r.typeCommand("hello world"))
        assertEquals("input text 'it'\\''s'", r.typeCommand("it's"))
        assertEquals("input text 'a%sb'", r.typeCommand("a\nb"))
        assertEquals("input tap 10 20", r.tapCommand(10, 20))
    }

    @Test
    fun `type verifies the typed text appears`() = runBlocking {
        val typed = UiTreeParserTest.DUMP_B.replace("Home", "hello world")
        val shell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(typed))))
        val out = runner(shell).type("s1", "hello world", expectText = null)
        assertTrue(out is DeviceControlOutcome.Ok)
        assertTrue(shell.commands.any { it == "input text 'hello%sworld'" })
        val badShell = FakeDeviceShell(dumpResults = ArrayDeque(listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_A))))
        val bad = runner(badShell).type("s1", "hello world", expectText = null)
        assertEquals(DeviceControlError.NO_CHANGE, (bad as DeviceControlOutcome.Failed).error)
    }

    @Test
    fun `wait finds the element when it appears and times out otherwise`() = runBlocking {
        val shell = FakeDeviceShell(dumpResults = ArrayDeque(
            listOf(dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_A), dumpOk(UiTreeParserTest.DUMP_B))))
        val found = runner(shell).waitFor("s1", text = "Home", resourceId = null, timeoutSeconds = 5)
        assertTrue(found is DeviceControlOutcome.Ok)
        val missing = runner(FakeDeviceShell()).waitFor("s1", text = "Never", resourceId = null, timeoutSeconds = 1)
        val failed = missing as DeviceControlOutcome.Failed
        assertEquals(DeviceControlError.TIMEOUT, failed.error)
        assertTrue(failed.screen.contains("Settings"))
    }

    @Test
    fun `thirty mutating steps pass and the thirty-first is capped`() = runBlocking {
        val shell = FakeDeviceShell()
        // Alternate the dumps so every tap sees a changed screen.
        shell.dumpResults = ArrayDeque((1..70).map { i ->
            dumpOk(if (i % 2 == 1) UiTreeParserTest.DUMP_A else UiTreeParserTest.DUMP_B)
        })
        val r = runner(shell)
        repeat(30) { i ->
            // Every tap's before-dump is A (odd queue positions), so the target is always "Settings".
            val out = r.tap("s1", text = "Settings", resourceId = null, expectText = null, expectGone = null)
            assertTrue("step ${i + 1} should pass, got $out", out is DeviceControlOutcome.Ok)
        }
        assertEquals(30, r.stepsUsed("s1"))
        val capped = r.tap("s1", text = "Settings", resourceId = null, expectText = null, expectGone = null)
        assertEquals(DeviceControlError.STEP_CAP_REACHED, (capped as DeviceControlOutcome.Failed).error)
        // Reads and waits do not consume steps.
        assertEquals(30, r.stepsUsed("s1"))
    }

    @Test
    fun `disabled runner refuses every action`() = runBlocking {
        val r = runner(FakeDeviceShell(), enabled = false)
        assertEquals(DeviceControlError.DISABLED, (r.dump("s1") as DeviceControlOutcome.Failed).error)
        assertEquals(DeviceControlError.DISABLED, (r.tap("s1", "Settings", null, null, null) as DeviceControlOutcome.Failed).error)
        assertEquals(DeviceControlError.DISABLED, (r.type("s1", "x", null) as DeviceControlOutcome.Failed).error)
        assertEquals(DeviceControlError.DISABLED, (r.waitFor("s1", "x", null, 1) as DeviceControlOutcome.Failed).error)
    }
}
