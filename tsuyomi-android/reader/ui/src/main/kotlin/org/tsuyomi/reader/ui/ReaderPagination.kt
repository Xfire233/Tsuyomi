/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.reader.ui

import android.content.Context
import android.os.Trace
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderReadingDirection
import org.tsuyomi.shared.sourcecontract.ReaderDocumentPresentation
import org.tsuyomi.shared.sourcecontract.ForumPostPresentation

@Immutable
internal data class ReaderPageSegment(
    val itemIndex: Int,
    val startCharacterIndex: Int,
    val endCharacterIndex: Int,
    val startCodePointOffset: Int,
    val measuredHeightPx: Int,
    val measuredText: MeasuredReaderText? = null,
    val tableCells: List<ReaderTableSegmentCell> = emptyList(),
    val positionIsExact: Boolean = true,
)

/** Pagination and segmented post boundaries share the same final-slice decision. */
internal fun ReaderPageSegment.completes(item: ReaderLayoutItem): Boolean = when (item.kind) {
    ReaderLayoutItemKind.CONTENT -> when (item.block) {
        is ReaderBlock.Paragraph, is ReaderBlock.Heading, is ReaderBlock.Quote,
        is ReaderBlock.Unsupported -> endCharacterIndex >= (item.richText?.displayText?.length ?: 0)
        else -> true
    }
    ReaderLayoutItemKind.TABLE_ROW -> endCharacterIndex == 0
    ReaderLayoutItemKind.NOTE_HEADER, ReaderLayoutItemKind.POST_HEADER ->
        endCharacterIndex >= (item.richText?.displayText?.length ?: 0)
}

internal data class ReaderTableSegmentCell(
    val richText: ReaderRichText,
    val start: Int,
    val end: Int,
    val measurement: MeasuredReaderText,
)

@Immutable
internal data class ReaderPage(
    val segments: List<ReaderPageSegment>,
    val startBlockIndex: Int,
    val startCodePointOffset: Int,
    val positionIsExact: Boolean = true,
    val hasCanonicalContent: Boolean = true,
)

