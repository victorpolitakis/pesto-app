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
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.semantics.contentDescription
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
    val onOpenSettings: () -> Unit = {},
    val onOpenAutostartList: () -> Unit = {},
    val onConfirmStep: () -> Unit = {},
    val onSkipStep: () -> Unit = {},
    val onPreviousStep: () -> Unit = {},
    val onClose: () -> Unit = {},
)

@Composable
fun XiaomiSetupRoute(
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: XiaomiSetupViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) {
        viewModel.finished.collect { onFinished() }
    }
    BackHandler {
        if (state.isFirstStep) viewModel.onClose() else viewModel.onPreviousStep()
    }
    XiaomiSetupScreen(
        state = state,
        actions = XiaomiSetupActions(
            onOpenSettings = viewModel::onOpenSettings,
            onOpenAutostartList = viewModel::onOpenAutostartList,
            onConfirmStep = viewModel::onConfirmStep,
            onSkipStep = viewModel::onSkipStep,
            onPreviousStep = viewModel::onPreviousStep,
            onClose = viewModel::onClose,
        ),
        modifier = modifier,
    )
}

/**
 * Guided 3-step Xiaomi / HyperOS keep-alive screen. Every step is self-confirmed
 * (Android/HyperOS has no public API to verify these settings) and skippable.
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
            val stepNumber = state.stepIndex + 1
            val progressText = stringResource(R.string.xiaomi_setup_step_counter, stepNumber, state.totalSteps)
            val progressCd = stringResource(R.string.cd_xiaomi_progress, stepNumber, state.totalSteps)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("xiaomi_setup_scroll"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = progressText,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("xiaomi_step_counter"),
                )
                LinearProgressIndicator(
                    progress = { stepNumber.toFloat() / state.totalSteps.toFloat() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = progressCd }
                        .testTag("xiaomi_step_progress"),
                )
                state.killKind?.let { kind ->
                    KillRecoveryBanner(kind)
                }
                StepCard(step = state.step, showFallbackDirections = state.showFallbackDirections)
                Text(
                    text = stringResource(R.string.xiaomi_setup_self_confirm_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("xiaomi_self_confirm_note"),
                )
                Spacer(Modifier.height(4.dp))
                StepButtons(state = state, actions = actions)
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
private fun StepCard(
    step: HyperOsStep,
    showFallbackDirections: Boolean,
    modifier: Modifier = Modifier,
) {
    val copy = stepCopy(step)
    OutlinedCard(modifier = modifier.fillMaxWidth().testTag("xiaomi_step_card_${step.id}")) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(copy.title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() }.testTag("xiaomi_step_title"),
            )
            Text(
                text = stringResource(copy.why),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("xiaomi_step_why"),
            )
            Text(
                text = stringResource(copy.what),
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
private fun StepButtons(
    state: XiaomiSetupState,
    actions: XiaomiSetupActions,
    modifier: Modifier = Modifier,
) {
    val copy = stepCopy(state.step)
    val confirmLabel = stringResource(
        if (state.isLastStep) R.string.xiaomi_setup_done_finish else R.string.xiaomi_setup_done_next,
    )
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.settingsOpenedForStep) {
            Button(
                onClick = actions.onConfirmStep,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_confirm"),
            ) {
                Text(confirmLabel)
            }
            OutlinedButton(
                onClick = actions.onOpenSettings,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_open_settings"),
            ) {
                Text(stringResource(R.string.xiaomi_setup_open_again))
            }
        } else {
            Button(
                onClick = actions.onOpenSettings,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_open_settings"),
            ) {
                Text(stringResource(copy.action))
            }
            OutlinedButton(
                onClick = actions.onConfirmStep,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_confirm"),
            ) {
                Text(confirmLabel)
            }
        }
        if (state.step == HyperOsStep.AUTOSTART_BATTERY && state.canOpenAutostartList) {
            OutlinedButton(
                onClick = actions.onOpenAutostartList,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_open_autostart_list"),
            ) {
                Text(stringResource(R.string.xiaomi_step_autostart_list_action))
            }
        }
        if (!state.isFirstStep) {
            TextButton(
                onClick = actions.onPreviousStep,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_previous"),
            ) {
                Text(stringResource(R.string.xiaomi_setup_previous))
            }
        }
        TextButton(
            onClick = actions.onSkipStep,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("xiaomi_skip"),
        ) {
            Text(stringResource(R.string.xiaomi_setup_skip))
        }
    }
}

private data class StepCopy(
    @param:StringRes val title: Int,
    @param:StringRes val why: Int,
    @param:StringRes val what: Int,
    @param:StringRes val action: Int,
)

private fun stepCopy(step: HyperOsStep): StepCopy = when (step) {
    HyperOsStep.LOCK_SCREEN_CLEAN -> StepCopy(
        title = R.string.xiaomi_step_lock_clean_title,
        why = R.string.xiaomi_step_lock_clean_why,
        what = R.string.xiaomi_step_lock_clean_what,
        action = R.string.xiaomi_step_lock_clean_action,
    )
    HyperOsStep.AUTOSTART_BATTERY -> StepCopy(
        title = R.string.xiaomi_step_autostart_battery_title,
        why = R.string.xiaomi_step_autostart_battery_why,
        what = R.string.xiaomi_step_autostart_battery_what,
        action = R.string.xiaomi_step_autostart_battery_action,
    )
    HyperOsStep.LOCK_IN_RECENTS -> StepCopy(
        title = R.string.xiaomi_step_lock_recents_title,
        why = R.string.xiaomi_step_lock_recents_why,
        what = R.string.xiaomi_step_lock_recents_what,
        action = R.string.xiaomi_step_lock_recents_action,
    )
}

@StringRes
private fun killBannerTextRes(kind: HyperOsKillKind): Int = when (kind) {
    HyperOsKillKind.LOCK_SCREEN_CLEAN -> R.string.xiaomi_kill_lock_screen
    HyperOsKillKind.SWIPE_UP_CLEAN -> R.string.xiaomi_kill_swipe_up
    HyperOsKillKind.FORCE_STOP -> R.string.xiaomi_kill_force_stop
}

@Preview
@Composable
private fun XiaomiSetupStep1Preview() {
    PestoTheme {
        XiaomiSetupScreen(
            state = XiaomiSetupState(
                stepIndex = 0,
                step = HyperOsStep.LOCK_SCREEN_CLEAN,
                killKind = HyperOsKillKind.LOCK_SCREEN_CLEAN,
                loading = false,
            ),
            actions = XiaomiSetupActions(),
        )
    }
}

@Preview(fontScale = 1.5f)
@Composable
private fun XiaomiSetupStep2LargeFontPreview() {
    PestoTheme {
        XiaomiSetupScreen(
            state = XiaomiSetupState(
                stepIndex = 1,
                step = HyperOsStep.AUTOSTART_BATTERY,
                settingsOpenedForStep = true,
                canOpenAutostartList = true,
                loading = false,
            ),
            actions = XiaomiSetupActions(),
        )
    }
}
