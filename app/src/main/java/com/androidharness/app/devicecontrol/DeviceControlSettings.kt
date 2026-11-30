package com.androidharness.app.devicecontrol

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * P16 — device control: the agent reads the Android screen and taps,
 * types and waits on it through Shizuku / Wireless ADB, by element text
 * or id, never by guessed coordinates.
 *
 * The toggle is the only permission surface: the tools hide themselves
 * ([DeviceControlTool.isAvailable]) while it is off, and a genome is
 * prompt text, never permission — it cannot turn this on.
 */
@Serializable
data class DeviceControlSettings(
    /** The agent may use screen_read / screen_tap / screen_type / screen_wait. Off by default. */
    val enabled: Boolean = false,
) {
    fun normalized(): DeviceControlSettings = this

    companion object {
        val DEFAULT = DeviceControlSettings()
    }
}

/**
 * Atomic file write, same shape as EvolveIo — kept local because
 * devicecontrol never imports evolve/.
 */
internal object DeviceControlIo {
    fun write(file: File, text: String) {
        val parent = file.parentFile ?: throw IOException("No folder for ${file.name}.")
        parent.mkdirs()
        val temporary = File(parent, file.name + ".tmp")
        FileOutputStream(temporary).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!temporary.renameTo(file)) {
            if (file.exists() && !file.delete()) {
                temporary.delete()
                throw IOException("Could not replace ${file.name}.")
            }
            if (!temporary.renameTo(file)) {
                temporary.delete()
                throw IOException("Could not save ${file.name}.")
            }
        }
    }

    fun read(file: File): String? = runCatching { if (file.isFile) file.readText() else null }.getOrNull()
}

/**
 * Persists the device-control settings under the devicecontrol
 * directory. A missing or corrupt file falls back to the defaults —
 * a bad settings file must never block the harness.
 */
class DeviceControlSettingsStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(): DeviceControlSettings = runCatching {
        DeviceControlIo.read(file)?.let { json.decodeFromString(DeviceControlSettings.serializer(), it) }
    }.getOrNull() ?: DeviceControlSettings.DEFAULT

    fun save(settings: DeviceControlSettings) {
        DeviceControlIo.write(file, json.encodeToString(DeviceControlSettings.serializer(), settings.normalized()))
    }

    companion object {
        fun at(root: File): DeviceControlSettingsStore = DeviceControlSettingsStore(File(root, "settings.json"))
    }
}