@Immutable
internal class ReaderPageLayout(
    val items: List<ReaderLayoutItem>,
    val pages: List<ReaderPage>,
    val artworkOnly: Boolean = false,
    val rightToLeft: Boolean = false,
    val pairArtwork: Boolean = false,
) {
    // Prepared items retain source-root order, including ruby/table continuations and decorations.
    // Resolve only the requested canonical body, never rescan every admitted reply on a drag update.
    private val firstCanonicalByRoot = IntArray((items.lastOrNull()?.rootBlockIndex ?: -1) + 1) { -1 }
    private val rootEndExclusive = IntArray(firstCanonicalByRoot.size)
    private val nextCanonicalByRoot = IntArray(firstCanonicalByRoot.size + 1) { items.lastIndex.coerceAtLeast(0) }

    init {
        items.forEachIndexed { index, item ->
            rootEndExclusive[item.rootBlockIndex] = index + 1
            if (item.canonical && firstCanonicalByRoot[item.rootBlockIndex] < 0) {
                firstCanonicalByRoot[item.rootBlockIndex] = index
            }
        }
        for (root in firstCanonicalByRoot.indices.reversed()) {
            nextCanonicalByRoot[root] = firstCanonicalByRoot[root].takeIf { it >= 0 } ?: nextCanonicalByRoot[root + 1]
        }
    }

    fun itemIndexFor(blockIndex: Int, codePointOffset: Int, includeLeadingDecoration: Boolean = false, preferBody: Boolean = false): Int {
        val first = firstCanonicalByRoot.getOrNull(blockIndex) ?: -1
        var match = if (first >= 0) canonicalItemIndexFor(blockIndex, codePointOffset, first, preferBody)
            else nextCanonicalByRoot[blockIndex.coerceIn(0, firstCanonicalByRoot.size)]
        if (includeLeadingDecoration && codePointOffset == 0) {
            while (match > 0) {
                val previous = items[match - 1]
                if (previous.canonical || previous.rootBlockIndex != blockIndex || previous.rootCodePointStart != 0) break
                match--
            }
        }
        return match
    }

    private fun canonicalItemIndexFor(blockIndex: Int, codePointOffset: Int, first: Int, preferBody: Boolean): Int {
        var candidate = -1
        var candidateStart = -1
        for (index in first until rootEndExclusive[blockIndex]) {
            val item = items[index]
            if (!item.canonical || preferBody && item.richText?.annotationOnly == true) continue
            val local = codePointOffset - item.rootCodePointStart
            val start = item.rootCodePointStart + (item.richText?.codePointOffsetAt(0) ?: 0)
            if (start == codePointOffset && item.kind != ReaderLayoutItemKind.TABLE_ROW) return index
            if (item.kind == ReaderLayoutItemKind.CONTENT && item.richText?.containsCodePointOffset(local) == true) return index
            if (item.kind == ReaderLayoutItemKind.TABLE_ROW) {
                var cellOffset = 0
                for (cell in item.tableCells.orEmpty()) {
                    if ((!preferBody || !cell.annotationOnly) && cellOffset + cell.codePointOffsetAt(0) == local && cell.displayText.isNotEmpty()) return index
                    if (cell.containsCodePointOffset(local - cellOffset)) return index
                    cellOffset += cell.sourceCodePointLength + 1
                }
            }
            if (start <= codePointOffset && (candidate < 0 || start > candidateStart)) {
                candidate = index
                candidateStart = start
            }
        }
        return if (candidate >= 0) candidate else first
    }

    private val tableSegmentsByRoot = buildMap<Int, MutableList<Pair<Int, ReaderPageSegment>>> {
        pages.forEachIndexed { pageIndex, page ->
            page.segments.forEach { segment ->
                if (segment.tableCells.isNotEmpty()) {
                    val root = items[segment.itemIndex].rootBlockIndex
                    getOrPut(root) { ArrayList() }.add(pageIndex to segment)
                }
            }
        }
    }

    fun pageIndexFor(blockIndex: Int, codePointOffset: Int): Int {
        if (pages.isEmpty()) return 0
        // Columns are simultaneous on screen but consecutive in canonical text. A locator
        // in column two must resolve to its actual row slice, not the last column-one page.
        tableSegmentsByRoot[blockIndex]?.forEach { (pageIndex, segment) ->
            var cellOffset = items[segment.itemIndex].rootCodePointStart
            segment.tableCells.forEach { cell ->
                val start = cellOffset + cell.richText.codePointOffsetAt(cell.start)
                val end = cellOffset + cell.richText.codePointOffsetAt(cell.end)
                if (codePointOffset >= start && (codePointOffset < end ||
                    codePointOffset == end && cell.end == cell.richText.displayText.length)
                ) return pageIndex
                cellOffset += cell.richText.sourceCodePointLength + 1
            }
        }
        var low = 0
        var high = pages.lastIndex
        var match = 0
        while (low <= high) {
            val middle = (low + high).ushr(1)
            val page = pages[middle]
            val startsBeforeOrAt = page.startBlockIndex < blockIndex ||
                (page.startBlockIndex == blockIndex && page.startCodePointOffset <= codePointOffset)
            if (startsBeforeOrAt) {
                match = middle
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        while (match > 0 && pages[match].startBlockIndex == blockIndex &&
            pages[match].startCodePointOffset == codePointOffset &&
            pages[match - 1].startBlockIndex == blockIndex &&
            pages[match - 1].startCodePointOffset == codePointOffset
        ) {
            match--
        }
        if (!pages[match].hasCanonicalContent) {
            var next = match + 1
            while (next < pages.size && pages[next].startBlockIndex == blockIndex && pages[next].startCodePointOffset <= codePointOffset) {
                if (pages[next].hasCanonicalContent) return next
                next++
            }
            while (match > 0 && !pages[match].hasCanonicalContent) match--
        }
        return match
    }

    companion object {
        val Empty = ReaderPageLayout(emptyList(), emptyList())
    }
}

internal class ReaderPreparedLayoutItems(val items: List<ReaderLayoutItem>, val generation: Long)

private data class ReaderLayoutItemsKey(
    val document: ReaderDocument,
    val showPostHeaders: Boolean,
    val postPresentation: List<ForumPostPresentation>,
    val avatarLabel: String,
    val signatureLabel: String,
)

private val readerLayoutItemsCache = object : LinkedHashMap<ReaderLayoutItemsKey, List<ReaderLayoutItem>>(8, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ReaderLayoutItemsKey, List<ReaderLayoutItem>>): Boolean = size > 8
}

private fun cachedReaderLayoutItems(key: ReaderLayoutItemsKey): List<ReaderLayoutItem>? =
    synchronized(readerLayoutItemsCache) { readerLayoutItemsCache[key] }

private fun prepareReaderLayoutItems(key: ReaderLayoutItemsKey): List<ReaderLayoutItem> {
    cachedReaderLayoutItems(key)?.let { return it }
    val items = readerLayoutItems(key.document.blocks, key.showPostHeaders, key.postPresentation, key.avatarLabel, key.signatureLabel)
    return synchronized(readerLayoutItemsCache) { readerLayoutItemsCache.getOrPut(key) { items } }
}

/** Prepare pure document structure before a route publishes its native reader body. */
suspend fun precomputeReaderLayoutItems(context: Context, document: ReaderDocument, showPostHeaders: Boolean = true,
    postPresentation: List<ForumPostPresentation> = emptyList()) {
    val key = ReaderLayoutItemsKey(document, showPostHeaders, postPresentation,
        context.resources.getString(R.string.reader_post_avatar), context.resources.getString(R.string.reader_post_signature))
    withContext(Dispatchers.Default) { prepareReaderLayoutItems(key) }
}

@Composable
internal fun rememberReaderLayoutItems(document: ReaderDocument, showPostHeaders: Boolean = true,
    postPresentation: List<ForumPostPresentation> = emptyList()): ReaderPreparedLayoutItems {
    val avatarLabel = androidx.compose.ui.res.stringResource(R.string.reader_post_avatar)
    val signatureLabel = androidx.compose.ui.res.stringResource(R.string.reader_post_signature)
    val key = remember(document, showPostHeaders, postPresentation, avatarLabel, signatureLabel) {
        ReaderLayoutItemsKey(document, showPostHeaders, postPresentation, avatarLabel, signatureLabel)
    }
    // Route loads hit the cache on frame one. Direct synchronous callers still mount this document,
    // never a previous body or a loading subtree; same-document presentation changes stay mounted.
    val prepared = remember(document) { mutableStateOf(ReaderPreparedLayoutItems(prepareReaderLayoutItems(key), 0L)) }
    LaunchedEffect(document, showPostHeaders, postPresentation, avatarLabel, signatureLabel) {
        val items = cachedReaderLayoutItems(key) ?: withContext(Dispatchers.Default) { prepareReaderLayoutItems(key) }
        if (prepared.value.items !== items) {
            prepared.value = ReaderPreparedLayoutItems(items, prepared.value.generation + 1L)
        }
    }
    return prepared.value
}

@Composable
internal fun rememberReaderPageLayout(
    document: ReaderDocument,
    items: List<ReaderLayoutItem>,
    imageSizesPx: Map<String, IntSize>,
    settings: ReaderSettingsUiState,
    viewportSize: IntSize,
    dual: Boolean,
    enabled: Boolean,
): ReaderPageLayout {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val bodyStyle = readerBodyStyle(settings)
    val headingStyle = readerHeadingStyle(settings)
    val artworkOnly = remember(document, items) {
        document.identity.book is BookIdentity.Local &&
            items.isNotEmpty() && items.all { it.block is ReaderBlock.Image }
    }
    val pairArtwork = document.presentation == ReaderDocumentPresentation.FIXED_IMAGE
    val horizontalMarginPx = if (artworkOnly) 0 else with(density) { settings.horizontalMargin.dp.toPx().roundToInt() }
    val verticalMarginPx = if (artworkOnly) 0 else with(density) { settings.verticalMargin.dp.toPx().roundToInt() }
    val paragraphSpacingPx = with(density) { settings.paragraphSpacing.dp.toPx().roundToInt() }
    val dividerHeightPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }
    val cellPaddingPx = with(density) { 4.dp.roundToPx() }
    val availableWidth = (viewportSize.width - horizontalMarginPx * 2).coerceAtLeast(0)
    val columnWidth = if (dual && (!artworkOnly || pairArtwork && items.size > 1)) {
        ((availableWidth - horizontalMarginPx).coerceAtLeast(0) / 2)
    } else {
        availableWidth
    }
    val pageHeight = (viewportSize.height - verticalMarginPx * 2).coerceAtLeast(0)
    val preparedItems = remember(items, enabled, bodyStyle, headingStyle, columnWidth, pageHeight, density.density, density.fontScale) {
        val fontPx = with(density) { settings.fontSize.sp.toPx() }
        fun needsPreparation(text: ReaderRichText): Boolean = text.rubies.any { ruby ->
            enabled || ruby.annotations.size > 1 || ruby.base.length * fontPx * 2f >= columnWidth * 0.85f ||
                ruby.annotations.any { it.text.length * fontPx >= columnWidth * 0.85f } ||
                fontPx * 3.5f >= pageHeight * 0.85f
        }
        if (columnWidth > 0 && pageHeight > 0 && items.any { item ->
                item.richText?.let(::needsPreparation) == true || item.tableCells.orEmpty().any(::needsPreparation) }) {
            Trace.beginSection("Tsuyomi.Reader.prepareRuby")
            try {
                prepareReaderRubyItems(items, bodyStyle, headingStyle, textMeasurer, density, columnWidth, pageHeight)
            } finally {
                Trace.endSection()
            }
        } else items
    }
    // Image readiness can repaginate the document without changing native text line breaks.
    // Keep one full-item plan, rather than laying out the remaining paragraph on every page.
    val textPlans = remember(preparedItems, bodyStyle, headingStyle, columnWidth,
        density.density, density.fontScale, textMeasurer) {
        HashMap<ReaderTextPlanKey, MeasuredReaderText>()
    }
    // SCROLL has a live measured list, not an image-sized page plan. Artwork and 48dp avatars
    // also have fixed geometry: pixel readiness must not retire their mounted body/seek owner.
    val paginationImageSizes = if (!enabled || artworkOnly) emptyMap() else remember(items, imageSizesPx) {
        buildMap {
            for (item in items) {
                if (item.block is ReaderBlock.Image && !item.avatar) {
                    imageSizesPx[item.block.blockId]?.let { put(item.block.blockId, it) }
                }
            }
        }
    }
    return remember(
        enabled,
        document,
        preparedItems,
        textMeasurer,
        paginationImageSizes,
        bodyStyle,
        headingStyle,
        columnWidth,
        pageHeight,
        paragraphSpacingPx,
        dividerHeightPx,
        cellPaddingPx,
        density.density,
        density.fontScale,
    ) {
        if (columnWidth == 0 || pageHeight == 0) return@remember ReaderPageLayout.Empty
        if (!enabled) return@remember ReaderPageLayout(preparedItems, emptyList())
        if (artworkOnly) {
            ReaderPageLayout(items, items.mapIndexed { index, item ->
                ReaderPage(
                    segments = listOf(ReaderPageSegment(index, 0, 0, item.rootCodePointStart, pageHeight)),
                    startBlockIndex = item.rootBlockIndex,
                    startCodePointOffset = item.rootCodePointStart,
                )
            }, artworkOnly = true, rightToLeft = document.readingDirection == ReaderReadingDirection.RTL,
                pairArtwork = pairArtwork)
        } else {
            Trace.beginSection("Tsuyomi.Reader.paginate")
            try {
                paginateReaderDocument(
                    items = preparedItems,
                    imageSizesPx = paginationImageSizes,
                    textMeasurer = textMeasurer,
                    textPlans = textPlans,
                    density = density,
                    bodyStyle = bodyStyle,
                    headingStyle = headingStyle,
                    pageWidthPx = columnWidth,
                    pageHeightPx = pageHeight,
                    paragraphSpacingPx = paragraphSpacingPx,
                    dividerHeightPx = dividerHeightPx,
                    cellPaddingPx = cellPaddingPx,
                    rightToLeft = document.readingDirection == ReaderReadingDirection.RTL,
                )
            } finally {
                Trace.endSection()
            }
        }
    }
}

