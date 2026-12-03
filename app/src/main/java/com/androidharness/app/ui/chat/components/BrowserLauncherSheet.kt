package com.androidharness.app.ui.chat.components

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.browser.ExtensionBrowsers
import com.androidharness.app.browser.gecko.geckoAddressUrl
import com.androidharness.app.ui.gecko.GeckoBrowserActivity

/**
 * The single answer to "where should this page open?".
 *
 * Two entries used to compete in the preview overflow — one per installed
 * extension browser, one for the bundled GeckoView screen and one for the
 * system chooser — which read as four variations of the same action. They are
 * one entry now, and this sheet is what it opens: type or adjust the address,
 * then pick a destination. The composer button opens exactly the same sheet, so
 * there is one implementation of the choice and one place that knows which
 * browsers actually exist on this device.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserLauncherSheet(
    initialUrl: String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var url by remember(initialUrl) { mutableStateOf(initialUrl) }
    // Rebuilt on every open: an app installed since the last look must appear,
    // and a package uninstalled since must not stay in a dead row.
    val extensionBrowsers = remember(context) { ExtensionBrowsers.installed(context) }
    val address = url.trim()
    val ready = address.isNotEmpty()

    // A destination that refuses the URL must say so: the sheet is gone by then,
    // so a silent return is indistinguishable from a tap that did nothing.
    val failed = stringResource(R.string.browser_open_failed)
    val launch: (Boolean) -> Unit = { opened ->
        if (!opened) Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp),
        ) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
                Text(
                    stringResource(R.string.browser_open_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.size(10.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.browser_open_address)) },
                    placeholder = { Text("https://...") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(
                        onGo = {
                            if (ready) {
                                onDismiss()
                                launch(
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(geckoAddressUrl(address)))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }.isSuccess,
                                )
                            }
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            val dismissThen: (Boolean) -> Unit = { opened ->
                onDismiss()
                launch(opened)
            }

            BrowserChoiceRow(
                icon = Icons.Outlined.Language,
                title = stringResource(R.string.browser_open_in_app),
                subtitle = stringResource(R.string.browser_open_in_app_hint),
                enabled = ready,
                onClick = {
                    dismissThen(
                        runCatching {
                            context.startActivity(GeckoBrowserActivity.intent(context, geckoAddressUrl(address)))
                        }.isSuccess,
                    )
                },
            )
            extensionBrowsers.forEach { browser ->
                HorizontalDivider(Modifier.padding(horizontal = 20.dp))
                BrowserChoiceRow(
                    icon = Icons.Outlined.Extension,
                    title = browser.label,
                    subtitle = stringResource(R.string.browser_open_runs_extensions),
                    enabled = ready,
                    onClick = {
                        dismissThen(ExtensionBrowsers.open(context, browser, geckoAddressUrl(address)))
                    },
                )
            }
            HorizontalDivider(Modifier.padding(horizontal = 20.dp))
            BrowserChoiceRow(
                icon = Icons.Outlined.OpenInNew,
                title = stringResource(R.string.browser_open_system),
                subtitle = stringResource(R.string.browser_open_system_hint),
                enabled = ready,
                onClick = {
                    dismissThen(
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(geckoAddressUrl(address)))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }.isSuccess,
                    )
                },
            )
        }
    }
}

@Composable
private fun BrowserChoiceRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(4.dp))
    }
}
