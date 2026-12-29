/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.book

import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.BorderStroke
import org.tsuyomi.core.ui.theme.TsuyomiEInkPalette
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.testTag
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.ui.components.CoverImage
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiTextField
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerMaxContentHeight
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerItemVisible
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.ui.components.rememberTsuyomiMeasuredPagerState
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextLine
import org.tsuyomi.core.ui.components.rememberTsuyomiMeasuredTextLines
import org.tsuyomi.core.ui.components.TsuyomiIconButton
import org.tsuyomi.core.ui.components.TsuyomiSplitButton
import org.tsuyomi.core.ui.components.TsuyomiSplitButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiOverflowAction
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.core.ui.components.TsuyomiTopBarAction
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.core.ui.theme.activeAccent
import org.tsuyomi.core.ui.theme.tsuyomiFocusRing
import org.tsuyomi.core.ui.theme.link

private const val DETAIL_INTRODUCTION_PREVIEW_LINES = 3
private val DetailRatingTargetSize = 36.dp
private val DetailRatingSlotWidth = 28.dp
private val DetailRatingGlyphSize = 20.dp
private val DetailTitleToggleTarget = 48.dp
private val DetailActionHeight = 48.dp

@Composable
internal fun DetailDirectoryCompletenessNote(complete: Boolean) {
    if (!complete) Text(
        text = stringResource(R.string.book_directory_incomplete),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Xs),
    )
}

@Composable
fun BookDetailTopBar(
    title: String,
    inLibrary: Boolean,
    onNavigateUp: () -> Unit,
    onCacheDetail: () -> Unit,
    onRefresh: () -> Unit,
    onRemoveFromLibrary: () -> Unit,
    remoteRemoveAvailable: Boolean = false,
    remoteMoveAvailable: Boolean = false,
    onRemoveFromRemote: () -> Unit = {},
    onMoveRemote: () -> Unit = {},
    updateChecksExcluded: Boolean = false,
    onToggleUpdateChecksExcluded: () -> Unit = {},
    directoryAvailable: Boolean = true,
    onOpenWebsite: (() -> Unit)? = null,
    cacheAvailable: Boolean = directoryAvailable,
    refreshWebsiteFavorites: TsuyomiOverflowAction? = null,
    sourceDisplayName: String? = null,
    cacheWorking: Boolean = false,
) {
    if (cacheWorking) {
        TsuyomiTopBar(title = title, onNavigateUp = onNavigateUp)
        return
    }
    val actions = buildList {
        if (cacheAvailable) add(
            TsuyomiTopBarAction(
                icon = TsuyomiIcons.Cache,
                label = stringResource(R.string.book_cache_detail),
                onClick = onCacheDetail,
            ),
        )
    }
    val overflow = buildList {
        add(TsuyomiOverflowAction(stringResource(R.string.book_refresh_detail), onRefresh))
        refreshWebsiteFavorites?.let(::add)
        if (inLibrary) {
            add(
                TsuyomiOverflowAction(
                    stringResource(R.string.book_remove_from_library),
                    onRemoveFromLibrary,
                ),
            )
        }
        if (remoteMoveAvailable) {
            add(TsuyomiOverflowAction(stringResource(R.string.book_move_remote), onMoveRemote))
        }
        if (remoteRemoveAvailable) {
            val removeRemoteLabel = sourceDisplayName?.trim()?.takeIf { it.isNotEmpty() }?.let { site ->
                stringResource(R.string.book_remove_from_remote_site, site)
            } ?: stringResource(R.string.book_remove_from_remote)
            add(TsuyomiOverflowAction(removeRemoteLabel, onRemoveFromRemote, destructive = true))
        }
        onOpenWebsite?.let { callback ->
            add(TsuyomiOverflowAction(stringResource(R.string.book_open_source_website), callback))
        }
        if (directoryAvailable) add(
            TsuyomiOverflowAction(
                label = stringResource(
                    if (updateChecksExcluded) R.string.book_resume_update_checks else R.string.book_stop_update_checks,
                ),
                onClick = onToggleUpdateChecksExcluded,
            ),
        )
    }
    TsuyomiTopBar(
        title = title,
        onNavigateUp = onNavigateUp,
        actions = actions,
        overflow = overflow,
    )
}