@Composable
internal fun readerBodyStyle(settings: ReaderSettingsUiState): TextStyle = MaterialTheme.typography.bodyLarge.copy(
    fontFamily = settings.fontFamily.fontFamily(),
    fontWeight = FontWeight(settings.fontWeight),
    fontSize = settings.fontSize.sp,
    letterSpacing = settings.letterSpacing.sp,
    lineHeight = (settings.fontSize * settings.lineHeight).sp,
    textAlign = settings.textAlignment.textAlign(),
    textIndent = TextIndent(firstLine = settings.firstLineIndent.em),
)

@Composable
internal fun readerHeadingStyle(settings: ReaderSettingsUiState): TextStyle = MaterialTheme.typography.titleLarge.copy(
    fontFamily = settings.fontFamily.fontFamily(),
    fontWeight = FontWeight(settings.fontWeight),
    fontSize = (settings.fontSize * 1.12f).sp,
    letterSpacing = settings.letterSpacing.sp,
    lineHeight = (settings.fontSize * settings.lineHeight * 1.12f).sp,
    textAlign = settings.textAlignment.textAlign(),
)

private fun String.fontFamily(): FontFamily = when (this) {
    "sans" -> FontFamily.SansSerif
    "serif" -> FontFamily.Serif
    "monospace" -> FontFamily.Monospace
    else -> FontFamily.Default
}

