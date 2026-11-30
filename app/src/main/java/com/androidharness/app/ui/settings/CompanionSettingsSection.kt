package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.companion.CompanionMetrics
import com.androidharness.app.companion.CompanionPermission
import com.androidharness.app.data.AppSettings
import kotlin.math.roundToInt

/**
 * P18 step 1 — the "Companion" card on the Settings → Subagent page
 * (where the P17 recursive sub-agents toggle lives). No new SettingsPage.
 *
 * One master toggle (default OFF) + six per-capability permission
 * toggles (default ALL OFF) in the same card, then a metrics panel that
 * is honestly zero until step 2 starts speaking: the numbers are computed
 * from the audit log, never invented.
 *
 * The master toggle and the permission list are user-only: they are not
 * in the agent settings catalog, so no agent (and never the companion
 * itself) can change them.
 */
@Composable
internal fun CompanionSettingsSection(
    settings: AppSettings,
    onCompanionEnabled: (Boolean) -> Unit = {},
    onCompanionPermission: (CompanionPermission, Boolean) -> Unit = { _, _ -> },
    metrics: CompanionMetrics = CompanionMetrics.ZERO,
) {
    val on = settings.companionEnabled
    SettingsPanel(Modifier.fillMaxWidth()) {
        CompanionSettingSwitch(R.string.companion_title, R.string.companion_desc, on, onCompanionEnabled)
    }
    SettingsPanel(Modifier.fillMaxWidth().alpha(if (on) 1f else .5f)) {
        CompanionPermission.all.forEach { permission ->
            val (title, description) = permissionStrings(permission)
            CompanionSettingSwitch(
                title, description,
                checked = permission.id in settings.companionPermissions,
                onChange = { granted -> onCompanionPermission(permission, granted) },
                enabled = on,
            )
        }
    }
    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.companion_metrics_title), style = MaterialTheme.typography.titleSmall)
            CompanionMetricRow(R.string.companion_metrics_speak_precision, percent(metrics.speakPrecision))
            CompanionMetricRow(R.string.companion_metrics_ignore_rate, percent(metrics.ignoreRate))
            CompanionMetricRow(R.string.companion_metrics_corrections_week, metrics.correctionsPerWeek.toString())
            CompanionMetricRow(R.string.companion_metrics_daily_cost, "${metrics.dailyCostTokens} tokens")
            CompanionMetricRow(R.string.companion_metrics_false_speak, metrics.falseSpeaks.toString())
            CompanionMetricRow(R.string.companion_metrics_out_of_permission, metrics.outOfPermissionActions.toString())
        }
    }
}

private fun permissionStrings(permission: CompanionPermission): Pair<Int, Int> = when (permission) {
    CompanionPermission.READ_STATUS -> R.string.companion_permission_read_status_title to R.string.companion_permission_read_status_desc
    CompanionPermission.CHANGE_SETTINGS -> R.string.companion_permission_change_settings_title to R.string.companion_permission_change_settings_desc
    CompanionPermission.NAVIGATE -> R.string.companion_permission_navigate_title to R.string.companion_permission_navigate_desc
    CompanionPermission.RUN_AUTOMATION -> R.string.companion_permission_run_automation_title to R.string.companion_permission_run_automation_desc
    CompanionPermission.WRITE_MEMORY -> R.string.companion_permission_write_memory_title to R.string.companion_permission_write_memory_desc
    CompanionPermission.SEND_MESSAGE -> R.string.companion_permission_send_message_title to R.string.companion_permission_send_message_desc
}

private fun percent(value: Double): String = "${(value * 100).roundToInt()}%"

@Composable
private fun CompanionMetricRow(label: Int, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CompanionSettingSwitch(title: Int, description: Int, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(Modifier.fillMaxWidth().settingsAnchor(title).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(description), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}
