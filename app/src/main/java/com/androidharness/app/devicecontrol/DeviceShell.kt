package com.androidharness.app.devicecontrol

import com.androidharness.app.data.env.DeviceAccessManager
import com.androidharness.app.data.env.ShellTierRouter
import java.io.File

/** One privileged shell call, as plain data — the tools stay unit-testable. */
data class DeviceShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
)

/**
 * Runs one command on the Android device. The only commands ever
 * passed here are built inside [DeviceControlRunner] from fixed
 * templates (dump / tap / type) — no raw command string from the
 * model or a genome ever reaches this interface.
 */
interface DeviceShell {
    suspend fun run(command: String, timeoutMs: Int, sessionId: String?): DeviceShellResult
}

/**
 * Production shell: pins Shizuku / Wireless ADB (never the app uid,
 * never root) and lets [DeviceAccessManager] enforce the existing
 * phone-control approval card through [ShellTierRouter] — no new gate.
 * When Shizuku is unavailable the router answers exit -1 with the
 * reason on stderr, which the runner reports as PRIVILEGED_UNAVAILABLE.
 */
class RouterDeviceShell(
    private val router: ShellTierRouter,
    private val deviceAccess: DeviceAccessManager?,
) : DeviceShell {
    override suspend fun run(command: String, timeoutMs: Int, sessionId: String?): DeviceShellResult {
        val result = if (deviceAccess != null) {
            deviceAccess.withRequest(null, sessionId, requireShizuku = true) {
                router.run(command, File("/sdcard"), timeoutMs, MAX_SHELL_OUTPUT)
            }
        } else {
            router.run(command, File("/sdcard"), timeoutMs, MAX_SHELL_OUTPUT)
        }
        return DeviceShellResult(result.exitCode, result.rawOutput, result.rawStderr, result.timedOut)
    }

    companion object {
        const val MAX_SHELL_OUTPUT = 200_000
    }
}