private fun String.textAlign(): TextAlign = when (this) {
    "justify" -> TextAlign.Justify
    "center" -> TextAlign.Center
    "end" -> TextAlign.End
    else -> TextAlign.Start
}


private data class ReaderTextPlanKey(val itemIndex: Int, val style: TextStyle, val widthPx: Int, val cellIndex: Int = -1)

private fun paginateReaderDocument(
    items: List<ReaderLayoutItem>,
    imageSizesPx: Map<String, IntSize>,
    textMeasurer: TextMeasurer,
    textPlans: MutableMap<ReaderTextPlanKey, MeasuredReaderText>,
    density: Density,
    bodyStyle: TextStyle,
    headingStyle: TextStyle,
    pageWidthPx: Int,
    pageHeightPx: Int,
    paragraphSpacingPx: Int,
    dividerHeightPx: Int,
    cellPaddingPx: Int,
    rightToLeft: Boolean,
): ReaderPageLayout {
    val pages = ArrayList<ReaderPage>()
    var itemIndex = 0
    var characterIndex = 0
    while (itemIndex < items.size) {
        val segments = ArrayList<ReaderPageSegment>()
        var remainingHeight = pageHeightPx
        while (itemIndex < items.size) {
            val item = items[itemIndex]
            val spacing = if (segments.isEmpty() || item.continuation) 0 else paragraphSpacingPx
            val availableHeight = remainingHeight - spacing
            val forceFirst = segments.isEmpty()
            val segment = when (item.kind) {
                ReaderLayoutItemKind.TABLE_ROW -> measureTableRowSegment(
                    item = item,
                    itemIndex = itemIndex,
                    startCharacterIndex = characterIndex,
                    textMeasurer = textMeasurer,
                    textPlans = textPlans,
                    density = density,
                    style = bodyStyle,
                    pageWidthPx = pageWidthPx,
                    pageHeightPx = pageHeightPx,
                    availableHeightPx = availableHeight,
                    cellPaddingPx = cellPaddingPx,
                    force = forceFirst,
                )
                ReaderLayoutItemKind.CONTENT -> when (val block = item.block) {
                    is ReaderBlock.Image -> if (item.avatar) measureFixedSegment(item, itemIndex,
                        with(density) { 48.dp.roundToPx() }.coerceAtMost(pageHeightPx), availableHeight, forceFirst)
                    else measureImageSegment(
                        item = item,
                        itemIndex = itemIndex,
                        imageSize = imageSizesPx[block.blockId],
                        pageWidthPx = pageWidthPx,
                        pageHeightPx = pageHeightPx,
                        availableHeightPx = availableHeight,
                        force = forceFirst,
                    )
                    is ReaderBlock.Divider -> measureFixedSegment(
                        item = item,
                        itemIndex = itemIndex,
                        heightPx = dividerHeightPx,
                        availableHeightPx = availableHeight,
                        force = forceFirst,
                    )
                    else -> measureTextSegment(
                        item = item,
                        itemIndex = itemIndex,
                        startCharacterIndex = characterIndex,
                        style = when (block) {
                            is ReaderBlock.Heading -> headingStyle
                            is ReaderBlock.Paragraph -> if (block.preformatted) bodyStyle.copy(fontFamily = FontFamily.Monospace) else bodyStyle
                            else -> bodyStyle
                        },
                        textMeasurer = textMeasurer,
                        textPlans = textPlans,
                        density = density,
                        pageWidthPx = pageWidthPx,
                        availableHeightPx = availableHeight,
                        forceOneLine = forceFirst,
                    )
                }
                ReaderLayoutItemKind.NOTE_HEADER,
                ReaderLayoutItemKind.POST_HEADER,
                -> measureTextSegment(
                    item = item,
                    itemIndex = itemIndex,
                    startCharacterIndex = characterIndex,
                    style = bodyStyle.copy(fontWeight = FontWeight.SemiBold),
                    textMeasurer = textMeasurer,
                    textPlans = textPlans,
                    density = density,
                    pageWidthPx = pageWidthPx,
                    availableHeightPx = availableHeight,
                    forceOneLine = forceFirst,
                )
            } ?: break
            val next = items.getOrNull(itemIndex + 1)
            if (!forceFirst && item.kind != ReaderLayoutItemKind.CONTENT && item.richText != null &&
                segment.endCharacterIndex >= item.richText.displayText.length &&
                next != null && next.rootBlockIndex == item.rootBlockIndex && next.richText != null
            ) {
                val followingStyle = if (next.block is ReaderBlock.Heading) headingStyle else bodyStyle
                val following = measureTextSegment(next, itemIndex + 1, 0, followingStyle,
                    textMeasurer, textPlans, density, pageWidthPx, availableHeightPx = 0, forceOneLine = true)
                if (following != null && segment.measuredHeightPx + paragraphSpacingPx + following.measuredHeightPx > availableHeight) break
            }

            segments += segment
            remainingHeight -= spacing + segment.measuredHeightPx
            val itemComplete = segment.completes(item)
            if (itemComplete) {
                itemIndex += 1
                characterIndex = 0
            } else {
                characterIndex = segment.endCharacterIndex
                break
            }
        }
        check(segments.isNotEmpty()) { "Reader pagination made no progress" }
        val canonical = segments.firstOrNull { items[it.itemIndex].canonical }
        val first = canonical ?: segments.first()
        val firstItem = items[first.itemIndex]
        pages += ReaderPage(
            segments = segments,
            startBlockIndex = firstItem.rootBlockIndex,
            startCodePointOffset = if (canonical == null) firstItem.rootCodePointStart else first.startCodePointOffset,
            positionIsExact = canonical != null && first.positionIsExact,
            hasCanonicalContent = canonical != null,
        )
    }
    return ReaderPageLayout(items, pages, rightToLeft = rightToLeft)
}

