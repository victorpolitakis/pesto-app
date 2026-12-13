package com.victorpolitakis.pesto.notifdismiss

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.victorpolitakis.pesto.R

/**
 * Single Settings row for optional dismissal of the system accessibility notification.
 * Off by default; explains plainly what it hides and what Android notification access means.
 */
@Composable
fun NotificationSettingsRow(
    enabled: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ListItem(
        headlineContent = { Text(stringResource(R.string.notif_dismiss_title)) },
        modifier = modifier.testTag("notification_access"),
        supportingContent = {
            Column {
                Text(
                    stringResource(if (enabled) R.string.notif_dismiss_on else R.string.notif_dismiss_off),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.notif_dismiss_explained),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        trailingContent = {
            TextButton(onClick = onOpen, modifier = Modifier.testTag("open_notification_access")) {
                Text(stringResource(R.string.settings_open))
            }
        },
    )
}
