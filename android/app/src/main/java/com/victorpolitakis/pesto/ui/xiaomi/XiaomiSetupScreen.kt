package com.victorpolitakis.pesto.ui.xiaomi

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.victorpolitakis.pesto.R
import com.victorpolitakis.pesto.permissions.HyperOsKillKind
import com.victorpolitakis.pesto.permissions.HyperOsStep
import com.victorpolitakis.pesto.ui.components.PestoTopBar
import com.victorpolitakis.pesto.ui.theme.PestoTheme

/** User actions on the Xiaomi / HyperOS keep-alive setup screen. */
class XiaomiSetupActions(
    val onOpenAccessibility: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onOpenAutostartList: () -> Unit = {},
    val onConfirm: () -> Unit = {},
    val onSkip: () -> Unit = {},
    val onClose: () -> Unit = {},
)

@Composable
fun XiaomiSetupRoute(
    onOpenAccessibility: () -> Unit,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: XiaomiSetupViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) {
        viewModel.finished.collect { onFinished() }
    }
    BackHandler { viewModel.onClose() }
    XiaomiSetupScreen(
        state = state,
        actions = XiaomiSetupActions(
            onOpenAccessibility = onOpenAccessibility,
            onOpenSettings = viewModel::onOpenSettings,
            onOpenAutostartList = viewModel::onOpenAutostartList,
            onConfirm = viewModel::onConfirm,
            onSkip = viewModel::onSkip,
            onClose = viewModel::onClose,
        ),
        modifier = modifier,
    )
}

/**
 * Single-screen Xiaomi / HyperOS keep-alive screen for Autostart and unrestricted battery,
 * plus one-shot kill recovery with direct access to Accessibility settings and an optional
 * recents-lock tip. Self-confirmed and skippable.
 * TODO(phase 6): final layout, visuals, and polish with the design.
 */
@Composable
fun XiaomiSetupScreen(
    state: XiaomiSetupState,
    actions: XiaomiSetupActions,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().testTag("screen_xiaomi_setup")) {
        PestoTopBar(stringResource(R.string.xiaomi_setup_title), onBack = actions.onClose)
        if (!state.loading) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("xiaomi_setup_scroll"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                state.killKind?.let { kind ->
                    KillRecoveryBanner(kind)
                    Button(
                        onClick = actions.onOpenAccessibility,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("xiaomi_open_accessibility"),
                    ) {
                        Text(stringResource(R.string.xiaomi_recovery_accessibility_action))
                    }
                }
                AutostartBatteryCard(showFallbackDirections = state.showFallbackDirections)
                Text(
                    text = stringResource(R.string.xiaomi_setup_self_confirm_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("xiaomi_self_confirm_note"),
                )
                Spacer(Modifier.height(4.dp))
                SetupButtons(state = state, actions = actions)
                if (state.killKind != null) {
                    RecentsTipCard()
                }
            }
        }
    }
}

@Composable
private fun KillRecoveryBanner(kind: HyperOsKillKind, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .testTag("xiaomi_kill_banner"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Text(
            text = stringResource(killBannerTextRes(kind)),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@Composable
private fun AutostartBatteryCard(
    showFallbackDirections: Boolean,
    modifier: Modifier = Modifier,
) {
    OutlinedCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("xiaomi_step_card_${HyperOsStep.AUTOSTART_BATTERY.id}"),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.xiaomi_step_autostart_battery_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() }.testTag("xiaomi_step_title"),
            )
            Text(
                text = stringResource(R.string.xiaomi_step_autostart_battery_why),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("xiaomi_step_why"),
            )
            Text(
                text = stringResource(R.string.xiaomi_step_autostart_battery_what),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("xiaomi_step_what"),
            )
            if (showFallbackDirections) {
                Text(
                    text = stringResource(R.string.xiaomi_setup_fallback_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("xiaomi_fallback_note"),
                )
            }
        }
    }
}

@Composable
private fun RecentsTipCard(modifier: Modifier = Modifier) {
    OutlinedCard(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .testTag("xiaomi_recents_tip"),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.xiaomi_recents_tip_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(R.string.xiaomi_recents_tip),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SetupButtons(
    state: XiaomiSetupState,
    actions: XiaomiSetupActions,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.settingsOpened) {
            Button(
                onClick = actions.onConfirm,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_confirm"),
            ) {
                Text(stringResource(R.string.xiaomi_setup_done))
            }
            OutlinedButton(
                onClick = actions.onOpenSettings,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_open_settings"),
            ) {
                Text(stringResource(R.string.xiaomi_setup_open_again))
            }
        } else {
            if (state.killKind == null) {
                Button(
                    onClick = actions.onOpenSettings,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_open_settings"),
                ) {
                    Text(stringResource(R.string.xiaomi_step_autostart_battery_action))
                }
            } else {
                OutlinedButton(
                    onClick = actions.onOpenSettings,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_open_settings"),
                ) {
                    Text(stringResource(R.string.xiaomi_step_autostart_battery_action))
                }
            }
            OutlinedButton(
                onClick = actions.onConfirm,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_confirm"),
            ) {
                Text(stringResource(R.string.xiaomi_setup_done))
            }
        }
        if (state.canOpenAutostartList) {
            OutlinedButton(
                onClick = actions.onOpenAutostartList,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_open_autostart_list"),
            ) {
                Text(stringResource(R.string.xiaomi_step_autostart_list_action))
            }
        }
        TextButton(
            onClick = actions.onSkip,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_skip"),
        ) {
            Text(stringResource(R.string.xiaomi_setup_skip))
        }
    }
}

@StringRes
private fun killBannerTextRes(kind: HyperOsKillKind): Int = when (kind) {
    HyperOsKillKind.LOCK_SCREEN_CLEAN -> R.string.xiaomi_kill_lock_screen
    HyperOsKillKind.SWIPE_UP_CLEAN -> R.string.xiaomi_kill_swipe_up
    HyperOsKillKind.FORCE_STOP -> R.string.xiaomi_kill_force_stop
}

@Preview
@Composable
private fun XiaomiSetupOnboardingPreview() {
    PestoTheme {
        XiaomiSetupScreen(
            state = XiaomiSetupState(loading = false),
            actions = XiaomiSetupActions(),
        )
    }
}

@Preview(fontScale = 1.5f)
@Composable
private fun XiaomiSetupRecoveryLargeFontPreview() {
    PestoTheme {
        XiaomiSetupScreen(
            state = XiaomiSetupState(
                settingsOpened = true,
                canOpenAutostartList = true,
                killKind = HyperOsKillKind.LOCK_SCREEN_CLEAN,
                loading = false,
            ),
            actions = XiaomiSetupActions(),
        )
    }
}
