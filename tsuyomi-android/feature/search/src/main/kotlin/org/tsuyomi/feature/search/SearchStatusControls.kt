/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.search

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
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
        if (phase == SearchPhase.FAILED && !hasFailures) state.statusMessage?.let { message ->
            controls += SearchControl("failure-message") { SearchText(message, error = true) }
        }
    }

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
            SearchLabelAction(
                label = label,
                onClick = onOpenStatus,
                modifier = statusModifier.semantics {
                    if (hasInlineSummary) {
                        onClick(label = details, action = null)
                        if (!hasFailures) liveRegion = LiveRegionMode.Polite
                    }
                },
                trailingIcon = TsuyomiIcons.Next,
            )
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

    if (phase == SearchPhase.WORKING || state.loadingMore || state.statuses.any { it.actionPending }) {
        controls += SearchControl("cancel") {
            TsuyomiButton(
                text = stringResource(R.string.search_cancel),
                onClick = { onAction(SearchAction.Cancel) },
                style = TsuyomiButtonStyle.SECONDARY,
            )
        }
    }
    state.statuses.forEach { status ->
        if (status.retryAvailable) {
            controls += SearchControl("retry-${status.sourceId}") {
                TsuyomiButton(
                    text = stringResource(R.string.search_retry_source_action, status.name),
                    onClick = { onAction(SearchAction.Retry(status.sourceId)) },
                    enabled = !status.actionPending,
                    style = TsuyomiButtonStyle.SECONDARY,
                )
            }
        }
        if (status.verificationAvailable) {
            controls += SearchControl("verify-${status.sourceId}") {
                TsuyomiButton(
                    text = stringResource(R.string.search_verify_source_action, status.name),
                    onClick = { onAction(SearchAction.Verify(status.sourceId)) },
                    enabled = !status.actionPending,
                    style = TsuyomiButtonStyle.SECONDARY,
                )
            }
        }
    }
}
