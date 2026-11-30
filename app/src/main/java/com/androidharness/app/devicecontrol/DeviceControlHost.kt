package com.androidharness.app.devicecontrol

import com.androidharness.app.tools.Tool
import java.io.File

/**
 * P16 host: owns the device-control settings and the runner, and hands
 * the four tools to the registry. Mirrors EvolveHost's shape, in its
 * own directory (`filesDir/devicecontrol`), with no import of evolve/
 * anywhere in this package.
 *
 * The tools are registered conditionally by the app (like
 * DeviceOwnerShellTool): when [shell] cannot reach the privileged
 * shell, calls fail with PRIVILEGED_UNAVAILABLE instead of silently
 * falling back to the app uid.
 */
class DeviceControlHost(val root: File, val shell: DeviceShell) {
    private val settingsStore = DeviceControlSettingsStore.at(root)

    /** The engine behind the four tools. */
    val runner = DeviceControlRunner(shell, isEnabled = { settings.enabled })

    /** The toggle, persisted under the devicecontrol directory. */
    var settings: DeviceControlSettings = settingsStore.load()
        private set

    fun updateSettings(settings: DeviceControlSettings) {
        this.settings = settings.normalized()
        settingsStore.save(this.settings)
    }

    fun tools(): List<Tool> = listOf(
        ScreenReadTool(this),
        ScreenTapTool(this),
        ScreenTypeTool(this),
        ScreenWaitTool(this),
    )

    companion object {
        fun at(root: File, shell: DeviceShell): DeviceControlHost = DeviceControlHost(root, shell)
    }
}