private fun measureTextSegment(
    item: ReaderLayoutItem,
    itemIndex: Int,
    startCharacterIndex: Int,
    style: TextStyle,
    textMeasurer: TextMeasurer,
    textPlans: MutableMap<ReaderTextPlanKey, MeasuredReaderText>,
    density: Density,
    pageWidthPx: Int,
    availableHeightPx: Int,
    forceOneLine: Boolean,
): ReaderPageSegment? {
    val richText = item.richText ?: return null
    val displayText = richText.displayText
    if (availableHeightPx <= 0 && !forceOneLine) return null
    val quotePadding = if (item.block is ReaderBlock.Quote) with(density) { 16.dp.roundToPx() } else 0
    val markerWidth = readerListMarkerWidthPx(item, style, textMeasurer, density)
    val width = (pageWidthPx - quotePadding - markerWidth).coerceAtLeast(1)
    val segmentStyle = if (startCharacterIndex == 0 && !item.continuation) style else style.copy(textIndent = TextIndent.None)
    val planStyle = if (item.continuation) style.copy(textIndent = TextIndent.None) else style
    val measured = textPlans.getOrPut(ReaderTextPlanKey(itemIndex, planStyle, width)) {
        measureReaderText(richText, 0, displayText.length, planStyle, textMeasurer, density, width)
    }
    val result = measured.body
    val firstLine = result.getLineForOffset(startCharacterIndex)
    val top = result.getLineTop(firstLine)
    var lastFittingLine = -1
    for (line in firstLine until result.lineCount) {
        if (ceil(result.getLineBottom(line) - top).toInt() <= availableHeightPx - quotePadding) {
            lastFittingLine = line
        } else {
            break
        }
    }
    if (lastFittingLine < 0) {
        if (!forceOneLine || result.lineCount == 0) return null
        lastFittingLine = firstLine
    }
    val minimumEnd = if (startCharacterIndex < displayText.length) {
        Character.charCount(displayText.text.codePointAt(startCharacterIndex))
    } else 0
    var endCharacterIndex = result.getLineEnd(lastFittingLine, visibleEnd = false)
        .coerceAtLeast(startCharacterIndex + minimumEnd).coerceAtMost(displayText.length)
    val sourceCodePointOffset = if (item.kind == ReaderLayoutItemKind.CONTENT) {
        richText.codePointOffsetAt(startCharacterIndex)
    } else {
        0
    }
    fun measureFit(end: Int): MeasuredReaderText =
        if (startCharacterIndex == 0 && end == displayText.length && segmentStyle == planStyle) measured
        else measureReaderText(richText, startCharacterIndex, end, segmentStyle, textMeasurer, density, width)

    var fitted = measureFit(endCharacterIndex)
    // A sliced paragraph can have different native edge/line-height metrics. Keep the full
    // plan's grapheme/ruby boundaries, but admit only the final native slice that really fits.
    while (fitted.body.size.height + quotePadding > availableHeightPx && lastFittingLine > firstLine) {
        lastFittingLine--
        endCharacterIndex = result.getLineEnd(lastFittingLine, visibleEnd = false)
            .coerceAtLeast(startCharacterIndex + minimumEnd).coerceAtMost(displayText.length)
        fitted = measureFit(endCharacterIndex)
    }
    if (richText.rubies.isNotEmpty() && lastFittingLine < result.lineCount - 1 &&
        fitted.body.size.height + quotePadding < availableHeightPx) {
        // Full-paragraph ruby metrics can inflate every line. Search using actual slices,
        // bounded by the ordinary line height rather than the earlier tall annotation.
        val baseLineHeightPx = with(density) {
            when {
                style.lineHeight.isSp -> style.lineHeight.toPx().roundToInt()
                style.lineHeight.isEm -> (style.fontSize.toPx() * style.lineHeight.value).roundToInt()
                else -> fitted.body.size.height / (lastFittingLine - firstLine + 1).coerceAtLeast(1)
            }
        }.coerceAtLeast(1)
        val maxCandidateLine = minOf(result.lineCount - 1,
            lastFittingLine + ((availableHeightPx - quotePadding) / baseLineHeightPx).coerceAtLeast(1) + 2)
        var low = lastFittingLine + 1
        var high = maxCandidateLine
        while (low <= high) {
            val middle = (low + high).ushr(1)
            val candidateEnd = result.getLineEnd(middle, visibleEnd = false)
            val candidate = measureFit(candidateEnd)
            if (candidate.body.size.height + quotePadding <= availableHeightPx) {
                lastFittingLine = middle
                endCharacterIndex = candidateEnd
                fitted = candidate
                low = middle + 1
            } else high = middle - 1
        }
    }
    if (!forceOneLine && fitted.body.size.height + quotePadding > availableHeightPx) return null
    return ReaderPageSegment(
        itemIndex = itemIndex,
        startCharacterIndex = startCharacterIndex,
        endCharacterIndex = endCharacterIndex,
        startCodePointOffset = item.rootCodePointStart + sourceCodePointOffset,
        measuredHeightPx = fitted.body.size.height + quotePadding,
        measuredText = fitted,
        positionIsExact = richText.hasExactPositionAt(startCharacterIndex),
    )
}

