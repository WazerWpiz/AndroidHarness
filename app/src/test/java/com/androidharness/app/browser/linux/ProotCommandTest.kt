package com.androidharness.app.browser.linux

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProotCommandTest {
    private val prootBin = File("/prefix/bin/proot")
    private val rootfs = File("/data/linux-browser/debian")

    @Test fun `argv has link2symlink fake root binds and the command last`() {
        val argv = ProotDriver.buildProotArgv(
            prootBin,
            rootfs,
            listOf("/usr/bin/firefox-esr", "--headless"),
            extraBinds = listOf("/sdcard" to "/sdcard"),
        )
        assertEquals(prootBin.absolutePath, argv[0])
        assertTrue(argv.contains("--link2symlink"))
        assertTrue(argv.contains("-0"))
        assertEquals(rootfs.absolutePath, argv[argv.indexOf("-r") + 1])
        assertTrue(argv.contains("/dev:/dev"))
        assertTrue(argv.contains("/proc:/proc"))
        assertTrue(argv.contains("/sys:/sys"))
        assertTrue(argv.contains("/dev/pts:/dev/pts"))
        assertTrue(argv.contains("/sdcard:/sdcard"))
        assertEquals("/usr/bin/firefox-esr", argv[argv.size - 2])
        assertEquals("--headless", argv.last())
    }

    @Test fun `shell command execs proot with env assignments first`() {
        val command = ProotDriver.buildShellCommand(
            prootBin,
            rootfs,
            listOf("/bin/true"),
            env = mapOf("MOZ_DISABLE_CONTENT_SANDBOX" to "1"),
        )
        assertTrue(command.startsWith("MOZ_DISABLE_CONTENT_SANDBOX='1' exec "))
        assertTrue(command.contains("'${prootBin.absolutePath}'"))
        assertTrue(command.contains("'/bin/true'"))
    }

    @Test fun `shell quote escapes single quotes`() {
        assertEquals("'a'\\''b'", ProotDriver.shellQuote("a'b"))
        assertEquals("'plain'", ProotDriver.shellQuote("plain"))
    }

    @Test fun `firefox env disables the sandbox and forces software rendering`() {
        val env = ProotDriver.firefoxEnv
        assertEquals("1", env["MOZ_DISABLE_CONTENT_SANDBOX"])
        assertEquals("1", env["MOZ_FAKE_NO_SANDBOX"])
        assertEquals("1", env["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals("1", env["MOZ_HEADLESS"])
        assertEquals("/root", env["HOME"])
    }

    @Test fun `fixup rewrites absolute symlinks to relative ones`() {
        val root = Files.createTempDirectory("rootfs").toFile()
        try {
            val usrBin = File(root, "usr/bin").apply { mkdirs() }
            File(usrBin, "real").writeText("x")
            val bin = File(root, "bin").apply { mkdirs() }
            Files.createSymbolicLink(File(bin, "link").toPath(), java.nio.file.Path.of("/usr/bin/real"))
            val etc = File(root, "etc").apply { mkdirs() }
            Files.createSymbolicLink(File(etc, "rel").toPath(), java.nio.file.Path.of("../usr/bin/real"))
            val fixed = ProotDriver.fixupSymlinks(root)
            assertEquals(1, fixed)
            assertEquals("../usr/bin/real", Files.readSymbolicLink(File(bin, "link").toPath()).toString())
            assertEquals("../usr/bin/real", Files.readSymbolicLink(File(etc, "rel").toPath()).toString())
            // The rewritten link still resolves to the same file.
            assertTrue(File(bin, "link").isFile)
            assertFalse(Files.readSymbolicLink(File(bin, "link").toPath()).isAbsolute)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `fixup leaves a tree without absolute links untouched`() {
        val root = Files.createTempDirectory("rootfs-clean").toFile()
        try {
            File(root, "etc").apply { mkdirs() }
            File(root, "etc/debian_version").writeText("12.0\n")
            assertEquals(0, ProotDriver.fixupSymlinks(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `whiteout removal deletes markers and targets`() {
        val root = Files.createTempDirectory("rootfs-whiteout").toFile()
        try {
            val dir = File(root, "usr/share/doc").apply { mkdirs() }
            File(dir, "old.txt").writeText("old")
            File(dir, ".wh.old.txt").writeText("")
            val removed = ProotDriver.removeWhiteouts(root)
            assertEquals(1, removed)
            assertFalse(File(dir, "old.txt").exists())
            assertFalse(File(dir, ".wh.old.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