@Composable
internal fun DetailIdentityModule(
    detail: BookDetailContent,
    coverState: CoverUiState,
    localState: DetailLocalState,
    onSetRating: (Int?) -> Unit,
    onSearchAuthor: ((String) -> Unit)?,
    onAddToLibrary: () -> Unit,
    onRequestRemoveFromLibrary: () -> Unit,
    primaryActionEnabled: Boolean,
    onOpenDestinations: () -> Unit,
    destinationMenuExpanded: Boolean,
    onDestinationMenuExpandedChange: (Boolean) -> Unit,
    destinationMenuItemCount: Int,
    destinationMenuItemKey: (Int) -> String,
    destinationMenuItemContent: @Composable ColumnScope.(Int, dismissMenu: () -> Unit) -> Unit,
) {
    var titleExpanded by rememberSaveable(detail.identity, detail.title) { mutableStateOf(false) }
    // Recompose the fit/continuation owner before a child can measure the expanded title.
    val expandedTitle = titleExpanded
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val viewportHeight = LocalTsuyomiPagerMaxContentHeight.current
    val continuationState = if (eInk && viewportHeight != null) rememberTsuyomiMeasuredPagerState() else null
    val toggleTitle: () -> Unit = {
        titleExpanded = !titleExpanded
        continuationState?.moveToAnchor(if (titleExpanded) "identity:title" else "identity:header")
    }
    val density = LocalDensity.current
    val showUnresolvedCoverBadge = localState.reconciliation == "UNRESOLVED" &&
        localState.reconciliationOperation?.uppercase() != "ADD"
    val identityModifier = Modifier.fillMaxWidth().padding(
        start = TsuyomiSpacing.Md, top = TsuyomiSpacing.Md,
        end = TsuyomiSpacing.Md, bottom = TsuyomiSpacing.Xs,
    )
    val coverContent: @Composable () -> Unit = {
        CoverImage(
            state = coverState,
            modifier = Modifier.testTag("detail-cover"),
            unresolvedBadge = showUnresolvedCoverBadge,
            unresolvedDescription = if (showUnresolvedCoverBadge) {
                stringResource(
                    when (localState.reconciliationOperation?.uppercase()) {
                        "ADD" -> R.string.book_unresolved_add_marker_description
                        "MOVE" -> R.string.book_unresolved_move_marker_description
                        "REMOVE" -> R.string.book_unresolved_remove_marker_description
                        else -> R.string.book_unresolved_marker_description
                    },
                )
            } else null,
        )
    }
    val libraryAction: @Composable (Boolean) -> Unit = { showMenu ->
        DetailLibraryStateButton(
            inLibrary = localState.inLibrary,
            onAddToLibrary = onAddToLibrary,
            onRequestRemoveFromLibrary = onRequestRemoveFromLibrary,
            primaryActionEnabled = primaryActionEnabled,
            onOpenDestinations = onOpenDestinations,
            destinationMenuExpanded = showMenu,
            onDestinationMenuExpandedChange = onDestinationMenuExpandedChange,
            destinationMenuItemCount = destinationMenuItemCount,
            destinationMenuItemKey = destinationMenuItemKey,
            destinationMenuItemContent = destinationMenuItemContent,
        )
    }
    var titleLineCount by remember(detail.title) { androidx.compose.runtime.mutableIntStateOf(1) }
    val identityLayout: @Composable (Boolean, Boolean, Modifier) -> Unit = { includeActions, showMenu, layoutModifier ->
        val metaUnderCoverState = !eInk && includeActions && titleLineCount >= 3
        Layout(
            modifier = layoutModifier,
            content = {
                coverContent()
                Box(Modifier.fillMaxWidth().testTag("detail-title-block")) {
                    DetailTitle(
                        titleText = detail.title,
                        expanded = expandedTitle,
                        onToggleExpanded = toggleTitle,
                        onDismissPopup = { titleExpanded = false },
                        onLineCountChanged = { count -> if (titleLineCount != count) titleLineCount = count },
                    )
                }
                DetailAuthor(detail.author, onSearchAuthor)
                DetailSourceMetadata(detail.status, detail.lastUpdatedDate, compact = metaUnderCoverState)
                if (includeActions) {
                    DetailRatingControl(localState, onSetRating)
                    libraryAction(showMenu)
                }
            },
        ) { measurables, constraints ->
            val width = constraints.maxWidth
            val cover = measurables[0].measure(Constraints.fixed(135.dp.roundToPx(), 189.dp.roundToPx()))
            val textX = cover.width + TsuyomiSpacing.Md.roundToPx()
            val textWidth = (width - textX).coerceAtLeast(0)
            val title = measurables[1].measure(Constraints.fixedWidth(textWidth))
            val author = measurables[2].measure(Constraints.fixedWidth(textWidth))
            val titleThreeLinesThreshold = (25.sp.toPx() * 2.5f).toInt()
            val metaUnderCover = !eInk && includeActions && (titleLineCount >= 3 || title.height >= titleThreeLinesThreshold)
            val metadata = measurables[3].measure(Constraints.fixedWidth(if (metaUnderCover) cover.width else textWidth))
            if (!includeActions) {
                return@Layout layout(width, maxOf(cover.height, title.height + author.height + metadata.height)) {
                    cover.placeRelative(0, 0)
                    title.placeRelative(textX, 0)
                    author.placeRelative(textX, title.height)
                    metadata.placeRelative(textX, title.height + author.height)
                }
            }
            val horizontalGap = TsuyomiSpacing.Xs.roundToPx()
            val fallbackGap = TsuyomiSpacing.Sm.roundToPx()
            val metaGapBelowCover = 6.dp.roundToPx()
            val ratingFrameHeight = (if (eInk) 48.dp else DetailRatingTargetSize).roundToPx()
            val splitHeight = DetailActionHeight.roundToPx()
            val ratingMinimum = measurables[4].maxIntrinsicWidth(ratingFrameHeight)
            val splitMinimum = measurables[5].maxIntrinsicWidth(splitHeight)

            // Compensate vertical glyph whitespace inside text line boxes and the 36dp star touch box
            // so optical spacing around the 5-star row stays balanced against both metadata and split button.
            val textTopInset = if (eInk) 0 else 2.dp.roundToPx()
            val textBottomInset = if (eInk) 0 else 3.dp.roundToPx()
            val starGlyphVisualPx = if (eInk) 20.dp.roundToPx() else 16.4.dp.roundToPx()
            val starInset = ((ratingFrameHeight - starGlyphVisualPx) / 2).coerceAtLeast(0)

            val hasTitle = title.height > 0
            val hasAuthor = author.height > 0
            val hasMeta = metadata.height > 0
            val rightHasMeta = hasMeta && !metaUnderCover

            val optTitle = (title.height - textTopInset - textBottomInset).coerceAtLeast(0)
            val optAuthor = if (hasAuthor) (author.height - textTopInset - textBottomInset).coerceAtLeast(0) else 0
            val optMeta = if (rightHasMeta) (metadata.height - textTopInset - textBottomInset).coerceAtLeast(0) else 0
            val optStar = starGlyphVisualPx
            val opticalSum = optTitle + optAuthor + optMeta + optStar + splitHeight
            val minGapTitleAuthor = if (hasTitle && hasAuthor) 6.dp.roundToPx() else 0
            val minGapAuthorMeta = if (hasAuthor && rightHasMeta) 4.dp.roundToPx() else 0
            val minGapStar = 8.dp.roundToPx()
            val minRightHeight = textTopInset + opticalSum + minGapTitleAuthor + minGapAuthorMeta + minGapStar * 2
            val leftHeight = cover.height + if (metaUnderCover && hasMeta) metaGapBelowCover + metadata.height else 0
            val sidePlacement = textWidth >= maxOf(ratingMinimum, splitMinimum) &&
                (minRightHeight <= leftHeight || fontScale <= 1f)
            val fallbackHorizontal = !sidePlacement && width >= ratingMinimum + horizontalGap + splitMinimum
            val ratingWidth = if (sidePlacement || fallbackHorizontal) ratingMinimum else width
            val splitWidth = splitMinimum.coerceAtMost(width)
            val rating = measurables[4].measure(Constraints.fixed(ratingWidth, ratingFrameHeight))
            val split = measurables[5].measure(Constraints.fixed(splitWidth, splitHeight))

            if (sidePlacement) {
                val columnHeight = maxOf(leftHeight, minRightHeight)
                val remaining = (columnHeight - textTopInset - opticalSum).coerceAtLeast(0)
                val wTitleAuthor = if (hasTitle && hasAuthor) (if (metaUnderCover) 0.72f else 0.65f) else 0f
                val wAuthorMeta = if (rightHasMeta && (hasAuthor || hasTitle)) 0.35f else 0f
                val wAboveStar = 1.0f
                val wBelowStar = 1.0f
                val wTotal = wTitleAuthor + wAuthorMeta + wAboveStar + wBelowStar
                val gapTitleAuthor = (remaining * (wTitleAuthor / wTotal)).toInt()
                val gapAuthorMeta = (remaining * (wAuthorMeta / wTotal)).toInt()
                val starRoom = remaining - gapTitleAuthor - gapAuthorMeta
                val gapBelowStar = starRoom / 2
                val gapAboveStar = starRoom - gapBelowStar

                var opticalCursor = textTopInset
                val titleY = opticalCursor - textTopInset
                opticalCursor += optTitle
                val authorY = if (hasAuthor) {
                    opticalCursor += gapTitleAuthor
                    val y = opticalCursor - textTopInset
                    opticalCursor += optAuthor
                    y
                } else 0
                val metaY = if (rightHasMeta) {
                    opticalCursor += gapAuthorMeta
                    val y = opticalCursor - textTopInset
                    opticalCursor += optMeta
                    y
                } else cover.height + metaGapBelowCover
                opticalCursor += gapAboveStar
                val ratingY = opticalCursor - starInset
                val splitY = columnHeight - split.height
                val metaX = if (metaUnderCover) 0 else textX
                layout(width, columnHeight) {
                    cover.placeRelative(0, 0)
                    title.placeRelative(textX, titleY)
                    if (hasAuthor) author.placeRelative(textX, authorY)
                    if (hasMeta) metadata.placeRelative(metaX, metaY)
                    rating.placeRelative(textX, ratingY)
                    split.placeRelative(textX, splitY)
                }
            } else {
                val titleY = 0
                val authorY = titleY + title.height
                val metadataY = authorY + author.height
                val identityBottom = metadataY + metadata.height
                val actionY = maxOf(cover.height, identityBottom) + fallbackGap
                val ratingX = 0
                val splitX = if (fallbackHorizontal) rating.width + horizontalGap else 0
                val ratingY = if (fallbackHorizontal) actionY + (split.height - rating.height) / 2 else actionY
                val splitY = if (fallbackHorizontal) actionY else actionY + rating.height + fallbackGap
                layout(width, maxOf(cover.height, identityBottom, ratingY + rating.height, splitY + split.height)) {
                    cover.placeRelative(0, 0)
                    title.placeRelative(textX, titleY)
                    author.placeRelative(textX, authorY)
                    metadata.placeRelative(textX, metadataY)
                    rating.placeRelative(ratingX, ratingY)
                    split.placeRelative(splitX, splitY)
                }
            }
        }
    }
    if (!eInk || viewportHeight == null) {
        identityLayout(true, destinationMenuExpanded, identityModifier.testTag("detail-identity-module"))
        return
    }
    val viewportHeightPx = with(density) { viewportHeight.roundToPx() }
    SubcomposeLayout(Modifier.fillMaxWidth().testTag("detail-identity-module")) { constraints ->
        // CoverImage only renders the supplied state; these probes never acquire a cover.
        // A probe must not open a destination popup, even while its real action is visible.
        val whole = subcompose("identity:whole-probe") {
            CompositionLocalProvider(LocalTsuyomiPagerItemVisible provides false) {
                Box(Modifier.clearAndSetSemantics {}) {
                    identityLayout(true, false, identityModifier)
                }
            }
        }.single().measure(constraints.copy(minHeight = 0))
        val visible = if (whole.height <= viewportHeightPx) {
            subcompose("identity:whole") {
                identityLayout(true, destinationMenuExpanded, identityModifier.testTag("detail-identity-visible"))
            }.single().measure(constraints.copy(minHeight = 0))
        } else {
            val header = subcompose("identity:header-probe") {
                CompositionLocalProvider(LocalTsuyomiPagerItemVisible provides false) {
                    Box(Modifier.clearAndSetSemantics {}) {
                        identityLayout(false, false, identityModifier)
                    }
                }
            }.single().measure(constraints.copy(minHeight = 0))
            val headerFits = header.height <= viewportHeightPx
            subcompose("identity:continuation") {
                TsuyomiMeasuredPager(
                    itemCount = if (headerFits) 3 else 6,
                    state = requireNotNull(continuationState),
                    itemKey = { index -> if (headerFits) when (index) {
                        0 -> "identity:header"
                        1 -> "identity:rating"
                        else -> "identity:library"
                    } else when (index) {
                        0 -> "identity:cover"
                        1 -> "identity:title"
                        2 -> "identity:author"
                        3 -> "identity:metadata"
                        4 -> "identity:rating"
                        else -> "identity:library"
                    } },
                    modifier = identityModifier.testTag("detail-identity-visible"),
                    fillViewport = false,
                    verticalSpacing = TsuyomiSpacing.Sm,
                    itemContent = { index ->
                        if (headerFits) when (index) {
                            0 -> identityLayout(false, false, Modifier.fillMaxWidth())
                            1 -> Box(Modifier.heightIn(min = 48.dp)) { DetailRatingControl(localState, onSetRating) }
                            else -> libraryAction(destinationMenuExpanded && LocalTsuyomiPagerItemVisible.current)
                        } else when (index) {
                            0 -> Box(Modifier.size(135.dp, 189.dp)) { coverContent() }
                            1 -> Box(Modifier.fillMaxWidth().testTag("detail-title-block")) {
                                DetailTitle(detail.title, expandedTitle, pageExpanded = true, onToggleExpanded = toggleTitle)
                            }
                            2 -> DetailAuthor(detail.author, onSearchAuthor, pageContent = true)
                            3 -> DetailSourceMetadata(detail.status, detail.lastUpdatedDate, pageContent = true)
                            4 -> Box(Modifier.heightIn(min = 48.dp)) { DetailRatingControl(localState, onSetRating) }
                            else -> libraryAction(destinationMenuExpanded && LocalTsuyomiPagerItemVisible.current)
                        }
                    },
                )
            }.single().measure(constraints.copy(minHeight = 0))
        }
        layout(visible.width, visible.height) { visible.placeRelative(0, 0) }
    }
}

