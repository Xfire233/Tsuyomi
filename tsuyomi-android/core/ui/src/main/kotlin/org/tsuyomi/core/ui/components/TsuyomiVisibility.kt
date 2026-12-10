/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.IntSize
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.theme.TsuyomiMotion
import org.tsuyomi.core.ui.theme.instantMotion

/** Edge from which a transient surface enters or leaves. */
enum class TsuyomiVisibilityEdge { NONE, TOP, BOTTOM, END }

/**
 * Policy-aware transient visibility. E-ink and reduced-motion environments snap between states;
 * Standard surfaces use the shared selection duration and easing rather than inventing local motion.
 */
@Composable
fun TsuyomiVisibility(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enterFrom: TsuyomiVisibilityEdge = TsuyomiVisibilityEdge.NONE,
    exitTo: TsuyomiVisibilityEdge = enterFrom,
    content: @Composable () -> Unit,
) {
    val instant = LocalDisplayEnvironment.current.instantMotion || rememberSystemReducedMotion()
    if (instant) {
        if (visible) Box(modifier) { content() }
        return
    }
    val enter = visibilityEnter(enterFrom)
    val exit = visibilityExit(exitTo)
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = enter,
        exit = exit,
        content = { content() },
    )
}

private fun visibilityEnter(edge: TsuyomiVisibilityEdge): EnterTransition {
    val offsetMotion = tween<IntOffset>(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing)
    val sizeMotion = tween<IntSize>(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing)
    val fade = fadeIn(animationSpec = tween(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing))
    return when (edge) {
        TsuyomiVisibilityEdge.NONE -> fade
        TsuyomiVisibilityEdge.TOP -> fade + slideInVertically(animationSpec = offsetMotion) { -it }
        TsuyomiVisibilityEdge.BOTTOM -> fade + slideInVertically(animationSpec = offsetMotion) { it }
        TsuyomiVisibilityEdge.END -> fade + expandHorizontally(animationSpec = sizeMotion, expandFrom = Alignment.End)
    }
}

private fun visibilityExit(edge: TsuyomiVisibilityEdge): ExitTransition {
    val offsetMotion = tween<IntOffset>(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing)
    val sizeMotion = tween<IntSize>(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing)
    val fade = fadeOut(animationSpec = tween(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing))
    return when (edge) {
        TsuyomiVisibilityEdge.NONE -> fade
        TsuyomiVisibilityEdge.TOP -> fade + slideOutVertically(animationSpec = offsetMotion) { -it }
        TsuyomiVisibilityEdge.BOTTOM -> fade + slideOutVertically(animationSpec = offsetMotion) { it }
        TsuyomiVisibilityEdge.END -> fade + shrinkHorizontally(animationSpec = sizeMotion, shrinkTowards = Alignment.End)
    }
}
