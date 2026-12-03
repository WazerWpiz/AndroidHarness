package com.androidharness.app.browser.linux

import android.content.Context
import com.androidharness.app.data.ImageStore
import com.androidharness.app.data.env.LinuxEnvironmentManager
import com.androidharness.app.tools.LinuxBrowserInstallExtensionTool
import com.androidharness.app.tools.LinuxBrowserOpenTool
import com.androidharness.app.tools.LinuxBrowserScreenshotTool
import com.androidharness.app.tools.Tool
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

/** One-line status for the Settings card. */
data class LinuxBrowserStatus(
    val phase: String,
    val ready: Boolean,
    val detail: String,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val running: Boolean = false,
)

/**
 * Owns the headless Linux browser: its setup (proot + Debian rootfs +
 * firefox-esr) and its session (headless Firefox + Marionette).
 *
 * Mirrors the P16 pattern: the host owns the state, [tools] exposes the
 * agent tools, and the Settings card reads [status].
 */
class LinuxBrowserHost(
    context: Context,
    linuxEnv: LinuxEnvironmentManager,
    httpClient: OkHttpClient,
    val images: ImageStore? = null,
) {
    val rootDir: File = File(context.filesDir, "linux-browser").apply { mkdirs() }
    val setup = LinuxBrowserSetup(linuxEnv, httpClient, rootDir)
    val session = LinuxBrowserSession(setup)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val setupMutex = Mutex()

    private val _status = MutableStateFlow(
        LinuxBrowserStatus(
            phase = "idle",
            ready = setup.isReady(),
            detail = setup.statusText(),
            running = false,
        ),
    )
    val status: StateFlow<LinuxBrowserStatus> = _status.asStateFlow()

    fun tools(): List<Tool> = listOf(
        LinuxBrowserOpenTool(this),
        LinuxBrowserInstallExtensionTool(this),
        LinuxBrowserScreenshotTool(this),
    )

    /** Starts Firefox if needed and returns a session-opened client. */
    suspend fun ensureRunning(): MarionetteClient {
        val client = session.ensureRunning()
        refreshStatus()
        return client
    }

    fun stop() {
        session.stop()
        refreshStatus()
    }

    fun refreshStatus() {
        val current = _status.value
        _status.value = current.copy(
            ready = setup.isReady(),
            detail = setup.statusText(),
            running = session.isRunning,
        )
    }

    /** Runs the first-run setup in the background; progress lands in [status]. */
    fun startSetup() {
        scope.launch {
            setupMutex.withLock {
                _status.value = LinuxBrowserStatus(
                    phase = "setup",
                    ready = false,
                    detail = "Starting setup…",
                    running = session.isRunning,
                )
                try {
                    setup.runSetup { progress ->
                        _status.value = LinuxBrowserStatus(
                            phase = progress.phase,
                            ready = false,
                            detail = progress.log ?: progress.phase,
                            downloadedBytes = progress.downloadedBytes,
                            totalBytes = progress.totalBytes,
                            running = session.isRunning,
                        )
                    }
                    _status.value = LinuxBrowserStatus(
                        phase = "ready",
                        ready = true,
                        detail = setup.statusText(),
                        running = session.isRunning,
                    )
                } catch (e: Exception) {
                    _status.value = LinuxBrowserStatus(
                        phase = "failed",
                        ready = setup.isReady(),
                        detail = "Setup failed: ${e.message}",
                        running = session.isRunning,
                    )
                }
            }
        }
    }

    companion object {
        fun at(context: Context, linuxEnv: LinuxEnvironmentManager, httpClient: OkHttpClient, images: ImageStore? = null): LinuxBrowserHost =
            LinuxBrowserHost(context, linuxEnv, httpClient, images)
    }
}
