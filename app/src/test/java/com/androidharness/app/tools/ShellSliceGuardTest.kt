package com.androidharness.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P17 (REPL-lite guard): slicing detection and the 300-line / 16KB cut. */
class ShellSliceGuardTest {

    @Test
    fun `slicing commands are recognised`() {
        assertTrue(isSliceCommand("grep -n 'foo' big.txt"))
        assertTrue(isSliceCommand("rg --no-heading pattern src/"))
        assertTrue(isSliceCommand("sed -n '1,100p' entries.txt"))
        assertTrue(isSliceCommand("python3 -c \"print(open('a.txt').read())\""))
        assertTrue(isSliceCommand("cat big.txt | grep foo"))
        assertTrue(isSliceCommand("head -n 50 big.txt"))
        assertTrue(isSliceCommand("timeout 5 grep -n foo big.txt"))
        assertFalse(isSliceCommand("./gradlew :app:assembleDebug"))
        assertFalse(isSliceCommand("git status"))
        assertFalse(isSliceCommand("ls -la"))
        assertFalse(isSliceCommand("python3 app.py"))
        assertFalse(isSliceCommand("npm install"))
    }

    @Test
    fun `short output passes through unchanged`() {
        val text = (1..10).joinToString("\n") { "line $it" }
        assertEquals(text, truncateSliceOutput(text))
    }

    @Test
    fun `output cut at 300 lines carries the original line count`() {
        val text = (1..500).joinToString("\n") { "line $it" }
        val cut = truncateSliceOutput(text)
        val lines = cut.lines()
        assertEquals(300, lines.count { it.startsWith("line ") })
        assertEquals(
            "... [TRUNCATED: showing 300 of 500 lines. Refine your grep/sed filter]",
            lines.last(),
        )
    }

    @Test
    fun `output cut by characters reports chars, not lines`() {
        val text = (1..10).joinToString("\n") { "x".repeat(3_000) }
        val cut = truncateSliceOutput(text)
        assertTrue(cut.length <= MAX_SLICE_CHARS + 120)
        assertTrue("[TRUNCATED: showing" in cut)
        assertTrue("chars. Refine your grep/sed filter]" in cut)
    }
}
