/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment

/**
 * The initial target follows the current boundary. Scrolling toward later items offers the end;
 * scrolling toward earlier items offers the top. Stopping preserves the latest target. The stable
 * icon-only Material 3 FAB keeps its action available to accessibility without resizing on idle.
 */
@Composable
fun TsuyomiAdaptiveListFab(
    state: LazyListState,
    topLabel: String,
    endLabel: String,
    modifier: Modifier = Modifier,
    hideWhileScrolling: Boolean = false,
) {
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) return
    val scope = rememberCoroutineScope()
    val hasScrollableContent by remember(state) {
        derivedStateOf { state.layoutInfo.totalItemsCount > 0 && (state.canScrollBackward || state.canScrollForward) }
    }
    val visible by remember(state, hideWhileScrolling) {
        derivedStateOf {
            state.layoutInfo.totalItemsCount > 0 && (state.canScrollBackward || state.canScrollForward) &&
                (!hideWhileScrolling || !state.isScrollInProgress)
        }
    }
    var movingToEnd by remember(state) { mutableStateOf(true) }
    val tracker = remember(state) { AdaptiveListFabDirectionTracker(initialMovingToEnd = true) }
    LaunchedEffect(state) {
        snapshotFlow {
            AdaptiveListScrollSample(
                index = state.firstVisibleItemIndex,
                offset = state.firstVisibleItemScrollOffset ushr 4,
                scrolling = state.isScrollInProgress,
                canScrollForward = state.canScrollForward,
            )
        }.distinctUntilChanged().collect { sample ->
            tracker.update(sample)?.let { movingToEnd = it }
            if (!sample.scrolling && !tracker.hasObservedDirection) movingToEnd = sample.canScrollForward
        }
    }
    AdaptiveListFab(
        composed = hasScrollableContent,
        visible = visible,
        keepComposed = hideWhileScrolling,
        movingToEnd = movingToEnd,
        topLabel = topLabel,
        endLabel = endLabel,
        onClick = {
            if (visible) {
                scope.launch {
                    val target = if (movingToEnd) state.layoutInfo.totalItemsCount - 1 else 0
                    state.animateScrollToItem(target.coerceAtLeast(0))
                }
            }
        },
        modifier = modifier,
    )
}

/** Grid counterpart to [TsuyomiAdaptiveListFab]. */
@Composable
fun TsuyomiAdaptiveListFab(
    state: LazyGridState,
    topLabel: String,
    endLabel: String,
    modifier: Modifier = Modifier,
    hideWhileScrolling: Boolean = false,
) {
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) return
    val scope = rememberCoroutineScope()
    val hasScrollableContent by remember(state) {
        derivedStateOf { state.layoutInfo.totalItemsCount > 0 && (state.canScrollBackward || state.canScrollForward) }
    }
    val visible by remember(state, hideWhileScrolling) {
        derivedStateOf {
            state.layoutInfo.totalItemsCount > 0 && (state.canScrollBackward || state.canScrollForward) &&
                (!hideWhileScrolling || !state.isScrollInProgress)
        }
    }
    var movingToEnd by remember(state) { mutableStateOf(true) }
    val tracker = remember(state) { AdaptiveListFabDirectionTracker(initialMovingToEnd = true) }
    LaunchedEffect(state) {
        snapshotFlow {
            AdaptiveListScrollSample(
                index = state.firstVisibleItemIndex,
                offset = state.firstVisibleItemScrollOffset ushr 4,
                scrolling = state.isScrollInProgress,
                canScrollForward = state.canScrollForward,
            )
        }.distinctUntilChanged().collect { sample ->
            tracker.update(sample)?.let { movingToEnd = it }
            if (!sample.scrolling && !tracker.hasObservedDirection) movingToEnd = sample.canScrollForward
        }
    }
    AdaptiveListFab(
        composed = hasScrollableContent,
        visible = visible,
        keepComposed = hideWhileScrolling,
        movingToEnd = movingToEnd,
        topLabel = topLabel,
        endLabel = endLabel,
        onClick = {
            if (visible) {
                scope.launch {
                    val target = if (movingToEnd) state.layoutInfo.totalItemsCount - 1 else 0
                    state.animateScrollToItem(target.coerceAtLeast(0))
                }
            }
        },
        modifier = modifier,
    )
}

internal data class AdaptiveListScrollSample(
    val index: Int,
    val offset: Int,
    val scrolling: Boolean,
    val canScrollForward: Boolean,
)

/**
 * Keeps the offered jump aligned with the latest sustained scroll direction. Two consecutive
 * movement samples suppress touch jitter; stopping never resets the chosen target.
 */
internal class AdaptiveListFabDirectionTracker(initialMovingToEnd: Boolean) {
    private var previous: AdaptiveListScrollSample? = null
    private var candidateDirection = 0
    private var candidateSamples = 0
    private var movingToEnd = initialMovingToEnd

    var hasObservedDirection: Boolean = false
        private set
    fun update(sample: AdaptiveListScrollSample): Boolean? {
        val prior = previous
        previous = sample
        if (!sample.scrolling || prior == null) {
            candidateDirection = 0
            candidateSamples = 0
            return null
        }

        val direction = when {
            sample.index > prior.index -> 1
            sample.index < prior.index -> -1
            sample.offset > prior.offset -> 1
            sample.offset < prior.offset -> -1
            else -> 0
        }
        if (direction == 0) return null

        if (direction == candidateDirection) {
            candidateSamples += 1
        } else {
            candidateDirection = direction
            candidateSamples = 1
        }
        if (candidateSamples < 2) return null

        val nextMovingToEnd = direction > 0
        hasObservedDirection = true
        movingToEnd = nextMovingToEnd
        return movingToEnd
    }
}

@Composable
private fun AdaptiveListFab(
    composed: Boolean,
    visible: Boolean,
    keepComposed: Boolean,
    movingToEnd: Boolean,
    topLabel: String,
    endLabel: String,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    if (!composed || (!keepComposed && !visible)) return
    val label = if (movingToEnd) endLabel else topLabel
    FloatingActionButton(
        onClick = onClick,
        modifier = modifier
            .then(
                if (keepComposed && !visible) {
                    Modifier.layout { _, _ -> layout(0, 0) {} }.graphicsLayer { alpha = 0f }
                } else if (keepComposed) {
                    Modifier.graphicsLayer { alpha = 1f }
                } else Modifier,
            )
            .then(
                if (!visible) Modifier.clearAndSetSemantics { } else Modifier.testTag("adaptive-list-fab"),
            ),
        elevation = FloatingActionButtonDefaults.elevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp,
            focusedElevation = 0.dp,
            hoveredElevation = 0.dp,
        ),
    ) {
        Icon(
            imageVector = if (movingToEnd) TsuyomiIcons.ToBottom else TsuyomiIcons.ToTop,
            contentDescription = label,
        )
    }
}
