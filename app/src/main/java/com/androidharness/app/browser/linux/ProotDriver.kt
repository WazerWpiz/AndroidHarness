package com.androidharness.app.browser.linux

import com.androidharness.app.data.env.LinuxEnvironmentManager
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Result of a one-shot guest command.
 */
data class GuestResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
) {
    val ok: Boolean get() = exitCode == 0
}

/**
 * Builds proot command lines the way proot-distro's `login` does, and runs
 * them through the app's Linux shell.
 *
 * proot uses ptrace() to translate paths, so a Debian rootfs runs without
 * root and without a kernel module. The binary itself comes from the Termux
 * `proot` package (installed at setup time by [LinuxBrowserSetup], never
 * bundled in the APK) and lives in the app's Linux prefix, exactly as it
 * does in Termux — so it runs through the same linker workaround as every
 * other prefix binary.
 *
 * The command-building and symlink-fixup functions are pure and covered by
 * ProotCommandTest; only [runGuest] / [startGuest] touch processes.
 */
object ProotDriver {
    /**
     * Environment the guest Firefox runs with. The sandbox must be off under
     * proot: Firefox's sandbox uses kernel features Android does not give to
     * apps and proot cannot fake, so with it on every tab crashes
     * (termux/proot#139). Consequence, stated wherever the feature is
     * described: this browser is for TESTING ONLY, never for banking or
     * important logins.
     */
    val firefoxEnv: Map<String, String> = mapOf(
        "HOME" to "/root",
        "TERM" to "xterm-256color",
        "LANG" to "C.UTF-8",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "MOZ_DISABLE_CONTENT_SANDBOX" to "1",
        "MOZ_FAKE_NO_SANDBOX" to "1",
        "LIBGL_ALWAYS_SOFTWARE" to "1",
        "MOZ_HEADLESS" to "1",
    )

    /** Env for guest package management (no interactive prompts). */
    val aptEnv: Map<String, String> = mapOf(
        "HOME" to "/root",
        "TERM" to "xterm-256color",
        "LANG" to "C.UTF-8",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "DEBIAN_FRONTEND" to "noninteractive",
    )

    /** Binds every proot login gets: the virtual filesystems plus /dev/pts. */
    fun defaultBinds(): List<Pair<String, String>> = listOf(
        "/dev" to "/dev",
        "/proc" to "/proc",
        "/sys" to "/sys",
        "/dev/pts" to "/dev/pts",
    )

    /**
     * argv for `proot` itself (no shell). `-0` is fake root so dpkg/apt
     * work; `--link2symlink` converts absolute symlinks created inside the
     * guest into relative ones. [extraBinds] are host→guest pairs.
     */
    fun buildProotArgv(
        prootBin: File,
        rootfsDir: File,
        command: List<String>,
        extraBinds: List<Pair<String, String>> = emptyList(),
    ): List<String> {
        val argv = mutableListOf<String>()
        argv += prootBin.absolutePath
        argv += "--link2symlink"
        argv += "-0"
        argv += "-r"
        argv += rootfsDir.absolutePath
        for ((host, guest) in defaultBinds() + extraBinds) {
            argv += "-b"
            argv += "$host:$guest"
        }
        argv += "-w"
        argv += "/root"
        argv += command
        return argv
    }

    /** Single-quote shell escaping for one argv word. */
    fun shellQuote(word: String): String = "'" + word.replace("'", "'\\''") + "'"

    /**
     * Full bash command for [LinuxEnvironmentManager.shellProcessBuilder]:
     * guest env assignments, then `exec` so the spawned process IS proot
     * (destroying it kills proot, not a shell). [command] is the guest argv
     * (e.g. /usr/bin/firefox-esr ...).
     */
    fun buildShellCommand(
        prootBin: File,
        rootfsDir: File,
        command: List<String>,
        env: Map<String, String> = emptyMap(),
        extraBinds: List<Pair<String, String>> = emptyList(),
    ): String {
        val envPrefix = env.entries.joinToString(" ") { (k, v) -> "$k=${shellQuote(v)}" }
        val argv = buildProotArgv(prootBin, rootfsDir, command, extraBinds)
            .joinToString(" ") { shellQuote(it) }
        return (if (envPrefix.isNotEmpty()) "$envPrefix " else "") + "exec $argv"
    }

