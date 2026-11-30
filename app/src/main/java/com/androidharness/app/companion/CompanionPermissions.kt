package com.androidharness.app.companion

/**
 * P18 step 1 — the six capabilities the companion may be granted, one
 * toggle each, all OFF by default. The ids are the stable values stored
 * in [com.androidharness.app.data.AppSettings.companionPermissions].
 *
 * The companion NEVER grants itself a permission: these ids are only
 * ever written from the Settings UI ([setCompanionPermission]), and the
 * agent settings catalog deliberately does NOT list them, so
 * `app_settings_change` cannot touch them.
 */
enum class CompanionPermission(val id: String) {
    /** Read the app's status (automation, runs, quota, errors). */
    READ_STATUS("read_status"),
    /** Change non-sensitive settings. Sensitive settings are never in this list. */
    CHANGE_SETTINGS("change_settings"),
    /** Open pages / navigate inside the app. */
    NAVIGATE("navigate"),
    /** Start or stop runs and automations. */
    RUN_AUTOMATION("run_automation"),
    /** Write to long-term memory. */
    WRITE_MEMORY("write_memory"),
    /** Send messages to its own companion chat. Without this it only thinks silently. */
    SEND_MESSAGE("send_message");

    companion object {
        val all: List<CompanionPermission> = entries

        fun fromId(id: String): CompanionPermission? = entries.firstOrNull { it.id == id }
    }
}