private fun measureTableRowSegment(
    item: ReaderLayoutItem,
    itemIndex: Int,
    startCharacterIndex: Int,
    textMeasurer: TextMeasurer,
    textPlans: MutableMap<ReaderTextPlanKey, MeasuredReaderText>,
    density: Density,
    style: TextStyle,
    pageWidthPx: Int,
    pageHeightPx: Int,
    availableHeightPx: Int,
    cellPaddingPx: Int,
    force: Boolean,
): ReaderPageSegment? {
    if (availableHeightPx <= 0 && !force) return null
    val cells = item.tableCells.orEmpty()
    if (cells.isEmpty()) return null
    val cellWidth = readerTableColumnWidthPx(item, pageWidthPx, style, density) - cellPaddingPx * 2
    val row = (item.block as ReaderBlock.Table).rows[item.tableRowIndex ?: return null]
    val layouts = cells.mapIndexed { index, richText ->
        val cellStyle = style.copy(fontWeight = if (row.cells[index].header) FontWeight.SemiBold else style.fontWeight)
        textPlans.getOrPut(ReaderTextPlanKey(itemIndex, cellStyle, cellWidth, cellIndex = index)) {
            measureReaderText(richText, 0, richText.displayText.length, cellStyle, textMeasurer, density, cellWidth)
        }
    }
    val totalLines = layouts.maxOf { it.body.lineCount }
    val startLine = startCharacterIndex
    val budget = availableHeightPx - cellPaddingPx * 2
    var endLine = startLine
    var height = 0
    while (endLine < totalLines) {
        val nextHeight = layouts.maxOf { measured ->
            val body = measured.body
            if (startLine >= body.lineCount) 0 else ceil(
                body.getLineBottom(minOf(endLine, body.lineCount - 1)) - body.getLineTop(startLine),
            ).toInt()
        }
        if (nextHeight > budget && (!force || endLine > startLine)) break
        height = nextHeight
        endLine++
    }
    if (endLine == startLine) return null
    val visibleCells = cells.mapIndexed { index, richText ->
        val body = layouts[index].body
        val start = if (startLine < body.lineCount) body.getLineStart(startLine) else richText.displayText.length
        val end = if (endLine < body.lineCount) body.getLineStart(endLine) else richText.displayText.length
        val cellStyle = style.copy(fontWeight = if (row.cells[index].header) FontWeight.SemiBold else style.fontWeight,
            textIndent = if (startLine == 0) style.textIndent else TextIndent.None)
        val measured = if (startLine == 0 && end == richText.displayText.length) layouts[index]
        else measureReaderText(richText, start, end, cellStyle, textMeasurer, density, cellWidth)
        ReaderTableSegmentCell(richText, start, end, measured)
    }
    var cellOffset = item.rootCodePointStart
    var firstVisibleOffset: Int? = null
    var positionIsExact = true
    visibleCells.forEach { cell ->
        if (firstVisibleOffset == null && cell.end > cell.start) {
            firstVisibleOffset = cellOffset + cell.richText.codePointOffsetAt(cell.start)
            positionIsExact = cell.richText.hasExactPositionAt(cell.start)
        }
        cellOffset += cell.richText.sourceCodePointLength + 1
    }
    return ReaderPageSegment(
        itemIndex = itemIndex,
        startCharacterIndex = startLine,
        endCharacterIndex = if (endLine >= totalLines) 0 else endLine,
        startCodePointOffset = firstVisibleOffset ?: item.rootCodePointStart,
        measuredHeightPx = height + cellPaddingPx * 2,
        tableCells = visibleCells,
        positionIsExact = positionIsExact,
    )
}

