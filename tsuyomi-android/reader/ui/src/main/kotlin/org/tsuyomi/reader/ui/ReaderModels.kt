/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.reader.ui

import androidx.compose.runtime.Immutable
import kotlin.math.roundToInt
import org.tsuyomi.core.ui.components.TsuyomiReaderThemePalette
import org.tsuyomi.core.ui.components.readerThemePaletteFor
import org.tsuyomi.reader.engine.ReaderDocumentSession

/** Chapter-local canonical characters; presentation headers, avatars and signatures have no weight. */
internal class ReaderScrollPositions(private val session: ReaderDocumentSession) {
    fun target(progress: Int) = session.chapterTarget(progress)
    fun fraction(blockIndex: Int, codePointOffset: Int) = session.chapterFraction(blockIndex, codePointOffset)

    fun position(blockIndex: Int, codePointOffset: Int): ReaderPosition {
        val progress = (fraction(blockIndex, codePointOffset) * 100).roundToInt()
        // SCROLL exposes percentages, never a fabricated top-level-post page count.
        return ReaderPosition(progress, progress + 1, 101)
    }
}

@Immutable
enum class ReaderFlow(val label: String) {
    PAGED("分页"),
    SCROLL("连续滚动"),
    DUAL("双页"),
}

@Immutable
data class ReaderPosition(
    val progress: Int,
    val page: Int,
    val pageCount: Int,
    val pageStep: Int = 1,
) {
    val selectablePageCount: Int
        get() = ((pageCount.coerceAtLeast(1) - 1) / pageStep.coerceAtLeast(1)) + 1

    fun adjacentPage(direction: Int): ReaderPosition? {
        if (direction == 0 || pageCount <= 1) return null
        val rawIndex = (page - 1) + if (direction < 0) -pageStep else pageStep
        val nextIndex = if (direction < 0 && page > 1) rawIndex.coerceAtLeast(0) else rawIndex
        if (nextIndex !in 0 until pageCount) return null
        return fromPageIndex(nextIndex, pageCount, pageStep)
    }

    companion object {
        val START = ReaderPosition(progress = 0, page = 1, pageCount = 1)

        fun fromProgress(progress: Int, pageCount: Int, pageStep: Int = 1): ReaderPosition {
            val safeCount = pageCount.coerceAtLeast(1)
            val safeProgress = progress.coerceIn(0, 100)
            val index = if (safeCount == 1) 0 else {
                (safeProgress / 100f * (safeCount - 1)).roundToInt()
            }
            return fromPageIndex(index, safeCount, pageStep)
        }
        fun fromPageIndex(index: Int, pageCount: Int, pageStep: Int = 1): ReaderPosition {
            val safeCount = pageCount.coerceAtLeast(1)
            val safeIndex = index.coerceIn(0, safeCount - 1)
            val progress = if (safeCount == 1) 0 else {
                (safeIndex * 100f / (safeCount - 1)).roundToInt()
            }
            return ReaderPosition(progress, safeIndex + 1, safeCount, pageStep.coerceAtLeast(1))
        }
    }
}

@Immutable
enum class ReaderAuxiliaryTab(val label: String) {
    CONTENTS("目录"),
    BOOKMARKS("书签"),
    SEARCH("搜索"),
}

@Immutable
enum class ReaderTheme {
    PAPER,
    SEPIA,
    WARM_GRAY,
    INK_GREEN,
    MIST_BLUE,
    BLUSH_PAPER,
    WARM_NIGHT,
    MIDNIGHT_BLUE,
    NIGHT_INK,
    BLACK,
    CUSTOM,
}

internal fun ReaderTheme.palette(): TsuyomiReaderThemePalette = readerThemePaletteFor(
    when (this) {
        ReaderTheme.PAPER -> "paper"
        ReaderTheme.SEPIA -> "sepia"
        ReaderTheme.WARM_GRAY -> "warmGray"
        ReaderTheme.INK_GREEN -> "inkGreen"
        ReaderTheme.MIST_BLUE -> "mistBlue"
        ReaderTheme.BLUSH_PAPER -> "blushPaper"
        ReaderTheme.WARM_NIGHT -> "warmNight"
        ReaderTheme.MIDNIGHT_BLUE -> "midnightBlue"
        ReaderTheme.NIGHT_INK -> "nightInk"
        ReaderTheme.BLACK -> "black"
        ReaderTheme.CUSTOM -> "custom"
    },
)

@Immutable
data class ReaderSettingsUiState(
    val fontSize: Float = 18f,
    val lineHeight: Float = 1.6f,
    val horizontalMargin: Float = 24f,
    val paragraphSpacing: Float = 12f,
    val fontFamily: String = "system",
    val fontWeight: Int = 400,
    val letterSpacing: Float = 0f,
    val firstLineIndent: Float = 0f,
    val verticalMargin: Float = 24f,
    val textAlignment: String = "start",
    val foregroundColor: String? = null,
    val backgroundColor: String? = null,
    val flow: ReaderFlow = ReaderFlow.PAGED,
    val theme: ReaderTheme = ReaderTheme.PAPER,
    val lockPortrait: Boolean = false,
    val progressVisible: Boolean = true,
    val immersive: Boolean = false,
    val keepAwake: Boolean = true,
    val volumePaging: Boolean = true,
)

sealed interface ReaderSettingsAction {
    data class FontSize(val value: Float) : ReaderSettingsAction
    data class LineHeight(val value: Float) : ReaderSettingsAction
    data class HorizontalMargin(val value: Float) : ReaderSettingsAction
    data class ParagraphSpacing(val value: Float) : ReaderSettingsAction
    data class FontFamily(val value: String) : ReaderSettingsAction
    data class FontWeight(val value: Int) : ReaderSettingsAction
    data class LetterSpacing(val value: Float) : ReaderSettingsAction
    data class FirstLineIndent(val value: Float) : ReaderSettingsAction
    data class VerticalMargin(val value: Float) : ReaderSettingsAction
    data class TextAlignment(val value: String) : ReaderSettingsAction
    data class ForegroundColor(val value: String?) : ReaderSettingsAction
    data class BackgroundColor(val value: String?) : ReaderSettingsAction
    data class Flow(val value: ReaderFlow) : ReaderSettingsAction
    data class Theme(val value: ReaderTheme) : ReaderSettingsAction
    data class LockPortrait(val value: Boolean) : ReaderSettingsAction
    data class ProgressVisible(val value: Boolean) : ReaderSettingsAction
    data class Immersive(val value: Boolean) : ReaderSettingsAction
    data class KeepAwake(val value: Boolean) : ReaderSettingsAction
    data class VolumePaging(val value: Boolean) : ReaderSettingsAction
}
