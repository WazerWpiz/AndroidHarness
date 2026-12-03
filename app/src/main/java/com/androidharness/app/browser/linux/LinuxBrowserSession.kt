package com.androidharness.app.browser.linux

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Lifecycle of one headless Firefox inside the Debian rootfs: start the
 * proot guest process, wait until its Marionette server answers on
 * 127.0.0.1:2828, open a session — and stop it again.
 *
 * The browser is deliberately headless: no X server, no display. The agent
 * drives it through [MarionetteClient]; what the user sees is screenshots
 * (see LinuxBrowserScreenshotTool). Firefox runs with its content sandbox
 * off (see [ProotDriver.firefoxEnv]) because the sandbox cannot work under
 * proot — this is a TEST browser, never a daily driver.
 *
 * proot does not create a network namespace (only ptrace path translation),
 * so the guest's 127.0.0.1 IS the host's 127.0.0.1 and the app connects
 * straight to the Marionette port.
 */
class LinuxBrowserSession(
    private val setup: LinuxBrowserSetup,
) {
    private var process: Process? = null
    private var client: MarionetteClient? = null
    private val lock = Any()

    val isRunning: Boolean get() = synchronized(lock) { process?.isAlive == true }

    /**
     * Starts Firefox (if not already running) and returns a connected,
     * session-opened [MarionetteClient]. Throws IOException when setup is
     * incomplete or the Marionette server never answers.
     */
    suspend fun ensureRunning(): MarionetteClient = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val existing = client
            if (existing != null && process?.isAlive == true && existing.isConnected) return@withContext existing
        }
        if (!setup.isReady()) {
            throw IOException(
                "Linux browser is not set up yet. Open Settings → Browser → Linux browser and run setup first.",
            )
        }
        val runner = setup.prootRunner()
        val profileGuestPath = "/root/firefox-profile"
        val firefoxArgv = listOf(
            "/usr/bin/firefox-esr",
            "--marionette",
            "--headless",
            "--no-remote",
            "--profile", profileGuestPath,
            "about:blank",
        )
        val proc = runner.startGuest(firefoxArgv, env = ProotDriver.firefoxEnv)
        synchronized(lock) { process = proc }
        try {
            val connected = waitForMarionette()
            synchronized(lock) { client = connected }
            connected.newSession()
            connected
        } catch (e: Exception) {
            stop()
            throw IOException("Headless Firefox started but Marionette never answered on 127.0.0.1:2828: ${e.message}", e)
        }
    }

    private suspend fun waitForMarionette(): MarionetteClient {
        val deadline = System.currentTimeMillis() + MARIONETTE_WAIT_MS
        var lastError: Exception? = null
        while (System.currentTimeMillis() < deadline) {
            if (!isRunning) throw IOException("Firefox process exited before Marionette started.")
            val attempt = MarionetteClient(port = MarionetteClient.DEFAULT_PORT)
            try {
                attempt.connect()
                return attempt
            } catch (e: Exception) {
                lastError = e
                runCatching { attempt.close() }
            }
            delay(2_000)
        }
        throw IOException("Marionette did not answer within ${MARIONETTE_WAIT_MS / 1000}s: ${lastError?.message}")
    }

    /** Current client, if the session is running. Does not start anything. */
    fun currentClient(): MarionetteClient? = synchronized(lock) { client?.takeIf { process?.isAlive == true } }

    /** Stops Firefox: closes the Marionette session, then kills proot. */
    fun stop() {
        val proc: Process?
        val cli: MarionetteClient?
        synchronized(lock) {
            proc = process
            cli = client
            process = null
            client = null
        }
        runCatching { cli?.deleteSession() }
        runCatching { cli?.close() }
        if (proc != null) {
            runCatching { proc.destroy() }
            val exited = runCatching { proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)
            if (!exited) runCatching { proc.destroyForcibly() }
        }
    }

    companion object {
        /** Firefox under proot is slow to start; 90s is the honest budget. */
        const val MARIONETTE_WAIT_MS = 90_000L
    }
}