private fun measureFixedSegment(
    item: ReaderLayoutItem,
    itemIndex: Int,
    heightPx: Int,
    availableHeightPx: Int,
    force: Boolean,
): ReaderPageSegment? {
    if (heightPx > availableHeightPx && !force) return null
    return ReaderPageSegment(
        itemIndex = itemIndex,
        startCharacterIndex = 0,
        endCharacterIndex = 0,
        startCodePointOffset = item.rootCodePointStart,
        measuredHeightPx = heightPx,
    )
}

private fun measureImageSegment(
    item: ReaderLayoutItem,
    itemIndex: Int,
    imageSize: IntSize?,
    pageWidthPx: Int,
    pageHeightPx: Int,
    availableHeightPx: Int,
    force: Boolean,
): ReaderPageSegment? {
    val block = item.block as ReaderBlock.Image
    val sourceWidth = imageSize?.width?.takeIf { it > 0 } ?: block.width
    val sourceHeight = imageSize?.height?.takeIf { it > 0 } ?: block.height
    val aspectRatio = block.aspectRatio
    val measuredHeight = when {
        sourceWidth != null && sourceHeight != null ->
            (pageWidthPx.toLong() * sourceHeight / sourceWidth).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        aspectRatio != null ->
            (pageWidthPx.toDouble() / aspectRatio).coerceAtMost(pageHeightPx.toDouble()).toInt()
        else -> pageHeightPx / 3
    }.coerceIn(1, pageHeightPx)
    if (measuredHeight > availableHeightPx && !force) return null
    return ReaderPageSegment(
        itemIndex = itemIndex,
        startCharacterIndex = 0,
        endCharacterIndex = 0,
        startCodePointOffset = item.rootCodePointStart,
        measuredHeightPx = measuredHeight.coerceAtMost(pageHeightPx),
    )
}
