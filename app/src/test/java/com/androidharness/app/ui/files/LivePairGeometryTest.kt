package com.androidharness.app.ui.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePairGeometryTest {

    @Test fun `lineRange finds each line without its newline`() {
        val text = "one\ntwo\nthree"
        assertEquals(0 until 3, lineRange(text, 1))
        assertEquals(4 until 7, lineRange(text, 2))
        assertEquals(8 until 13, lineRange(text, 3))
        assertNull(lineRange(text, 4))
        assertNull(lineRange(text, 0))
    }

    @Test fun `lineRange follows POSIX lines, no phantom line after a trailing newline`() {
        assertEquals(0 until 3, lineRange("one\n", 1))
        assertNull(lineRange("one\n", 2))
        assertNull(lineRange("", 1))
        assertEquals(4 until 4, lineRange("one\n\nthree", 2))
        assertEquals(5 until 10, lineRange("one\n\nthree", 3))
    }

    @Test fun `lineRange handles CRLF and CR line endings`() {
        assertEquals(0 until 3, lineRange("one\r\ntwo\r\n", 1))
        assertEquals(5 until 8, lineRange("one\r\ntwo\r\n", 2))
        assertEquals(0 until 3, lineRange("one\rtwo\r", 1))
        assertEquals(4 until 7, lineRange("one\rtwo\r", 2))
    }

    @Test fun `caret math maps lines and columns to view pixels`() {
        assertEquals(0, caretYOffset(0, 40, 0))
        assertEquals(80, caretYOffset(2, 40, 0))
        assertEquals(40, caretYOffset(3, 40, 80))
        assertEquals(-60, caretYOffset(1, 40, 100))
        assertEquals(50f, caretXOffset(0, 10f, 50, 0))
        assertEquals(55f, caretXOffset(2, 10f, 50, 15))
        assertEquals(-5f, caretXOffset(1, 10f, 50, 65))
    }

    @Test fun `draft paths match the open file by suffix`() {
        assertTrue(matchesOpenFile("src/Main.kt", "src/Main.kt"))
        assertTrue(matchesOpenFile("./src/Main.kt", "src/Main.kt"))
        assertTrue(matchesOpenFile("chat-ws/abc/src/Main.kt", "src/Main.kt"))
        assertTrue(matchesOpenFile("/data/app/src/Main.kt", "src/Main.kt"))
        assertFalse(matchesOpenFile("src/Other.kt", "src/Main.kt"))
        assertFalse(matchesOpenFile("src/Main.kt.bak", "src/Main.kt"))
        assertFalse(matchesOpenFile("Main.kt", "src/Main.kt"))
    }
}
