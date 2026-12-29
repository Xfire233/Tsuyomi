/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.shared.model.CoverCardPresentation

/**
 * Presentation configuration supplied once by the application root.
 *
 * This is deliberately a visual configuration only: core UI has no dependency on preference
 * storage and callers can supply the effective presentation from any host-owned state source.
 */
val LocalCoverCardPresentation = staticCompositionLocalOf { CoverCardPresentation.STANDARD }

/** Installs the shared card presentation for the current composition subtree. */
@Composable
fun CoverCardPresentationProvider(
    presentation: CoverCardPresentation,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalCoverCardPresentation provides presentation,
        LocalCoverGlyphs provides rememberTextMeasurer(),
        content = content,
    )
}

// Only the decorative initial is measured here. Titles remain accessible text in the card.
internal val LocalCoverGlyphs = staticCompositionLocalOf<TextMeasurer?> { null }

/** Geometry shared by book, structural-node, and drag-preview card renderers. */
@Immutable
data class CoverCardLayout(
    val presentation: CoverCardPresentation,
    val gridAspectRatio: Float,
    val artworkAspectRatio: Float,
    val leadingArtworkAspectRatio: Float,
    val usesWideTitleLane: Boolean,
)

/** Resolves fixed monochrome E-ink geometry or the selected Standard presentation. */
@Composable
fun currentCoverCardLayout(): CoverCardLayout = if (
    LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
) {
    EInkCoverCardLayout
} else {
    when (LocalCoverCardPresentation.current) {
        CoverCardPresentation.STANDARD -> StandardCoverCardLayout
        CoverCardPresentation.WIDE -> WideCoverCardLayout
    }
}

private val StandardCoverCardLayout = CoverCardLayout(
    presentation = CoverCardPresentation.STANDARD,
    gridAspectRatio = 5f / 7f,
    artworkAspectRatio = 5f / 7f,
    leadingArtworkAspectRatio = 5f / 7f,
    usesWideTitleLane = false,
)

private val WideCoverCardLayout = CoverCardLayout(
    presentation = CoverCardPresentation.WIDE,
    gridAspectRatio = 16f / 9f,
    artworkAspectRatio = 5f / 7f,
    leadingArtworkAspectRatio = 5f / 7f,
    usesWideTitleLane = true,
)

private val EInkCoverCardLayout = CoverCardLayout(
    presentation = CoverCardPresentation.STANDARD,
    gridAspectRatio = 5f / 7f,
    artworkAspectRatio = 5f / 7f,
    leadingArtworkAspectRatio = 5f / 7f,
    usesWideTitleLane = false,
)