@Composable
private fun DetailAuthor(author: String?, onSearchAuthor: ((String) -> Unit)?, pageContent: Boolean = false) {
    val metadataStyle = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp)
    val metadataLineHeight = with(LocalDensity.current) { metadataStyle.lineHeight.toDp() }
    Box(Modifier.fillMaxWidth().testTag("detail-author-row")) {
        author?.takeIf(String::isNotBlank)?.let { value ->
            val modifier = Modifier.heightIn(min = metadataLineHeight).testTag("detail-author")
            if (pageContent && onSearchAuthor == null) {
                TsuyomiMeasuredTextPager(value, modifier = modifier, style = metadataStyle, fillViewport = false, alwaysShowPageControls = false)
            } else if (pageContent) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val lines = rememberTsuyomiMeasuredTextLines(
                        value, (maxWidth - TsuyomiSpacing.Lg * 2).coerceAtLeast(1.dp), MaterialTheme.typography.labelLarge,
                    )
                    TsuyomiMeasuredPager(
                        itemCount = lines.size,
                        itemKey = { "author:line:$it" },
                        fillViewport = false,
                        itemContent = { index ->
                            TsuyomiButton(
                                text = lines[index].content,
                                onClick = { onSearchAuthor?.invoke(value) },
                                modifier = Modifier.testTag("detail-author"),
                                style = TsuyomiButtonStyle.TEXT,
                            )
                        },
                    )
                }
            } else if (onSearchAuthor == null) {
                Text(value, modifier = modifier, style = metadataStyle)
            } else if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
                TsuyomiButton(
                    text = value,
                    onClick = { onSearchAuthor(value) },
                    modifier = Modifier.testTag("detail-author"),
                    style = TsuyomiButtonStyle.TEXT,
                )
            } else {
                val linkStyles = TextLinkStyles(
                    style = SpanStyle(
                        color = MaterialTheme.colorScheme.link,
                        textDecoration = TextDecoration.Underline,
                    ),
                )
                val searchLabel = stringResource(R.string.book_search_author, value)
                Text(
                    text = buildAnnotatedString {
                        withLink(LinkAnnotation.Clickable(searchLabel, linkStyles) { onSearchAuthor(value) }) {
                            append(value)
                        }
                    },
                    modifier = modifier,
                    style = metadataStyle,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailSourceMetadata(
    status: String?,
    lastUpdatedDate: String?,
    pageContent: Boolean = false,
    compact: Boolean = false,
) {
    val metadataStyle = if (compact) {
        MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp, lineHeight = 16.sp)
    } else {
        MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp)
    }
    val metadataLineHeight = with(LocalDensity.current) { metadataStyle.lineHeight.toDp() }
    if (pageContent) {
        val publicationStatus = status?.trim()?.takeIf(String::isNotEmpty)
        val updatedLabel = lastUpdatedDate?.let { stringResource(R.string.book_last_updated, it) }
        val count = (if (publicationStatus != null) 1 else 0) + (if (updatedLabel != null) 1 else 0)
        TsuyomiMeasuredPager(
            itemCount = count,
            itemKey = { index -> if (publicationStatus != null && index == 0) "metadata:status" else "metadata:updated" },
            modifier = Modifier.fillMaxWidth().testTag("detail-metadata-row"),
            fillViewport = false,
            verticalSpacing = TsuyomiSpacing.Xs,
            itemContent = { index ->
                val isStatus = publicationStatus != null && index == 0
                TsuyomiMeasuredTextPager(
                    text = if (isStatus) requireNotNull(publicationStatus) else requireNotNull(updatedLabel),
                    modifier = Modifier.fillMaxWidth().testTag(if (isStatus) "detail-publication-status" else "detail-last-updated"),
                    style = metadataStyle.copy(color = MaterialTheme.colorScheme.onSurfaceVariant),
                    fillViewport = false,
                    alwaysShowPageControls = false,
                )
            },
        )
        return
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth().testTag("detail-metadata-row"),
        horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Xs),
        verticalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Xs),
    ) {
        status?.trim()?.takeIf(String::isNotEmpty)?.let { value ->
            Text(
                text = value,
                modifier = Modifier.heightIn(min = metadataLineHeight).testTag("detail-publication-status"),
                style = metadataStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        lastUpdatedDate?.let { date ->
            Text(
                text = stringResource(R.string.book_last_updated, date),
                modifier = Modifier.heightIn(min = metadataLineHeight).testTag("detail-last-updated"),
                style = metadataStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DetailTitle(
    titleText: String,
    expanded: Boolean,
    pageExpanded: Boolean = false,
    onToggleExpanded: () -> Unit,
    onDismissPopup: () -> Unit = {},
    onLineCountChanged: (Int) -> Unit = {},
) {
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    var collapsedOverflows by remember(titleText) { mutableStateOf(false) }
    var lastDismissUptimeMs by remember(titleText) { androidx.compose.runtime.mutableLongStateOf(0L) }
    val titleStyle = MaterialTheme.typography.titleLarge.copy(lineHeight = if (eInk) 27.sp else 25.sp)
    val actionLabel = stringResource(if (expanded) R.string.book_collapse_full_title else R.string.book_expand_full_title)
    val expansionState = stringResource(if (expanded) R.string.book_title_expanded else R.string.book_title_collapsed)
    val density = LocalDensity.current
    val popupPositionProvider = remember(density) {
        val gapPx = with(density) { 4.dp.roundToPx() }
        val edgePx = with(density) { 16.dp.roundToPx() }
        val topSafePx = with(density) { 40.dp.roundToPx() }
        object : androidx.compose.ui.window.PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: androidx.compose.ui.unit.IntRect,
                windowSize: androidx.compose.ui.unit.IntSize,
                layoutDirection: androidx.compose.ui.unit.LayoutDirection,
                popupContentSize: androidx.compose.ui.unit.IntSize,
            ): androidx.compose.ui.unit.IntOffset {
                val preferredX = anchorBounds.left - gapPx - popupContentSize.width
                val maxX = (windowSize.width - edgePx - popupContentSize.width).coerceAtLeast(edgePx)
                val x = preferredX.coerceIn(edgePx, maxX)
                val preferredY = anchorBounds.bottom - popupContentSize.height
                val maxY = (anchorBounds.bottom - popupContentSize.height).coerceAtLeast(topSafePx)
                val y = preferredY.coerceIn(topSafePx, maxY)
                return androidx.compose.ui.unit.IntOffset(x, y)
            }
        }
    }
    Box(Modifier.fillMaxWidth()) {
        if (eInk) {
            val showToggle = collapsedOverflows || expanded
            val iconSize = with(density) { titleStyle.fontSize.toDp() }
            if (expanded && pageExpanded) {
                TsuyomiMeasuredTextPager(
                    text = titleText,
                    modifier = Modifier.fillMaxWidth().heightIn(min = DetailTitleToggleTarget)
                        .padding(end = DetailTitleToggleTarget).testTag("detail-title-flow"),
                    style = titleStyle,
                    fillViewport = false,
                    alwaysShowPageControls = false,
                )
            } else {
                Text(
                    text = titleText,
                    modifier = Modifier.fillMaxWidth()
                        .padding(end = if (showToggle) DetailTitleToggleTarget else 0.dp)
                        .testTag("detail-title-flow"),
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { result ->
                        if (!expanded) collapsedOverflows = result.hasVisualOverflow
                    },
                    style = titleStyle,
                )
            }
            if (showToggle) {
                Box(
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .size(DetailTitleToggleTarget)
                        .semantics { stateDescription = expansionState }
                        .clickable(role = Role.Button, onClick = onToggleExpanded)
                        .testTag("detail-title-overflow"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = TsuyomiIcons.Info,
                        contentDescription = actionLabel,
                        modifier = Modifier.size(iconSize),
                    )
                }
            }
        } else {
            Text(
                text = titleText,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = if (collapsedOverflows) 28.dp else 0.dp)
                    .testTag("detail-title-flow"),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { result ->
                    collapsedOverflows = result.hasVisualOverflow
                    onLineCountChanged(result.lineCount)
                },
                style = titleStyle,
            )
            if (collapsedOverflows) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(width = 28.dp, height = 26.dp)
                        .semantics { stateDescription = expansionState }
                        .clickable(
                            role = Role.Button,
                            onClickLabel = actionLabel,
                        ) {
                            val now = android.os.SystemClock.uptimeMillis()
                            if (now - lastDismissUptimeMs > 200L) onToggleExpanded()
                        }
                        .testTag("detail-title-overflow"),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Icon(
                        imageVector = TsuyomiIcons.Info,
                        contentDescription = actionLabel,
                        modifier = Modifier.size(20.dp),
                        tint = if (expanded) MaterialTheme.colorScheme.activeAccent
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (expanded) {
                        val windowWidth = with(LocalDensity.current) {
                            androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.toDp()
                        }
                        val popupWidth = (windowWidth - 48.dp).coerceIn(220.dp, 366.dp)
                        androidx.compose.ui.window.Popup(
                            popupPositionProvider = popupPositionProvider,
                            onDismissRequest = {
                                lastDismissUptimeMs = android.os.SystemClock.uptimeMillis()
                                onDismissPopup()
                            },
                            properties = androidx.compose.ui.window.PopupProperties(
                                focusable = false,
                                dismissOnClickOutside = true,
                                dismissOnBackPress = false,
                            ),
                        ) {
                            var revealed by remember(titleText) { mutableStateOf(false) }
                            androidx.compose.runtime.LaunchedEffect(titleText) { revealed = true }
                            Box(
                                modifier = Modifier.width(popupWidth),
                                contentAlignment = Alignment.BottomEnd,
                            ) {
                                org.tsuyomi.core.ui.components.TsuyomiVisibility(
                                    visible = revealed,
                                    enterFrom = org.tsuyomi.core.ui.components.TsuyomiVisibilityEdge.END,
                                ) {
                                    Surface(
                                        modifier = Modifier
                                            .width(popupWidth)
                                            .heightIn(max = 180.dp)
                                            .testTag("detail-title-popup"),
                                        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                        shadowElevation = 8.dp,
                                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                                    ) {
                                        Text(
                                            text = titleText,
                                            modifier = Modifier
                                                .verticalScroll(rememberScrollState())
                                                .padding(horizontal = 14.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.titleMedium.copy(lineHeight = 23.sp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailRatingControl(localState: DetailLocalState, onSetRating: (Int?) -> Unit) {
    Row(
        modifier = Modifier.testTag("detail-rating-row"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.height(DetailRatingTargetSize)
                .padding(end = TsuyomiSpacing.Xs)
                .offset(x = -TsuyomiSpacing.Xs)
                .testTag("detail-rating-band"),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
            repeat(5) { index ->
                val value = index + 1
                val selected = value <= (localState.rating ?: 0)
                TsuyomiIconButton(
                    imageVector = if (selected) TsuyomiIcons.Star else TsuyomiIcons.StarOutline,
                    contentDescription = stringResource(R.string.book_rating_description, value),
                    onClick = { onSetRating(if (localState.rating == value) null else value) },
                    enabled = localState.inLibrary,
                    iconModifier = Modifier.size(DetailRatingGlyphSize).testTag("detail-rating-star-$value-glyph"),
                    iconTint = when {
                        !localState.inLibrary -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        selected && !eInk -> MaterialTheme.colorScheme.activeAccent
                        selected -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.width(DetailRatingSlotWidth).height(DetailRatingTargetSize)
                        .semantics { this.selected = selected }
                        .testTag("detail-rating-star-$value-touch"),
                )
            }
        }
    }
}

@Composable
internal fun DetailLibraryStateButton(
    inLibrary: Boolean,
    onAddToLibrary: () -> Unit,
    onRequestRemoveFromLibrary: () -> Unit,
    onOpenDestinations: () -> Unit,
    primaryActionEnabled: Boolean,
    destinationMenuExpanded: Boolean,
    onDestinationMenuExpandedChange: (Boolean) -> Unit,
    destinationMenuItemCount: Int,
    destinationMenuItemKey: (Int) -> String,
    destinationMenuItemContent: @Composable ColumnScope.(Int, dismissMenu: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = stringResource(if (inLibrary) R.string.book_in_library else R.string.book_not_in_library)
    TsuyomiSplitButton(
        text = stringResource(if (inLibrary) R.string.book_in_library else R.string.book_add_to_library),
        trailingIcon = TsuyomiIcons.Disclosure,
        trailingDescription = "更多加入选项",
        onLeadingClick = if (inLibrary) onRequestRemoveFromLibrary else onAddToLibrary,
        onMenuOpen = onOpenDestinations,
        menuExpanded = destinationMenuExpanded,
        onMenuExpandedChange = onDestinationMenuExpandedChange,
        leadingEnabled = primaryActionEnabled,
        style = if (inLibrary) TsuyomiSplitButtonStyle.TONAL else TsuyomiSplitButtonStyle.OUTLINED,
        leadingIcon = null,
        modifier = modifier
            .semantics {
                selected = inLibrary
                stateDescription = state
            }
            .testTag("detail-library-action"),
        menuItemCount = destinationMenuItemCount,
        menuItemKey = destinationMenuItemKey,
        menuItemContent = destinationMenuItemContent,
    )
}


@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun DetailTagActionsModule(
    tags: List<String>,
    enabled: Boolean,
    mutation: DetailMutationStatus? = null,
    tagEditorOpen: Boolean,
    tagDraft: String,
    onOpenTagEditor: () -> Unit,
    onTagDraftChange: (String) -> Unit,
    onDismissTagEditor: () -> Unit,
    onConfirmTag: () -> Unit,
    sourceSearchTags: Set<String> = emptySet(),
    onSearchTag: ((String) -> Unit)? = null,
) {
    val addTagMutation = mutation?.takeIf { it.operation == DetailMutationOperation.ADD_TAG }
    val addTagWorking = addTagMutation?.phase == DetailMutationPhase.WORKING
    val addTagError = addTagMutation?.takeIf { it.phase == DetailMutationPhase.ERROR }

    val addTagLabel = stringResource(R.string.book_add_tag)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = TsuyomiSpacing.Xs)
            .testTag("detail-tag-surface"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(start = TsuyomiSpacing.Md, end = TsuyomiSpacing.Xs)
                .testTag("detail-tag-header"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = TsuyomiIcons.Tag,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.book_tags),
                modifier = Modifier.weight(1f).padding(start = TsuyomiSpacing.Sm).testTag("detail-tag-title"),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            TsuyomiIconButton(
                imageVector = TsuyomiIcons.Add,
                contentDescription = addTagLabel,
                onClick = onOpenTagEditor,
                enabled = enabled && !addTagWorking,
                iconModifier = Modifier
                    .size(24.dp)
                    .testTag("detail-add-tag-glyph"),
                modifier = Modifier.size(48.dp).testTag("detail-add-tag"),
                iconTint = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (tags.isNotEmpty()) {
            val hasClickableTags = onSearchTag != null && tags.any { it in sourceSearchTags }
            JustifiedTagFlow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = TsuyomiSpacing.Md)
                    .testTag("detail-tag-module"),
                minHorizontalGap = TsuyomiSpacing.Sm,
                verticalGap = if (hasClickableTags) 0.dp else TsuyomiSpacing.Sm,
            ) {
                tags.forEach { tag ->
                    DetailTagLabel(tag, onSearchTag?.takeIf { tag in sourceSearchTags }?.let { callback -> { callback(tag) } })
                }
            }
        }
    }
    if (tagEditorOpen) {
        TsuyomiDialog(
            onDismissRequest = { if (!addTagWorking) onDismissTagEditor() },
            title = stringResource(R.string.book_add_tag),
            body = {
                TsuyomiTextField(
                    value = tagDraft,
                    onValueChange = { onTagDraftChange(it.take(64)) },
                    label = stringResource(R.string.book_tag_name),
                    enabled = !addTagWorking,
                    isError = addTagError != null,
                    supportingText = addTagError?.let { mutationMessage(it) },
                    singleLine = true,
                    modifier = Modifier.testTag("detail-add-tag-input"),
                )
            },
            confirmLabel = stringResource(R.string.book_add_tag_confirm),
            onConfirm = onConfirmTag,
            confirmEnabled = tagDraft.isNotBlank() && !addTagWorking,
            dismissLabel = stringResource(R.string.book_cancel),
        )
    }
}

/**
 * Resolves one horizontal gap for the whole tag block, then places every row with it.
 *
 * The block is packed at the minimum gap to find the smallest achievable row count.
 * A row can then be *distributed* across the full inner width only while it holds
 * at least two tags and a gap no wider than its own narrowest chip remains
 * available, so the cap is derived from that narrowest chip rather than fixed:
 * a gap wider than a whole chip reads as two detached columns instead of one tag
 * group. Within that bound the largest gap preserving the row count is chosen, so
 * the tags are as far apart as they can be without pushing one onto a further row.
 *
 * Rows that can be distributed use the resolved gap and reach both inner edges;
 * rows that cannot (a single tag, or too little remaining width) keep a compact
 * default gap and stay on the leading edge. The whole block shares one gap
 * whenever it can be distributed, so adjacent rows never show different spacing.
 */
@Composable
private fun JustifiedTagFlow(
    minHorizontalGap: androidx.compose.ui.unit.Dp,
    verticalGap: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val minGapPx = with(LocalDensity.current) { minHorizontalGap.roundToPx() }
    val vGapPx = with(LocalDensity.current) { verticalGap.roundToPx() }
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val placeables = measurables.map { it.measure(Constraints(maxWidth = constraints.maxWidth)) }

        fun pack(gap: Int): List<List<androidx.compose.ui.layout.Placeable>> {
            val rows = mutableListOf<MutableList<androidx.compose.ui.layout.Placeable>>()
            var rowWidth = 0
            placeables.forEach { placeable ->
                val needed = if (rows.isEmpty() || rows.last().isEmpty()) placeable.width else placeable.width + gap
                if (rows.isEmpty() || rowWidth + needed > constraints.maxWidth) {
                    rows += mutableListOf(placeable)
                    rowWidth = placeable.width
                } else {
                    rows.last() += placeable
                    rowWidth += needed
                }
            }
            return rows
        }

        // Rows must be packed at the very gap they will be placed with. Packing at a
        // smaller gap than the one used for placement lets a row that only just fitted
        // overflow once the wider gap is applied, and because the wrap decision was
        // already taken at the smaller gap the row never wraps: the tags run past the
        // region edge. minHorizontalGap is the smallest spacing any multi-tag row shows,
        // so it is both the packing gap and the gap a non-justified row keeps. Using a
        // larger default gap here would silently reduce how many tags fit per row - the
        // row capacity and the default spacing are the same decision, not two.
        val rows = pack(minGapPx)
        // Packing starts a new row only when the next tag no longer fits, so every row but
        // the last is full by construction. Those full rows share ONE justified gap: the
        // smallest capacity any of them can absorb, so none overflows and none drifts
        // against its neighbours. Two rows sharing a start edge diverge by the gap
        // difference at every tag, which is visible by the fourth tag, so a per-row gap is
        // not an option. When the full rows have equal content width - identical tags
        // wrapping - that shared gap also fills each of them to the trailing edge, so
        // justification and column alignment hold together rather than competing.
        val justifiedGap = rows.dropLast(1)
            .filter { it.size > 1 }
            .minOfOrNull { row -> (constraints.maxWidth - row.sumOf { it.width }) / (row.size - 1) }
            ?.coerceAtLeast(minGapPx)
        // The trailing row lines up with the justified rows when it can afford their gap.
        // When nothing justified - or it cannot afford the shared gap - it keeps the
        // minimum gap, which is what a sparse block should show.
        val trailingRow = rows.lastOrNull()
        val trailingAdoptsJustified = justifiedGap != null && trailingRow != null &&
            trailingRow.size > 1 &&
            (constraints.maxWidth - trailingRow.sumOf { it.width }) / (trailingRow.size - 1) >=
            justifiedGap
        // Reached only when the block has more than one row; a single row never justifies.
        val fullRowGap = justifiedGap ?: minGapPx
        val rowHeights = rows.map { row -> row.maxOf { it.height } }
        val totalHeight = rowHeights.sum() + vGapPx * (rows.size - 1).coerceAtLeast(0)
        // An empty tag list produces no rows; the block then contributes only padding,
        // and an inverted constraint range must not throw during measure.
        val height = totalHeight.coerceAtLeast(constraints.minHeight).coerceAtMost(constraints.maxHeight)
        layout(constraints.maxWidth, height) {
            var y = 0
            rows.forEachIndexed { rowIndex, row ->
                val gap = when {
                    // A lone tag occupies its row alone, so there is no gap to place.
                    row.size <= 1 -> 0
                    rowIndex < rows.lastIndex -> fullRowGap
                    trailingAdoptsJustified -> justifiedGap
                    else -> minGapPx
                }
                var x = 0
                row.forEach { placeable ->
                    placeable.placeRelative(x, y + (rowHeights[rowIndex] - placeable.height) / 2)
                    x += placeable.width + gap
                }
                y += rowHeights[rowIndex] + vGapPx
            }
        }
    }
}

@Composable
internal fun DetailTagLabel(text: String, onClick: (() -> Unit)? = null) {
    val eink = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val interaction = if (onClick == null) Modifier else {
        val source = remember { MutableInteractionSource() }
        val focused by source.collectIsFocusedAsState()
        Modifier.then(if (eink) Modifier.widthIn(min = 48.dp) else Modifier)
            .tsuyomiFocusRing(MaterialTheme.shapes.small, focused, MaterialTheme.colorScheme.primary)
            .clickable(interactionSource = source, indication = if (eink) null else LocalIndication.current,
                role = Role.Button, onClickLabel = stringResource(R.string.book_search_source_tag, text), onClick = onClick)
    }
    val visualShape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier.heightIn(min = if (onClick != null) 40.dp else 32.dp)
            .then(interaction),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.heightIn(min = 32.dp).testTag("detail-tag-label"),
            shape = visualShape,
            color = if (eink) TsuyomiEInkPalette.Paper else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (eink) TsuyomiEInkPalette.Ink else MaterialTheme.colorScheme.onSurfaceVariant,
            border = if (eink) BorderStroke(1.dp, TsuyomiEInkPalette.Ink) else null,
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(text, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
internal fun DetailIntroductionModule(description: String) {
    var expanded by rememberSaveable(description) { mutableStateOf(false) }
    var overflows by remember(description) { mutableStateOf(false) }
    if (expanded && LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
        BoxWithConstraints(Modifier.fillMaxWidth().testTag("detail-introduction-module")) {
            val textStart = TsuyomiSpacing.Md + 20.dp + TsuyomiSpacing.Sm
            val textEnd = TsuyomiSpacing.Md
            val lines = rememberTsuyomiMeasuredTextLines(
                text = description,
                maxWidth = (maxWidth - textStart - textEnd).coerceAtLeast(1.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            TsuyomiMeasuredPager(
                itemCount = lines.size + 2,
                itemKey = { index -> when (index) {
                    0 -> "introduction:header"
                    lines.size + 1 -> "introduction:collapse"
                    else -> "introduction:line:${index - 1}"
                } },
                fillViewport = false,
                itemContent = { index ->
                    when (index) {
                        0 -> DetailModuleHeader(TsuyomiIcons.Info, stringResource(R.string.book_introduction))
                        lines.size + 1 -> TsuyomiButton(
                            text = stringResource(R.string.book_collapse_introduction),
                            onClick = { expanded = false },
                            modifier = Modifier.padding(
                                start = TsuyomiSpacing.Md + 20.dp,
                                bottom = TsuyomiSpacing.Xs,
                            ).testTag("detail-introduction-collapse"),
                            style = TsuyomiButtonStyle.TEXT,
                        )
                        else -> TsuyomiMeasuredTextLine(
                            line = lines[index - 1],
                            modifier = Modifier.padding(start = textStart, end = textEnd).testTag("detail-introduction-text"),
                        )
                    }
                },
            )
        }
        return
    }
    Column(Modifier.fillMaxWidth().testTag("detail-introduction-module")) {
        DetailModuleHeader(TsuyomiIcons.Info, stringResource(R.string.book_introduction))
        if (description.isNotBlank()) {
            val eink = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
            val textModifier = Modifier.padding(
                start = if (eink) TsuyomiSpacing.Md + 20.dp + TsuyomiSpacing.Sm else TsuyomiSpacing.Md,
                end = TsuyomiSpacing.Md,
            )
            if (expanded) {
                Text(
                    text = description,
                    modifier = textModifier.testTag("detail-introduction-text"),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (eink) {
                    TsuyomiButton(
                        text = stringResource(R.string.book_collapse_introduction),
                        onClick = { expanded = false },
                        modifier = Modifier
                            .padding(
                                start = TsuyomiSpacing.Md + 20.dp,
                                bottom = TsuyomiSpacing.Xs,
                            )
                            .testTag("detail-introduction-collapse"),
                        style = TsuyomiButtonStyle.TEXT,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .padding(bottom = TsuyomiSpacing.Xs)
                            .heightIn(min = 48.dp)
                            .widthIn(min = 48.dp)
                            .clickable(role = Role.Button) { expanded = false }
                            .padding(horizontal = TsuyomiSpacing.Md)
                            .testTag("detail-introduction-collapse"),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            text = stringResource(R.string.book_collapse_introduction),
                            color = MaterialTheme.colorScheme.activeAccent,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            } else {
                Box(modifier = textModifier.testTag("detail-introduction-preview")) {
                    Text(
                        text = description,
                        modifier = Modifier.fillMaxWidth().testTag("detail-introduction-text"),
                        maxLines = DETAIL_INTRODUCTION_PREVIEW_LINES,
                        overflow = TextOverflow.Clip,
                        onTextLayout = { result -> overflows = result.didOverflowHeight },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (overflows && LocalDisplayEnvironment.current.effectiveProfile != DisplayProfile.EINK) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button) { expanded = true }
                                .testTag("detail-introduction-expand"),
                            contentAlignment = Alignment.BottomEnd,
                        ) {
                            val surfaceColor = MaterialTheme.colorScheme.surface
                            val introLineHeight = with(LocalDensity.current) {
                                MaterialTheme.typography.bodyMedium.lineHeight.toDp()
                            }
                            Row(verticalAlignment = Alignment.Bottom) {
                                Box(
                                    modifier = Modifier
                                        .width(36.dp)
                                        .height(introLineHeight)
                                        .background(
                                            androidx.compose.ui.graphics.Brush.horizontalGradient(
                                                listOf(surfaceColor.copy(alpha = 0f), surfaceColor),
                                            ),
                                        ),
                                )
                                Text(
                                    text = "… ${stringResource(R.string.book_expand_introduction)}",
                                    modifier = Modifier
                                        .background(surfaceColor)
                                        .padding(start = 2.dp)
                                        .testTag("detail-introduction-expand-label"),
                                    color = MaterialTheme.colorScheme.activeAccent,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                )
                            }
                        }
                    }
                }
                if (overflows && LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
                    TsuyomiButton(
                        text = stringResource(R.string.book_expand_introduction),
                        onClick = { expanded = true },
                        modifier = textModifier.testTag("detail-introduction-expand"),
                        style = TsuyomiButtonStyle.TEXT,
                    )
                }
                Spacer(Modifier.height(TsuyomiSpacing.Sm))
            }
        }
    }
}

@Composable
internal fun DetailMutationBanner(status: DetailMutationStatus) {
    val text = mutationMessage(status)
    if (org.tsuyomi.core.display.LocalDisplayEnvironment.current.effectiveProfile == org.tsuyomi.core.display.DisplayProfile.EINK) {
        org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager(text, fillViewport = false, alwaysShowPageControls = false)
        return
    }
    val color = when (status.phase) {
        DetailMutationPhase.WORKING -> MaterialTheme.colorScheme.secondaryContainer
        DetailMutationPhase.SUCCESS -> MaterialTheme.colorScheme.primaryContainer
        DetailMutationPhase.ERROR -> MaterialTheme.colorScheme.errorContainer
    }
    Surface(color = color, modifier = Modifier.fillMaxWidth()) {
        Text(text, modifier = Modifier.padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm))
    }
}

@Composable
internal fun mutationMessage(status: DetailMutationStatus): String {
    val operation = when (status.operation) {
        DetailMutationOperation.ADD_TO_LIBRARY -> stringResource(R.string.book_mutation_add)
        DetailMutationOperation.REMOVE_FROM_LIBRARY -> stringResource(R.string.book_mutation_remove)
        DetailMutationOperation.REFRESH_DETAIL -> stringResource(R.string.book_mutation_refresh)
        DetailMutationOperation.SET_RATING -> stringResource(R.string.book_mutation_rating)
        DetailMutationOperation.ADD_TAG -> stringResource(R.string.book_mutation_tag)
        DetailMutationOperation.TOGGLE_READ_LATER -> stringResource(R.string.book_mutation_read_later)
        DetailMutationOperation.ADD_TO_REMOTE -> "加入网站收藏"
        DetailMutationOperation.REMOVE_FROM_REMOTE -> "从网站取消收藏"
        DetailMutationOperation.MOVE_REMOTE -> "移动网站收藏"
        DetailMutationOperation.RECONCILE_RETRY -> "重试网站收藏同步"
    }
    val reason = status.reason?.let { detailMutationReasonMessage(it) }
    return when (status.phase) {
        DetailMutationPhase.WORKING -> stringResource(R.string.book_mutation_working, operation)
        DetailMutationPhase.SUCCESS -> when (status.reason) {
            DetailMutationReason.CURRENT_STATE_OBSERVED, DetailMutationReason.ALREADY_PRESENT, DetailMutationReason.ALREADY_ABSENT -> requireNotNull(reason)
            else -> stringResource(R.string.book_mutation_success, operation)
        }
        DetailMutationPhase.ERROR -> if (reason == null) stringResource(R.string.book_mutation_error_generic, operation)
            else stringResource(R.string.book_mutation_error_reason, operation, reason)
    }
}

@Composable
fun detailMutationReasonMessage(reason: DetailMutationReason): String = stringResource(detailMutationReasonResource(reason))

fun detailMutationReasonResource(reason: DetailMutationReason): Int = when (reason) {
    DetailMutationReason.LOGIN_REQUIRED -> R.string.book_mutation_reason_login
    DetailMutationReason.VERIFICATION_REQUIRED -> R.string.book_mutation_reason_verification
    DetailMutationReason.ACCESS_DENIED -> R.string.book_mutation_reason_access_denied
    DetailMutationReason.NETWORK_OFFLINE -> R.string.book_mutation_reason_network
    DetailMutationReason.NETWORK_TIMEOUT -> R.string.book_mutation_reason_timeout
    DetailMutationReason.SOURCE_CHANGED -> R.string.book_mutation_reason_source_changed
    DetailMutationReason.UNRESOLVED -> R.string.book_mutation_reason_unresolved
    DetailMutationReason.CANCELLED -> R.string.book_mutation_reason_cancelled
    DetailMutationReason.CURRENT_STATE_OBSERVED -> R.string.book_mutation_reason_current_state
    DetailMutationReason.SOURCE_DISABLED -> R.string.book_mutation_reason_disabled
    DetailMutationReason.FAVORITES_PULL_DISABLED -> R.string.book_mutation_reason_pull_disabled
    DetailMutationReason.LOCAL_WRITE_FAILED -> R.string.book_mutation_reason_local_write
    DetailMutationReason.FAILED -> R.string.book_mutation_reason_failed
    DetailMutationReason.ALREADY_PRESENT -> R.string.book_mutation_already_present
    DetailMutationReason.ALREADY_ABSENT -> R.string.book_mutation_already_absent
}

@Composable
internal fun DetailFailure(
    state: BookScreenState.Failure,
    onRetry: () -> Unit,
    onUseOfflineCache: () -> Unit,
    onOpenVerification: () -> Unit,
    modifier: Modifier,
    fullScreen: Boolean = false,
) {
    val title = state.message ?: stringResource(R.string.book_source_failure)
    val actionLabel = state.retryLabel ?: stringResource(if (state.verificationRequired) R.string.book_open_verification else R.string.book_retry)
    val onAction = if (state.verificationRequired) onOpenVerification else onRetry
    if (fullScreen) {
        org.tsuyomi.core.ui.components.StateView(
            kind = org.tsuyomi.core.ui.components.TsuyomiStateKind.ERROR,
            title = title,
            actionLabel = actionLabel,
            onAction = onAction,
            secondaryActionLabel = if (state.offlineCacheAvailable) stringResource(R.string.book_offline) else null,
            onSecondaryAction = if (state.offlineCacheAvailable) onUseOfflineCache else null,
            modifier = modifier,
        )
    } else {
        Column(
            modifier = modifier.padding(TsuyomiSpacing.Lg),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(title)
            TsuyomiButton(text = actionLabel, onClick = onAction, style = TsuyomiButtonStyle.TEXT)
            if (state.offlineCacheAvailable) {
                TsuyomiButton(
                    text = stringResource(R.string.book_offline),
                    onClick = onUseOfflineCache,
                    style = TsuyomiButtonStyle.TEXT,
                )
            }
        }
    }
}
