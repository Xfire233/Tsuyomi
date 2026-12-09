/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.ui.components.CoverImage
import org.tsuyomi.core.ui.components.hasRenderableArtwork
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerItemVisible
import org.tsuyomi.core.ui.components.TsuyomiCoverGridCard
import org.tsuyomi.core.ui.components.currentCoverCardLayout
import org.tsuyomi.core.ui.layout.DOUBLE_COMPACT_THRESHOLD_DP
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

internal fun searchGridColumns(width: Dp, fontScale: Float): Int {
    // Leave room for several scaled title glyphs after the shared metadata insets.
    val readableCellWidth = maxOf(48.dp, TsuyomiSpacing.Sm * 2 + 44.dp * fontScale)
    return if (width < DOUBLE_COMPACT_THRESHOLD_DP.dp && searchGridCellWidth(width, 3) < readableCellWidth) 2 else 3
}

internal fun searchGridCellWidth(width: Dp, columns: Int): Dp =
    ((width - TsuyomiSpacing.Md * 2 - TsuyomiSpacing.Sm * (columns - 1)) / columns).coerceAtLeast(0.dp)

internal fun bookKey(book: SourceBookSummary): String = "${book.identity.sourceId}:${book.identity.remoteBookId}"

@Composable
internal fun SearchResultRow(
    books: List<SourceBookSummary>, start: Int, columns: Int, layout: SearchLayout,
    sourceNames: Map<String, String>,
    onSelectBook: (SourceBookSummary) -> Unit, coverState: @Composable (SourceBookSummary) -> CoverUiState,
    onCoverVisibility: (SourceBookSummary, Boolean) -> Unit,
) {
    if (layout == SearchLayout.GRID) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md)
                .padding(top = if (start == 0) TsuyomiSpacing.Sm else 0.dp, bottom = TsuyomiSpacing.Sm),
            horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
        ) {
            repeat(columns) { offset ->
                val book = books.getOrNull(start + offset)
                if (book == null) {
                    Spacer(Modifier.weight(1f))
                } else key(book.identity) {
                    val sourceLabel = sourceNames.labelFor(book)
                    val description = resultDescription(book.title, sourceLabel)
                    SearchCoverVisibility(book, onCoverVisibility)
                    val resolvedCover = coverState(book)
                    TsuyomiCoverGridCard(
                        title = book.title,
                        supportingText = sourceLabel,
                        onClick = { onSelectBook(book) },
                        cover = { CoverImage(resolvedCover, Modifier.fillMaxSize()) },
                        modifier = Modifier.weight(1f).testTag("search-grid-${bookKey(book)}")
                            .semantics { contentDescription = description },
                        titleInsideCover = true,
                        showTitleOverlay = resolvedCover.hasRenderableArtwork,
                    )
                }
            }
        }
    } else {
        val book = books[start]
        val sourceLabel = sourceNames.labelFor(book)
        if (layout == SearchLayout.LIST) {
            SearchCoverVisibility(book, onCoverVisibility)
            SearchListRow(book, sourceLabel, onSelectBook, coverState(book))
        } else {
            SearchCompactRow(book, sourceLabel, onSelectBook)
        }
        HorizontalDivider()
    }
}

private fun Map<String, String>.labelFor(book: SourceBookSummary): String {
    val sourceId = book.identity.sourceId
    return this[sourceId]?.takeIf(String::isNotBlank) ?: sourceId
}

@Composable
private fun SearchCoverVisibility(book: SourceBookSummary, onCoverVisibility: (SourceBookSummary, Boolean) -> Unit) {
    // The measured pager composes off-page probes but must not acquire cover work for them.
    if (!LocalTsuyomiPagerItemVisible.current) return
    DisposableEffect(book.identity, book.coverUrl, book.canonicalUrl, book.coverPurpose) {
        onCoverVisibility(book, true)
        onDispose { onCoverVisibility(book, false) }
    }
}

@Composable
internal fun searchListCoverHeight(hasAuthor: Boolean = true): Dp {
    val typography = MaterialTheme.typography
    return with(LocalDensity.current) {
        // Round each line up separately so the final line fits even at fractional densities.
        val title = ceil(typography.titleMedium.lineHeight.toPx()) * 2
        val author = if (hasAuthor) ceil(typography.bodySmall.lineHeight.toPx()) else 0f
        val source = ceil(typography.labelMedium.lineHeight.toPx())
        (title + author + source).toDp().coerceAtLeast(96.dp)
    }
}

@Composable
private fun resultDescription(title: String, sourceLabel: String, author: String? = null): String {
    val source = stringResource(R.string.search_source_label, sourceLabel)
    return if (author == null) "$title, $source" else "$title, ${stringResource(R.string.search_author, author)}, $source"
}

@Composable
private fun SearchListRow(
    book: SourceBookSummary,
    sourceLabel: String,
    onSelectBook: (SourceBookSummary) -> Unit,
    coverState: CoverUiState,
) {
    val author = book.author?.takeIf(String::isNotBlank)
    val minimumCoverHeight = searchListCoverHeight(author != null)
    val coverAspectRatio = currentCoverCardLayout().leadingArtworkAspectRatio
    val description = resultDescription(book.title, sourceLabel, author)
    val typography = MaterialTheme.typography
    val metadataColor = MaterialTheme.colorScheme.onSurfaceVariant
    Layout(
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = description }
            .clickable(role = Role.Button) { onSelectBook(book) }
            .padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm),
        content = {
            CoverImage(coverState, Modifier.testTag("search-list-cover-${bookKey(book)}"))
            Column {
                Text(book.title, style = typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (author != null) {
                    Text(author, style = typography.bodySmall, color = metadataColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(sourceLabel, style = typography.labelMedium, color = metadataColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
    ) { measurables, constraints ->
        val (cover, metadata) = measurables
        val gap = TsuyomiSpacing.Md.roundToPx().coerceAtMost(constraints.maxWidth)
        val availableWidth = constraints.maxWidth - gap
        val maxCoverWidth = availableWidth / 2
        val baseline = constraints.constrainHeight(minimumCoverHeight.roundToPx())
        fun coverWidth(height: Int) = (height * coverAspectRatio).roundToInt().coerceAtMost(maxCoverWidth)

        // Font fallback can exceed the nominal line heights. If growing the cover narrows the
        // text, budget against the narrowest possible text lane so it still fits after wrapping.
        val height = if (metadata.minIntrinsicHeight(availableWidth - coverWidth(baseline)) <= baseline) {
            baseline
        } else {
            constraints.constrainHeight(metadata.minIntrinsicHeight(availableWidth - maxCoverWidth))
        }
        val artwork = cover.measure(Constraints.fixed(coverWidth(height), height))
        val text = metadata.measure(Constraints.fixedWidth(availableWidth - artwork.width).copy(maxHeight = height))
        layout(constraints.maxWidth, height) {
            artwork.placeRelative(0, 0)
            text.placeRelative(artwork.width + gap, (height - text.height) / 2)
        }
    }
}

@Composable
private fun SearchCompactRow(book: SourceBookSummary, sourceLabel: String, onSelectBook: (SourceBookSummary) -> Unit) {
    val author = book.author?.takeIf(String::isNotBlank)
    val description = resultDescription(book.title, sourceLabel, author)
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { contentDescription = description }
            .clickable(role = Role.Button) { onSelectBook(book) }
            .padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(book.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(
            if (author == null) sourceLabel else "$sourceLabel · $author",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
