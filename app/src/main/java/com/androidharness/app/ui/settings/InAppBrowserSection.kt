package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.ui.gecko.GeckoBrowserActivity

/**
 * Entry point for the GeckoView browser.
 *
 * It sits above the external hand-off list because it is the only way to keep a
 * page inside Harness and still run extensions; the list below hands the URL to
 * another app instead.
 */
@Composable
internal fun InAppBrowserSection() {
    val context = LocalContext.current
    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                stringResource(R.string.gecko_browser_settings_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                stringResource(R.string.gecko_browser_settings_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = {
                    runCatching { context.startActivity(GeckoBrowserActivity.intent(context)) }
                },
                modifier = Modifier.padding(top = 4.dp),
            ) {
                Text(stringResource(R.string.gecko_browser_open))
            }
        }
    }
}
