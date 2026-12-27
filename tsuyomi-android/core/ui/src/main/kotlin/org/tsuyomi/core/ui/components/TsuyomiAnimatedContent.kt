/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.theme.TsuyomiMotion
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.core.ui.theme.policyMotionSpec

/** Instant destination transitions for routes whose header and content must arrive together. */
val TsuyomiInstantEnter = EnterTransition.None
val TsuyomiInstantExit = ExitTransition.None

/** Default root transitions owned by the shared motion policy. */
val TsuyomiNavigationEnter = fadeIn(tween(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing))
val TsuyomiNavigationExit = fadeOut(tween(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing))

/** Content swap honoring the global and platform instant-motion policies. */
@Composable
fun <T> TsuyomiAnimatedContent(
    targetState: T,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit,
) {
    val staticMotion = LocalDisplayEnvironment.current.instantMotion || rememberSystemReducedMotion()
    if (staticMotion) {
        Box(modifier) { content(targetState) }
        return
    }
    val transition = if (staticMotion) {
        EnterTransition.None togetherWith ExitTransition.None
    } else {
        fadeIn(tween(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing)) togetherWith
            fadeOut(tween(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing))
    }
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = { transition },
        content = { state -> content(state) },
    )
}


/** Logical direction for a full-surface content replacement. */
enum class TsuyomiContentDirection { FORWARD, BACKWARD }

/**
 * Replaces full-surface content with a bounded directional slide, or an immediate swap when
 * motion is disabled. A null [transitionDirection] result deliberately suppresses motion for
 * non-navigational replacements such as previews.
 */
@Composable
fun <T> TsuyomiDirectionalAnimatedContent(
    targetState: T,
    transitionDirection: (initialState: T, targetState: T) -> TsuyomiContentDirection?,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit,
) {
    val staticMotion = LocalDisplayEnvironment.current.instantMotion || rememberSystemReducedMotion()
    if (staticMotion) {
        Box(modifier) { content(targetState) }
        return
    }
    val pageMotion = policyMotionSpec<IntOffset>(staticMotion, TsuyomiMotion.PAGE_TURN_DURATION_MS)
    AnimatedContent(
        targetState = targetState,
        modifier = modifier,
        transitionSpec = {
            when (if (staticMotion) null else transitionDirection(initialState, targetState)) {
                TsuyomiContentDirection.FORWARD -> {
                    slideIntoContainer(
                        towards = AnimatedContentTransitionScope.SlideDirection.Left,
                        animationSpec = pageMotion,
                    ) togetherWith slideOutOfContainer(
                        towards = AnimatedContentTransitionScope.SlideDirection.Left,
                        animationSpec = pageMotion,
                    )
                }
                TsuyomiContentDirection.BACKWARD -> {
                    slideIntoContainer(
                        towards = AnimatedContentTransitionScope.SlideDirection.Right,
                        animationSpec = pageMotion,
                    ) togetherWith slideOutOfContainer(
                        towards = AnimatedContentTransitionScope.SlideDirection.Right,
                        animationSpec = pageMotion,
                    )
                }
                null -> EnterTransition.None togetherWith ExitTransition.None
            }
        },
        content = { state -> content(state) },
    )
}
/** Animates a directly manipulated page from its current offset to the final bounded position. */
suspend fun animateTsuyomiPageTurn(
    from: Float,
    to: Float,
    onFrame: (Float) -> Unit,
) {
    val scale = kotlin.coroutines.coroutineContext[androidx.compose.ui.MotionDurationScale]?.scaleFactor ?: 1f
    val durationNanos = if (scale <= 0f) 0L else (TsuyomiMotion.PAGE_TURN_DURATION_MS * 1_000_000L * scale).toLong()
    if (durationNanos <= 0L || from == to) {
        onFrame(to)
        return
    }
    // Tap/key turns begin from rest; evaluate the first frame one nominal frame interval into the curve
    // so the very first animated frame already shows visible displacement.
    val leadNanos = if (from == 0f) 8_333_333L.coerceAtMost(durationNanos) else 0L
    var startNanos = Long.MIN_VALUE
    while (true) {
        val finished = androidx.compose.runtime.withFrameNanos { frameNanos ->
            if (startNanos == Long.MIN_VALUE) startNanos = frameNanos - leadNanos
            val elapsed = (frameNanos - startNanos).coerceAtLeast(0L)
            val fraction = (elapsed.toFloat() / durationNanos.toFloat()).coerceIn(0f, 1f)
            val eased = TsuyomiMotion.Easing.transform(fraction)
            onFrame(from + (to - from) * eased)
            elapsed >= durationNanos
        }
        if (finished) break
    }
}


/** Resize the same content using the shared duration, or snap when motion is disabled. */
@Composable
fun Modifier.tsuyomiAnimateContentSize(): Modifier {
    val reducedMotion = rememberSystemReducedMotion()
    return if (LocalDisplayEnvironment.current.instantMotion || reducedMotion) this else animateContentSize(
        animationSpec = tween(TsuyomiMotion.SELECTION_DURATION_MS, easing = TsuyomiMotion.Easing),
    )
}