    /**
     * Rewrites absolute symlinks under [root] to relative ones — the same
     * job proot's --link2symlink does at creation time, applied after a
     * plain-tar extraction. Returns how many links were rewritten.
     * Never follows symlinks while walking.
     */
    fun fixupSymlinks(root: File): Int {
        var fixed = 0
        val rootPath = root.toPath()
        // Collect first, rewrite after: deleting a path while Files.walk is
        // still visiting the tree throws NoSuchFileException on it.
        val absoluteLinks = Files.walk(rootPath).use { stream ->
            stream.filter { Files.isSymbolicLink(it) }
                .filter { Files.readSymbolicLink(it).toString().startsWith("/") }
                .toList()
        }
        for (path in absoluteLinks) {
            val target = Files.readSymbolicLink(path).toString()
            val parent = path.parent ?: continue
            val relative = parent.relativize(rootPath.resolve(target.removePrefix("/")))
            runCatching {
                Files.delete(path)
                Files.createSymbolicLink(path, relative)
                fixed++
            }
        }
        return fixed
    }

    /**
     * Deletes OCI whiteout markers (`.wh.*`) left by a layer extraction and
     * their targets, best-effort. Debian's single base layer has none; this
     * only matters if a multi-layer image is ever used.
     */
    fun removeWhiteouts(root: File): Int {
        var removed = 0
        // Collect first, delete after: deleting a target while Files.walk is
        // still visiting the tree throws NoSuchFileException on it.
        val whiteouts = Files.walk(root.toPath()).use { stream ->
            stream.filter { it.fileName.toString().startsWith(".wh.") }.toList()
        }
        for (whiteout in whiteouts) {
            val target = whiteout.parent.resolve(whiteout.fileName.toString().removePrefix(".wh."))
            runCatching { Files.deleteIfExists(target) }
            runCatching {
                if (Files.deleteIfExists(whiteout)) removed++
            }
        }
        return removed
    }
}

/**
 * Runs guest commands through the app's Linux shell. The shell wrapper is
 * [LinuxEnvironmentManager.shellProcessBuilder]; output is capped so a
 * chatty apt run cannot eat RAM (see the standing memory rule).
 */
class ProotRunner(
    private val linuxEnv: LinuxEnvironmentManager,
    private val prootBin: File,
    private val rootfsDir: File,
) {
    /**
     * Runs one guest command, waits up to [timeoutMs], captures stdout and
     * stderr (each capped at [outputCapChars]). Returns the exit code; on
     * timeout the process is killed and exit code -1 is returned.
     */
    fun runGuest(
        command: List<String>,
        env: Map<String, String> = emptyMap(),
        extraBinds: List<Pair<String, String>> = emptyList(),
        timeoutMs: Long = 120_000,
        outputCapChars: Int = 16_000,
    ): GuestResult {
        val shellCommand = ProotDriver.buildShellCommand(prootBin, rootfsDir, command, env, extraBinds)
        val process = linuxEnv.shellProcessBuilder(shellCommand).start()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val outThread = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(stdout) {
                        if (stdout.length < outputCapChars) {
                            stdout.appendLine(line.take(outputCapChars - stdout.length))
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { line ->
                    synchronized(stderr) {
                        if (stderr.length < outputCapChars) {
                            stderr.appendLine(line.take(outputCapChars - stderr.length))
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            runCatching { process.destroyForcibly() }
            outThread.join(2_000)
            errThread.join(2_000)
            return GuestResult(-1, stdout.toString(), stderr.toString())
        }
        outThread.join(5_000)
        errThread.join(5_000)
        return GuestResult(process.exitValue(), stdout.toString(), stderr.toString())
    }

    /** Starts a long-lived guest process (the Firefox daemon). Caller owns it. */
    fun startGuest(
        command: List<String>,
        env: Map<String, String> = emptyMap(),
        extraBinds: List<Pair<String, String>> = emptyList(),
    ): Process {
        val shellCommand = ProotDriver.buildShellCommand(prootBin, rootfsDir, command, env, extraBinds)
        return linuxEnv.shellProcessBuilder(shellCommand).start()
    }
}

/** Reads the target of a symlink without following it (test helper). */
internal fun Path.readLinkTarget(): String = Files.readSymbolicLink(this).toString()
