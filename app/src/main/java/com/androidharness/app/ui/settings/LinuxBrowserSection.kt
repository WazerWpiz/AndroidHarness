package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.androidharness.app.HarnessApp
import com.androidharness.app.R
import kotlinx.coroutines.launch

/**
 * Minimal trigger for the headless Linux browser (Fase 1): status line,
 * setup progress, and one button to start setup. No fancy setup screen —
 * that is Fase 4. The heavy work (proot + Debian rootfs + firefox-esr)
 * happens in [com.androidharness.app.browser.linux.LinuxBrowserHost].
 */
@Composable
internal fun LinuxBrowserSection() {
    val context = LocalContext.current
    val host = (context.applicationContext as HarnessApp).container.linuxBrowserHost
    val status by host.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val settingUp = status.phase == "setup" ||
        status.phase == "proot" || status.phase == "rootfs" ||
        status.phase == "firefox" || status.phase == "verify"

    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(R.string.linux_browser_title), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.linux_browser_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                status.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (settingUp) {
                val progress = if (status.totalBytes != null && status.totalBytes!! > 0 && status.downloadedBytes != null) {
                    (status.downloadedBytes!!.toFloat() / status.totalBytes!!.toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                }
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    stringResource(R.string.linux_browser_setup_running),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!status.ready && !settingUp) {
                Text(
                    stringResource(R.string.linux_browser_setup_wifi),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { host.startSetup() }) {
                    Text(stringResource(R.string.linux_browser_setup_button))
                }
            }
            if (status.running) {
                TextButton(onClick = { scope.launch { host.stop() } }) {
                    Text(stringResource(R.string.linux_browser_stop_button))
                }
            }
        }
    }
}
