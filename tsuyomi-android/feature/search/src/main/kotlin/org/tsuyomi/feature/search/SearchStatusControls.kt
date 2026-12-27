/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.components.StateViewHeading
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiStateKind
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.TsuyomiSpacing

internal fun addSearchStatusControls(
    controls: MutableList<SearchControl>,
    state: SearchUiState,
    onAction: (SearchAction) -> Unit,
    statusModifier: Modifier,
    onOpenStatus: () -> Unit,
    eInk: Boolean,
    compactForm: Boolean,
) {
    val phase = state.phase
    val primaryKind = if (state.items.isEmpty()) {
        when (phase) {
            SearchPhase.IDLE -> TsuyomiStateKind.EMPTY.takeIf { state.history.isEmpty() }
            SearchPhase.WORKING -> TsuyomiStateKind.LOADING
            SearchPhase.EMPTY -> TsuyomiStateKind.EMPTY
            SearchPhase.FAILED -> TsuyomiStateKind.ERROR
            else -> null
        }
    } else null
    val hasFailures = state.statuses.any { it.failureReason != null }
    if (primaryKind != null) {
        controls += SearchControl("primary-state") {
            val title = stringResource(phaseLabel(phase))
            val announcement = Modifier.semantics(mergeDescendants = true) {
                if (!hasFailures && phase != SearchPhase.IDLE) liveRegion = LiveRegionMode.Polite
            }
            if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
                // The result pager owns the available height; never reserve an indivisible illustration.
                SearchText(title, announcement, error = phase == SearchPhase.FAILED)
            } else {
                StateViewHeading(
                    primaryKind,
                    title,
                    modifier = Modifier.fillMaxWidth().padding(vertical = TsuyomiSpacing.Md).then(announcement),
                    message = state.statusMessage,
                )
            }
        }
        if (phase == SearchPhase.WORKING && state.statusMessage == null) {
            controls += SearchControl("loading-hint") {
                val hint = stringResource(R.string.search_first_load_hint)
                if (eInk) SearchText(hint)
                else Text(
                    text = hint,
                    modifier = Modifier.fillMaxWidth().padding(bottom = TsuyomiSpacing.Sm),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        if (phase == SearchPhase.FAILED && !hasFailures) state.statusMessage?.let { message ->
            controls += SearchControl("failure-message") { SearchText(message, error = true) }
        }
    }

    val canCancel = phase == SearchPhase.WORKING || state.loadingMore || state.statuses.any { it.actionPending }
    // Keep Cancel beside the summary only when both labels have room.
    val inlineCancel = !eInk && compactForm && state.items.isNotEmpty() && phase == SearchPhase.WORKING
    if (phase != SearchPhase.IDLE || state.statuses.isNotEmpty()) {
        controls += SearchControl("status") {
            val details = stringResource(R.string.search_status_details)
            val scopeAlreadyExplained = phase == SearchPhase.ZERO_ELIGIBLE &&
                state.submitDisabledReason == SearchSubmitReason.NO_ELIGIBLE_SOURCE
            val hasInlineSummary = primaryKind == null && phase != SearchPhase.IDLE && !scopeAlreadyExplained
            val label = when {
                !hasInlineSummary -> details
                phase == SearchPhase.WORKING -> stringResource(phaseLabel(phase))
                else -> state.statusMessage ?: stringResource(phaseLabel(phase))
            }
            // Keep the same focus target as the phase changes or the primary state yields to results.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm)) {
                SearchLabelAction(
                    label = label,
                    onClick = onOpenStatus,
                    modifier = statusModifier.weight(1f).semantics {
                        if (hasInlineSummary) {
                            onClick(label = details, action = null)
                            if (!hasFailures) liveRegion = LiveRegionMode.Polite
                        }
                    },
                    trailingIcon = TsuyomiIcons.Next,
                )
                if (inlineCancel) SearchCancelButton(onAction)
            }
        }
    }

    if (hasFailures) {
        controls += SearchControl("source-failures") {
            val failures = buildString {
                state.statuses.forEach { status ->
                    status.failureReason?.let { reason ->
                        if (isNotEmpty()) append('\n')
                        append(stringResource(R.string.search_source_failure, status.name, reason))
                    }
                }
            }
            SearchText(
                text = failures,
                modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                error = true,
            )
        }
    }

    if (canCancel && !inlineCancel) {
        controls += SearchControl("cancel") {
            SearchCancelButton(onAction, Modifier.padding(vertical = TsuyomiSpacing.Xs))
        }
    }
    state.statuses.forEach { status ->
        addSearchRecoveryActions(
            controls = controls,
            keyPrefix = status.sourceId,
            eInk = eInk,
            enabled = !status.actionPending,
            retryText = if (status.retryAvailable) ({ stringResource(R.string.search_retry_source_action, status.name) }) else null,
            onRetry = { onAction(SearchAction.Retry(status.sourceId)) },
            verifyText = if (status.verificationAvailable) ({ stringResource(R.string.search_verify_source_action, status.name) }) else null,
            onVerify = { onAction(SearchAction.Verify(status.sourceId)) },
        )
    }
}

@androidx.compose.runtime.Composable
private fun SearchCancelButton(onAction: (SearchAction) -> Unit, modifier: Modifier = Modifier) {
    TsuyomiButton(
        text = stringResource(R.string.search_cancel),
        onClick = { onAction(SearchAction.Cancel) },
        modifier = modifier,
        style = TsuyomiButtonStyle.SECONDARY,
    )
}

internal fun addSearchRecoveryActions(
    controls: MutableList<SearchControl>,
    keyPrefix: String,
    eInk: Boolean,
    enabled: Boolean,
    retryText: (@androidx.compose.runtime.Composable () -> String)? = null,
    onRetry: () -> Unit = {},
    verifyText: (@androidx.compose.runtime.Composable () -> String)? = null,
    onVerify: () -> Unit = {},
    offlineText: (@androidx.compose.runtime.Composable () -> String)? = null,
    onOffline: () -> Unit = {},
) {
    val actions = buildList<Triple<String, @androidx.compose.runtime.Composable () -> String, () -> Unit>> {
        retryText?.let { add(Triple("retry-$keyPrefix", it, onRetry)) }
        verifyText?.let { add(Triple("verify-$keyPrefix", it, onVerify)) }
        offlineText?.let { add(Triple("offline-$keyPrefix", it, onOffline)) }
    }
    if (actions.isEmpty()) return
    if (eInk) {
        actions.forEach { (key, label, onClick) ->
            controls += SearchControl(key) {
                TsuyomiButton(
                    text = label(),
                    onClick = onClick,
                    modifier = Modifier.padding(vertical = TsuyomiSpacing.Xs),
                    enabled = enabled,
                    style = TsuyomiButtonStyle.SECONDARY,
                )
            }
        }
    } else {
        controls += SearchControl("actions-$keyPrefix") {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(vertical = TsuyomiSpacing.Xs),
                horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
                verticalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
            ) {
                actions.forEach { (_, label, onClick) ->
                    TsuyomiButton(
                        text = label(),
                        onClick = onClick,
                        enabled = enabled,
                        style = TsuyomiButtonStyle.SECONDARY,
                    )
                }
            }
        }
    }
}
