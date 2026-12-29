/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.reader.ui

import android.content.Context
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.Trace
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import org.tsuyomi.reader.engine.ReaderBoundary
import org.tsuyomi.reader.engine.ReaderPageIndex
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tsuyomi.reader.engine.ReaderDocumentSession
import org.tsuyomi.reader.engine.ReaderPresentation
import org.tsuyomi.shared.locator.ReaderLocator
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
    val projectedItem: ReaderLayoutItem? = null,
    val part: Int = 0,
    val partCount: Int = 1,
    val oversized: Boolean = false,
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

private class ReaderItemIndex(private val items: List<ReaderLayoutItem>) {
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
        // Plain long paragraphs and ruby continuations share a source root. Use their
        // actual source offsets; an annotation at the same offset still precedes its base.
        fun startOf(index: Int): Int {
            val item = items[index]
            return item.rootCodePointStart + (item.richText?.codePointOffsetAt(0) ?: 0)
        }
        var low = first
        var high = rootEndExclusive[blockIndex]
        while (low + 1 < high) {
            val mid = (low + high).ushr(1)
            if (startOf(mid) <= codePointOffset) low = mid else high = mid
        }
        while (low > first && (!items[low].canonical || startOf(low - 1) == startOf(low))) low--
        for (index in low until rootEndExclusive[blockIndex]) {
            val item = items[index]
            if (item.rootCodePointStart > codePointOffset) break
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
}

internal class ReaderPageLayout(
    val items: List<ReaderLayoutItem>,
    val pages: List<ReaderPage>,
    val artworkOnly: Boolean = false,
    val rightToLeft: Boolean = false,
    val pairArtwork: Boolean = false,
    val window: ReaderPageWindow? = null,
    val marginVertical: Dp = 0.dp,
    val marginHorizontal: Dp = 0.dp,
    source: ReaderPageLayout? = null,
) {
    // Only ruby projection changes the item index. Never share measured image slots.
    private val index: ReaderItemIndex = if (source != null && source.items === items) source.index else ReaderItemIndex(items)

    fun itemIndexFor(blockIndex: Int, codePointOffset: Int, includeLeadingDecoration: Boolean = false, preferBody: Boolean = false): Int =
        index.itemIndexFor(blockIndex, codePointOffset, includeLeadingDecoration, preferBody)

    // A remounted lazy item must use the same slot when restoring the scrub origin.
    val scrollImageRatios = HashMap<String, Float>()

    private val tableSegmentsByRoot by lazy(LazyThreadSafetyMode.NONE) { buildMap<Int, MutableList<Pair<Int, ReaderPageSegment>>> {
        pages.forEachIndexed { pageIndex, page ->
            page.segments.forEach { segment ->
                if (segment.tableCells.isNotEmpty()) {
                    val root = items[segment.itemIndex].rootBlockIndex
                    getOrPut(root) { ArrayList() }.add(pageIndex to segment)
                }
            }
        }
    } }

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
    val replyPostIds: Set<String>?,
) {
    // Hashing every nested block and signature again on the UI thread defeats precomputation.
    // Full immutable inputs still participate in the data class equality check.
    override fun hashCode(): Int = document.identity.hashCode()
}

private val readerLayoutItemsCache = object : LinkedHashMap<ReaderLayoutItemsKey, List<ReaderLayoutItem>>(8, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ReaderLayoutItemsKey, List<ReaderLayoutItem>>): Boolean = size > 8
}

private fun cachedReaderLayoutItems(key: ReaderLayoutItemsKey): List<ReaderLayoutItem>? =
    synchronized(readerLayoutItemsCache) { readerLayoutItemsCache[key] }

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
@Composable
internal fun ReaderMemoryPressure(owner: Any, release: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    DisposableEffect(context, owner) {
        val callback = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) onLowMemory()
            }

            override fun onLowMemory() {
                synchronized(readerLayoutItemsCache) { readerLayoutItemsCache.clear() }
                release()
            }
        }
        context.registerComponentCallbacks(callback)
        onDispose { context.unregisterComponentCallbacks(callback) }
    }
}

private fun prepareReaderLayoutItems(key: ReaderLayoutItemsKey): List<ReaderLayoutItem> {
    cachedReaderLayoutItems(key)?.let { return it }
    val items = readerLayoutItems(key.document.blocks, key.showPostHeaders, key.postPresentation, key.avatarLabel,
        key.signatureLabel, key.replyPostIds)
    return synchronized(readerLayoutItemsCache) { readerLayoutItemsCache.getOrPut(key) { items } }
}

/** Prepare pure document structure before a route publishes its native reader body. */
suspend fun precomputeReaderLayoutItems(context: Context, document: ReaderDocument, showPostHeaders: Boolean = true,
    postPresentation: List<ForumPostPresentation> = emptyList(), replyPostIds: Set<String>? = null) {
    prepareLayoutItems(context, document, showPostHeaders, postPresentation, replyPostIds)
}

private suspend fun prepareLayoutItems(context: Context, document: ReaderDocument, showPostHeaders: Boolean,
    postPresentation: List<ForumPostPresentation>, replyPostIds: Set<String>?): List<ReaderLayoutItem> {
    val key = ReaderLayoutItemsKey(document, showPostHeaders, postPresentation,
        context.resources.getString(R.string.reader_post_avatar), context.resources.getString(R.string.reader_post_signature), replyPostIds)
    return withContext(Dispatchers.Default) { prepareReaderLayoutItems(key) }
}

/** Resolve nested canonical targets with the same semantic projection and image selector as ReaderSurface. */
suspend fun prepareReaderLanding(context: Context, document: ReaderDocument, locator: ReaderLocator?, showPostHeaders: Boolean,
    postPresentation: List<ForumPostPresentation>, replyPostIds: Set<String>): ReaderBlock.Image? = withContext(Dispatchers.Default) {
    val items = prepareLayoutItems(context, document, showPostHeaders, postPresentation, replyPostIds)
    if (items.none { it.canonical && it.block is ReaderBlock.Image }) return@withContext null
    val position = ReaderDocumentSession(document, locator, ReaderPresentation.PAGED).position
    ReaderPageLayout(items, emptyList()).imageAt(position.blockIndex, position.characterOffset)
}

@Composable
internal fun rememberReaderLayoutItems(document: ReaderDocument, showPostHeaders: Boolean = true,
    postPresentation: List<ForumPostPresentation> = emptyList(), replyPostIds: Set<String>? = null): ReaderPreparedLayoutItems {
    val avatarLabel = androidx.compose.ui.res.stringResource(R.string.reader_post_avatar)
    val signatureLabel = androidx.compose.ui.res.stringResource(R.string.reader_post_signature)
    val key = remember(document, showPostHeaders, postPresentation, avatarLabel, signatureLabel, replyPostIds) {
        ReaderLayoutItemsKey(document, showPostHeaders, postPresentation, avatarLabel, signatureLabel, replyPostIds)
    }
    // Route loads hit the cache on frame one. Direct synchronous callers still mount this document,
    // never a previous body or a loading subtree; same-document presentation changes stay mounted.
    val prepared = remember(document) { mutableStateOf(ReaderPreparedLayoutItems(prepareReaderLayoutItems(key), 0L)) }
    LaunchedEffect(key) {
        val items = cachedReaderLayoutItems(key) ?: withContext(Dispatchers.Default) { prepareReaderLayoutItems(key) }
        if (prepared.value.items !== items) {
            prepared.value = ReaderPreparedLayoutItems(items, prepared.value.generation + 1L)
        }
    }
    return prepared.value
}

internal fun Density.readerImageControlsHeightPx(contentWidthPx: Int): Int {
    val side = 48.dp.roundToPx()
    return if (contentWidthPx < 2 * side) 2 * side else side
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
    scrollSource: ReaderPageLayout? = null,
): ReaderPageLayout {
    if (viewportSize.width == 0 || viewportSize.height == 0 || items.isEmpty()) return ReaderPageLayout.Empty
    val density = LocalDensity.current
    val artworkOnly = remember(document, items) {
        document.identity.book is BookIdentity.Local &&
            items.isNotEmpty() && items.all { it.block is ReaderBlock.Image }
    }
    val pairArtwork = document.presentation == ReaderDocumentPresentation.FIXED_IMAGE
    val horizontalMarginPx = if (artworkOnly) 0 else with(density) {
        // Two independent 48dp controls plus the two reply card insets.
        settings.horizontalMargin.dp.roundToPx().coerceAtMost(((viewportSize.width - 112.dp.roundToPx()) / 2).coerceAtLeast(0))
    }
    val paragraphSpacing = settings.paragraphSpacing.dp
    val dividerHeightPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }
    val cellPaddingPx = with(density) { 4.dp.roundToPx() }
    val availableWidth = (viewportSize.width - horizontalMarginPx * 2).coerceAtLeast(0)
    val columnWidth = if (dual && (!artworkOnly || pairArtwork && items.size > 1)) {
        ((availableWidth - horizontalMarginPx).coerceAtLeast(0) / 2)
    } else {
        availableWidth
    }
    val verticalMarginPx = if (artworkOnly) 0 else with(density) {
        // Budget the narrowest reply body in this column before spending space on margins.
        val inset = 8.dp.roundToPx()
        val minImageGroup = readerImageControlsHeightPx(columnWidth - 2 * inset) + inset + 1
        settings.verticalMargin.dp.roundToPx().coerceAtMost(((viewportSize.height - minImageGroup) / 2).coerceAtLeast(0))
    }
    val pageHeight = (viewportSize.height - verticalMarginPx * 2).coerceAtLeast(0)
    if (columnWidth == 0 || pageHeight == 0) return ReaderPageLayout.Empty
    // Plain scroll content measures visible rows in the list. Only ruby continuations need
    // a second, viewport-wide text measurer before that list can be mounted.
    val needsRubyLayout = !enabled && remember(items, columnWidth, pageHeight, settings.fontSize,
        density.density, density.fontScale) {
        val fontPx = with(density) { settings.fontSize.sp.toPx() }
        items.any { it.needsRubyPreparation(fontPx, columnWidth, pageHeight) }
    }
    val textMeasurer = if (enabled || needsRubyLayout) rememberTextMeasurer() else null
    val bodyStyle = readerBodyStyle(settings)
    val headingStyle = readerHeadingStyle(settings)
    val resolvedFont = androidx.compose.ui.platform.LocalFontFamilyResolver.current.resolve(
        bodyStyle.fontFamily, bodyStyle.fontWeight ?: FontWeight.Normal).value
    val preparedItems = remember(items, needsRubyLayout, textMeasurer, resolvedFont, bodyStyle, headingStyle,
        columnWidth, pageHeight, density.density, density.fontScale) {
        val fontPx = with(density) { settings.fontSize.sp.toPx() }
        // Paged projection is local to a source slot; no native ruby work precedes a direct seek.
        if (needsRubyLayout) {
            val measurer = requireNotNull(textMeasurer)
            Trace.beginSection("Tsuyomi.Reader.prepareRuby")
            try {
                buildList {
                    for (item in items) {
                        if (item.needsRubyPreparation(fontPx, columnWidth, pageHeight)) {
                            addAll(prepareReaderRubyItems(listOf(item), bodyStyle, headingStyle, measurer, density, columnWidth, pageHeight))
                        } else add(item)
                    }
                }
            } finally {
                Trace.endSection()
            }
        } else items
    }
    // Pixel objects and paint colours never participate in the native layout key.
    return remember(enabled, document, dual, preparedItems, scrollSource, textMeasurer, resolvedFont, bodyStyle, headingStyle,
        columnWidth, pageHeight, paragraphSpacing, dividerHeightPx, cellPaddingPx, density.density,
        density.fontScale, horizontalMarginPx, verticalMarginPx) {
        if (!enabled) return@remember ReaderPageLayout(preparedItems, emptyList(), artworkOnly = artworkOnly,
            marginHorizontal = with(density) { horizontalMarginPx.toDp() },
            marginVertical = with(density) { verticalMarginPx.toDp() }, source = scrollSource)
        val port = ReaderPageWindow(preparedItems, requireNotNull(textMeasurer), density, bodyStyle, headingStyle,
            columnWidth, pageHeight, paragraphSpacing, dividerHeightPx, cellPaddingPx,
            artworkOnly, if (dual && (!artworkOnly || pairArtwork)) 2 else 1, imageSizesPx)
        ReaderPageLayout(preparedItems, port.pages, artworkOnly,
            document.readingDirection == ReaderReadingDirection.RTL, pairArtwork, port,
            with(density) { verticalMarginPx.toDp() }, with(density) { horizontalMarginPx.toDp() })
    }
}

private fun ReaderLayoutItem.needsRubyPreparation(fontPx: Float, columnWidth: Int, pageHeight: Int): Boolean {
    fun needsPreparation(text: ReaderRichText): Boolean = text.rubies.any { ruby ->
        ruby.annotations.size > 1 || ruby.base.length * fontPx * 2f >= columnWidth * 0.85f ||
            ruby.annotations.any { it.text.length * fontPx >= columnWidth * 0.85f } ||
            fontPx * 3.5f >= pageHeight * 0.85f
    }
    return richText?.let(::needsPreparation) == true || tableCells.orEmpty().any(::needsPreparation)
}

@Composable
internal fun readerBodyStyle(settings: ReaderSettingsUiState): TextStyle = MaterialTheme.typography.bodyLarge.copy(
    color = androidx.compose.ui.graphics.Color.Unspecified,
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
    color = androidx.compose.ui.graphics.Color.Unspecified,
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


private data class ReaderTextPlanKey(val text: ReaderRichText, val style: TextStyle, val widthPx: Int, val cellIndex: Int = -1)

/** A mounted spread is an immutable interval, never a guessed global page number. */
internal class ReaderSpread(
    val start: ReaderBoundary,
    val end: ReaderBoundary,
    val pages: List<ReaderPage>,
    val requestedPosition: Pair<Int, Int>? = null,
) {
    val first get() = pages.first()
    fun contains(item: Int) = item >= start.item && (item < end.item || item == end.item && end.offset > 0)
}

/** Main-owner LayoutPort. Only summaries survive count work; native plans and neighbours are bounded. */
internal class ReaderPageWindow(
    private val items: List<ReaderLayoutItem>,
    val textMeasurer: TextMeasurer,
    private val density: Density,
    private val bodyStyle: TextStyle,
    private val headingStyle: TextStyle,
    val pageWidthPx: Int,
    private val pageHeightPx: Int,
    private val paragraphSpacing: Dp,
    private val dividerHeightPx: Int,
    private val cellPaddingPx: Int,
    private val artworkOnly: Boolean,
    private val step: Int,
    initialSizes: Map<String, IntSize>,
) {
    private val textPlans = object : LinkedHashMap<ReaderTextPlanKey, MeasuredReaderText>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ReaderTextPlanKey, MeasuredReaderText>) = size > 32
    }
    private val end = ReaderBoundary(items.size)
    private val index = ReaderPageIndex(end)
    private val imageItems = buildMap<String, Int> {
        if (!artworkOnly) items.forEachIndexed { i, item -> (item.block as? ReaderBlock.Image)?.let { put(it.blockId, i) } }
    }
    private val imageHeights = imageItems.mapValuesTo(HashMap()) { (id, i) -> imageHeight(items[i], initialSizes[id]) }
    private var trimmed = false

    fun trimMemory() {
        trimmed = true
        forward.clear()
        reverse.clear()
        textPlans.clear()
        rubyParts.clear()
    }
    private val forward = LinkedHashMap<ReaderBoundary, ReaderSpread>()
    private val reverse = LinkedHashMap<ReaderBoundary, ReaderSpread>()
    // Exclusive end -> actual column starts. Unlike a spread these own no drawing plans.
    private val landedColumns = HashMap<ReaderBoundary, List<ReaderBoundary>>()
    var count by mutableIntStateOf(0)
        private set
    var revision by mutableIntStateOf(0)
        private set

    /** Explicit complete-plan traversal (measured E-ink stops and geometry consumers). */
    val pages = object : AbstractList<ReaderPage>() {
        override val size: Int get() { finish(); return index.size }
        override fun get(index: Int): ReaderPage {
            finish()
            return measure(this@ReaderPageWindow.index[index]).first
        }
    }

    private fun imageHeight(item: ReaderLayoutItem, size: IntSize?): Int {
        val available = (pageHeightPx - with(density) { item.bottomInset.roundToPx() }).coerceAtLeast(1)
        val width = item.contentWidth(pageWidthPx, density)
        val controls = if (item.canonical) density.readerImageControlsHeightPx(width) else 0
        return controls + imageHeightPx(item.block as ReaderBlock.Image, size, width, (available - controls).coerceAtLeast(1))
    }

    fun learn(sizes: Map<String, IntSize>, pinned: ReaderSpread?) {
        var earliest = items.size
        var latest = -1
        for ((id, size) in sizes) {
            val i = imageItems[id] ?: continue
            if (pinned?.contains(i) == true) continue
            val height = imageHeight(items[i], size)
            if (imageHeights.put(id, height) != height) {
                earliest = minOf(earliest, i)
                latest = maxOf(latest, i)
            }
        }
        if (earliest == items.size) return
        index.invalidateFrom(earliest, latest)
        landedColumns.entries.removeAll { (end, starts) -> starts.first().item <= latest && end.item >= earliest }
        forward.clear()
        reverse.clear()
        count = 0
        revision++
    }

    private fun extend() {
        val next = measure(index.next).second
        index.append(next)
        if (index.complete) count = index.size
    }

    fun finish() { while (!index.complete) extend() }

    suspend fun backfill() {
        while (!index.complete && !trimmed) {
            withFrameNanos { }
            // A foreground turn can finish the prefix while this frame is suspended.
            if (!trimmed && !index.complete) extend()
        }
    }

    fun number(spread: ReaderSpread?): Int? {
        if (spread == null || count == 0) return null
        val page = index.pageAt(spread.start) ?: return null
        if (page % step != 0 || index[page] != spread.start ||
            index[minOf(page + step, count)] != spread.end) return null
        if (spread.pages.size == 2 && after(spread.first) != index[page + 1]) return null
        return page
    }

    fun atEnd(spread: ReaderSpread) = spread.end == end
    fun atStart(spread: ReaderSpread) = spread.start == ReaderBoundary(0)

    fun seekPage(page: Int): ReaderSpread = from(index[page])

    fun resolve(item: Int, codePointOffset: Int): ReaderSpread {
        val target = nativeBoundary(item, codePointOffset)
        // A nearby restore may already fit on the opening spread. Never scan to a far item.
        if (index.size == 0 && item <= step + 1) {
            val opening = from(index.next)
            if (target < opening.end) return opening
        }
        val known = index.pageAt(target)
        if (known != null) return from(index[known / step * step])
        if (target.offset == 0 && target.part == 0 && item > 0) {
            var leading = item
            while (leading > 0 && !items[leading - 1].canonical &&
                items[leading - 1].rootBlockIndex == items[item].rootBlockIndex) leading--
            if (leading < item) {
                val grouped = from(ReaderBoundary(leading))
                if (grouped.end > target) return grouped
            }
        }
        return from(target)
    }

    fun adjacent(spread: ReaderSpread, direction: Int): ReaderSpread? {
        if (direction > 0) {
            if (atEnd(spread)) return null
            return forward[spread.end] ?: from(spread.end)
        }
        if (atStart(spread)) return null
        reverse[spread.start]?.let { return it }
        landedColumns[spread.start]?.let { starts ->
            val pages = ArrayList<ReaderPage>(starts.size)
            for (column in starts.indices) {
                val limit = starts.getOrNull(column + 1) ?: spread.start
                val (page, next) = measure(starts[column], limit)
                if (next != limit) return@let
                pages.add(page)
            }
            return ReaderSpread(starts.first(), spread.start, pages)
        }
        val previous = index.pageAt(spread.start)?.takeIf { index[it] == spread.start && it % step == 0 }
            ?: index.size.takeIf { index.next == spread.start && it % step == 0 }
        if (previous != null && previous >= step) {
            val candidate = from(index[previous - step])
            if (candidate.end == spread.start) return candidate
        }
        val pages = ArrayList<ReaderPage>(step)
        var cursor = spread.start
        repeat(step) {
            if (cursor > ReaderBoundary(0)) {
                val (start, page) = before(cursor) ?: return null
                if (start >= cursor || after(page) != cursor) return null
                pages.add(0, page)
                cursor = start
            }
        }
        return ReaderSpread(cursor, spread.start, pages)
    }

    /** Keep the exact reverse edge, including a truncated page ending at a direct seek. */
    fun pin(spread: ReaderSpread, previous: ReaderSpread? = null) {
        fun rememberColumns(value: ReaderSpread) {
            val known = landedColumns[value.end]
            if (known != null && known.first() == value.start && known.size == value.pages.size &&
                (known.size == 1 || known[1] == after(value.first))) return
            landedColumns[value.end] = if (value.pages.size == 1) listOf(value.start)
                else listOf(value.start, after(value.first))
        }
        rememberColumns(spread)
        if (previous != null && previous.end == spread.start) rememberColumns(previous)
        val retainedForward = if (!trimmed) forward[spread.end]?.takeIf { it.start == spread.end } else null
        val retainedReverse = if (!trimmed) reverse[spread.start]?.takeIf { it.end == spread.start } else null
        forward.clear()
        reverse.clear()
        fun add(value: ReaderSpread) {
            forward[value.start] = value
            reverse[value.end] = value
        }
        add(spread)
        if (!trimmed && previous != null && (previous.end == spread.start || spread.end == previous.start)) add(previous)
        retainedForward?.let(::add)
        retainedReverse?.let(::add)
    }

    suspend fun prepareNeighbours(spread: ReaderSpread, direction: Int) {
        if (trimmed) return
        // A restoration may not have come through pin(). Do not accumulate old seek windows.
        val prior = reverse[spread.start] ?: forward[spread.end]
        pin(spread, prior)
        for (delta in intArrayOf(direction, -direction)) {
            val cached = if (delta > 0) forward[spread.end] != null else reverse[spread.start] != null
            if (cached) continue
            withFrameNanos { }
            if (trimmed) return
            val neighbour = adjacent(spread, delta) ?: continue
            forward[neighbour.start] = neighbour
            reverse[neighbour.end] = neighbour
        }
    }

    private fun from(start: ReaderBoundary): ReaderSpread {
        val result = ArrayList<ReaderPage>(step)
        var cursor = start
        repeat(step) {
            if (cursor < end) {
                val (page, next) = measure(cursor)
                result.add(page)
                // Only a real forward measurement at the contiguous frontier proves a page.
                // Backfill must not repeat this work after preparing the next spread.
                if (cursor == index.next) {
                    index.append(next)
                    if (index.complete) count = index.size
                }
                cursor = next
            }
        }
        return ReaderSpread(start, cursor, result)
    }

    private val rubyParts = object : LinkedHashMap<Int, List<ReaderLayoutItem>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<ReaderLayoutItem>>) = size > 8
    }
    val preparedRubyCount: Int get() = rubyParts.size

    private fun projection(index: Int): List<ReaderLayoutItem>? {
        val source = items[index]
        if (source.richText?.rubies.isNullOrEmpty() && source.tableCells.orEmpty().none { it.rubies.isNotEmpty() }) return null
        return rubyParts.getOrPut(index) {
            prepareReaderRubyItems(listOf(source), bodyStyle, headingStyle, textMeasurer, density, pageWidthPx, pageHeightPx)
        }
    }

    private fun nativeText(item: ReaderLayoutItem, cell: Int = -1): MeasuredReaderText {
        val contentWidth = item.contentWidth(pageWidthPx, density)
        val style: TextStyle
        val width: Int
        val text: ReaderRichText
        if (cell >= 0) {
            text = requireNotNull(item.tableCells)[cell]
            val row = (item.block as ReaderBlock.Table).rows[requireNotNull(item.tableRowIndex)]
            style = if (row.cells[cell].header) bodyStyle.copy(fontWeight = FontWeight.SemiBold) else bodyStyle
            width = readerTableColumnWidthPx(item, contentWidth, bodyStyle, density) - cellPaddingPx * 2
        } else {
            text = requireNotNull(item.richText)
            val base = item.textStyle(bodyStyle, headingStyle)
            style = if (item.continuation) base.copy(textIndent = TextIndent.None) else base
            val quote = if (item.block is ReaderBlock.Quote) with(density) { 8.dp.roundToPx() * 2 } else 0
            width = (contentWidth - quote - readerListMarkerWidthPx(item, base, textMeasurer, density)).coerceAtLeast(1)
        }
        return textPlans.getOrPut(ReaderTextPlanKey(text, style, width, cell)) {
            measureReaderText(text, 0, text.displayText.length, style, textMeasurer, density, width)
        }
    }

    private fun nativeBoundary(i: Int, offset: Int): ReaderBoundary {
        val projection = projection(i)
        var local = offset - items[i].rootCodePointStart
        val part = projection?.indexOfFirst { fragment ->
            val text = fragment.richText
            if (text != null) text.codePointOffsetAt(0) == local || text.containsCodePointOffset(local)
            else {
                var cursor = local
                fragment.tableCells.orEmpty().any { cell ->
                    val hit = cell.displayText.isNotEmpty() && (cell.codePointOffsetAt(0) == cursor || cell.containsCodePointOffset(cursor))
                    cursor -= cell.sourceCodePointLength + 1
                    hit
                }
            }
        }?.coerceAtLeast(0) ?: 0
        val item = projection?.get(part) ?: items[i]
        if (item.richText != null && local > item.richText.codePointOffsetAt(0)) {
            val text = nativeText(item).body
            val lastCharacter = (text.layoutInput.text.length - 1).coerceAtLeast(0)
            val line = text.getLineForOffset(item.richText.displayOffsetAt(local).coerceAtMost(lastCharacter))
            return ReaderBoundary(i, text.getLineStart(line), part)
        }
        for ((column, cell) in item.tableCells.orEmpty().withIndex()) {
            if (local <= cell.sourceCodePointLength) {
                val text = nativeText(item, column).body
                return ReaderBoundary(i, text.getLineForOffset(cell.displayOffsetAt(local)), part)
            }
            local -= cell.sourceCodePointLength + 1
        }
        return ReaderBoundary(i, part = part)
    }

    /** Pack backwards to the same exclusive boundary. Probe only the last item's native lines
     * and as many preceding items as can fit; never paginate from chapter start to find a predecessor. */
    private fun before(limit: ReaderBoundary): Pair<ReaderBoundary, ReaderPage>? {
        var i = limit.item
        var part = if (limit.offset > 0) limit.part else limit.part - 1
        var best: Pair<ReaderBoundary, ReaderPage>? = null
        while (i >= 0) {
            if (part < 0) {
                i--
                if (i < 0) break
                part = projection(i)?.lastIndex ?: 0
            }
            val start = ReaderBoundary(i, part = part)
            val full = measure(start, limit)
            if (full.second == limit) {
                best = start to full.first
                if (artworkOnly || full.first.segments.sumOf { it.measuredHeightPx } >= pageHeightPx) break
                part--
                continue
            }
            val item = projection(i)?.get(part) ?: items[i]
            val atLimit = i == limit.item && part == limit.part
            val text = if (item.richText == null) null else nativeText(item).body
            val lines = when {
                text != null -> if (atLimit) text.getLineForOffset(limit.offset) else text.lineCount
                item.tableCells != null -> if (atLimit) limit.offset else
                    item.tableCells.indices.maxOf { nativeText(item, it).body.lineCount }
                else -> 1
            }
            var low = 1
            var high = lines - 1
            while (low <= high) {
                val mid = (low + high).ushr(1)
                val candidate = ReaderBoundary(i, text?.getLineStart(mid) ?: mid, part)
                val measured = measure(candidate, limit)
                if (measured.second == limit) {
                    best = candidate to measured.first
                    high = mid - 1
                } else low = mid + 1
            }
            break
        }
        return best
    }

    private fun after(page: ReaderPage): ReaderBoundary {
        val last = page.segments.last()
        return when {
            !last.completes(last.projectedItem ?: items[last.itemIndex]) ->
                ReaderBoundary(last.itemIndex, last.endCharacterIndex, last.part)
            last.part + 1 < last.partCount -> ReaderBoundary(last.itemIndex, part = last.part + 1)
            else -> ReaderBoundary(last.itemIndex + 1)
        }
    }

    private fun measure(start: ReaderBoundary, limit: ReaderBoundary = end): Pair<ReaderPage, ReaderBoundary> {
        var itemIndex = start.item
        var characterIndex = start.offset
        var part = start.part
        if (artworkOnly) {
            val item = items[itemIndex]
            val segment = ReaderPageSegment(itemIndex, 0, 0, item.rootCodePointStart, pageHeightPx)
            return ReaderPage(listOf(segment), item.rootBlockIndex, item.rootCodePointStart) to ReaderBoundary(itemIndex + 1)
        }
        val segments = ArrayList<ReaderPageSegment>()
        var remainingHeight = pageHeightPx
        while (itemIndex < limit.item || itemIndex == limit.item &&
            (part < limit.part || part == limit.part && characterIndex < limit.offset)) {
            val projection = projection(itemIndex)
            val item = projection?.get(part) ?: items[itemIndex]
            val partLimit = if (itemIndex == limit.item && part == limit.part) limit.offset else Int.MAX_VALUE
            val spacing = with(density) { item.spacingBefore(segments.isEmpty(), paragraphSpacing).roundToPx() }
            val bottom = with(density) { item.bottomInset.roundToPx() }
            val availableHeight = remainingHeight - spacing - bottom
            val contentWidth = item.contentWidth(pageWidthPx, density)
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
                    pageWidthPx = contentWidth,
                    pageHeightPx = pageHeightPx,
                    availableHeightPx = availableHeight,
                    cellPaddingPx = cellPaddingPx,
                    force = forceFirst,
                    lastLineExclusive = partLimit,
                )
                ReaderLayoutItemKind.CONTENT -> when (val block = item.block) {
                    is ReaderBlock.Image -> {
                        val desired = imageHeights.getValue(block.blockId)
                        val withHeader = segments.lastOrNull()?.let { items[it.itemIndex].postHeader } == true &&
                            segments.size == 1 && availableHeight >= density.readerImageControlsHeightPx(contentWidth) + 1
                        measureFixedSegment(item, itemIndex, if (withHeader) minOf(desired, availableHeight) else desired,
                            availableHeight, forceFirst)
                    }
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
                        style = item.textStyle(bodyStyle, headingStyle),
                        textMeasurer = textMeasurer,
                        textPlans = textPlans,
                        density = density,
                        pageWidthPx = contentWidth,
                        availableHeightPx = availableHeight,
                        forceOneLine = forceFirst,
                        limit = partLimit,
                    )
                }
                ReaderLayoutItemKind.NOTE_HEADER,
                ReaderLayoutItemKind.POST_HEADER,
                -> measureTextSegment(
                    item = item,
                    itemIndex = itemIndex,
                    startCharacterIndex = characterIndex,
                    style = item.textStyle(bodyStyle, headingStyle),
                    textMeasurer = textMeasurer,
                    textPlans = textPlans,
                    density = density,
                    pageWidthPx = contentWidth,
                    availableHeightPx = availableHeight,
                    forceOneLine = forceFirst,
                    limit = partLimit,
                )
            } ?: break
            val next = items.getOrNull(itemIndex + 1)
            if (!forceFirst && item.postHeader && segment.completes(item) && next?.block is ReaderBlock.Image &&
                next.rootBlockIndex == item.rootBlockIndex && itemIndex + 1 < limit.item) {
                val gap = with(density) { next.spacingBefore(false, paragraphSpacing).roundToPx() + next.bottomInset.roundToPx() }
                if (segment.measuredHeightPx + gap + imageHeights.getValue(next.block.blockId) > availableHeight) break
            }
            if (!forceFirst && item.kind != ReaderLayoutItemKind.CONTENT && item.richText != null &&
                segment.endCharacterIndex >= item.richText.displayText.length &&
                next != null && next.rootBlockIndex == item.rootBlockIndex && next.richText != null
            ) {
                val nextText = this.projection(itemIndex + 1)?.first() ?: next
                val following = measureTextSegment(nextText, itemIndex + 1, 0, nextText.textStyle(bodyStyle, headingStyle),
                    textMeasurer, textPlans, density, nextText.contentWidth(pageWidthPx, density), availableHeightPx = 0, forceOneLine = true)
                val gap = with(density) { next.spacingBefore(false, paragraphSpacing).roundToPx() }
                if (following != null) {
                    val inset = if (following.completes(next)) with(density) { next.bottomInset.roundToPx() } else 0
                    if (segment.measuredHeightPx + gap + following.measuredHeightPx + inset > availableHeight) break
                }
            }

            segments += if (projection == null && segment.measuredHeightPx <= availableHeight) segment
                else segment.copy(projectedItem = projection?.get(part), part = part, partCount = projection?.size ?: 1,
                    oversized = segment.measuredHeightPx > availableHeight)
            remainingHeight -= spacing + segment.measuredHeightPx
            val itemComplete = segment.completes(item)
            if (itemComplete) {
                remainingHeight -= bottom
                if (projection != null && part < projection.lastIndex) part++
                else {
                    itemIndex++
                    part = 0
                }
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
        val page = ReaderPage(
            segments = segments,
            startBlockIndex = firstItem.rootBlockIndex,
            startCodePointOffset = if (canonical == null) firstItem.rootCodePointStart else first.startCodePointOffset,
            positionIsExact = canonical != null && first.positionIsExact,
            hasCanonicalContent = canonical != null,
        )
        return page to after(page)
    }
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
    limit: Int = Int.MAX_VALUE,
): ReaderPageSegment? {
    val richText = item.richText ?: return null
    val displayText = richText.displayText
    val minimumHeight = with(density) { item.headerHeight.roundToPx() }
    if (!forceOneLine && (availableHeightPx <= 0 || availableHeightPx < minimumHeight)) return null
    val quotePadding = if (item.block is ReaderBlock.Quote) with(density) { 8.dp.roundToPx() * 2 } else 0
    val markerWidth = readerListMarkerWidthPx(item, style, textMeasurer, density)
    val width = (pageWidthPx - quotePadding - markerWidth).coerceAtLeast(1)
    val segmentStyle = if (startCharacterIndex == 0 && !item.continuation) style else style.copy(textIndent = TextIndent.None)
    val planStyle = if (item.continuation) style.copy(textIndent = TextIndent.None) else style
    val measured = textPlans.getOrPut(ReaderTextPlanKey(richText, planStyle, width)) {
        measureReaderText(richText, 0, displayText.length, planStyle, textMeasurer, density, width)
    }
    val result = measured.body
    if (item.postHeader && !forceOneLine && result.size.height > availableHeightPx) return null
    val firstLine = result.getLineForOffset(startCharacterIndex)
    val top = result.getLineTop(firstLine)
    var lastFittingLine = -1
    val lineLimit = if (limit < displayText.length) result.getLineForOffset(limit) else result.lineCount
    for (line in firstLine until lineLimit) {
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
    var endCharacterIndex = if (lastFittingLine == result.lineCount - 1) displayText.length
        else result.getLineEnd(lastFittingLine, visibleEnd = false)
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
    if (richText.rubies.isNotEmpty() && lastFittingLine < lineLimit - 1 &&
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
        val maxCandidateLine = minOf(lineLimit - 1,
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
        measuredHeightPx = maxOf(minimumHeight, fitted.body.size.height + quotePadding),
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
    lastLineExclusive: Int,
): ReaderPageSegment? {
    if (availableHeightPx <= 0 && !force) return null
    val cells = item.tableCells.orEmpty()
    if (cells.isEmpty()) return null
    val cellWidth = readerTableColumnWidthPx(item, pageWidthPx, style, density) - cellPaddingPx * 2
    val row = (item.block as ReaderBlock.Table).rows[item.tableRowIndex ?: return null]
    val layouts = cells.mapIndexed { index, richText ->
        val cellStyle = style.copy(fontWeight = if (row.cells[index].header) FontWeight.SemiBold else style.fontWeight)
        textPlans.getOrPut(ReaderTextPlanKey(richText, cellStyle, cellWidth, cellIndex = index)) {
            measureReaderText(richText, 0, richText.displayText.length, cellStyle, textMeasurer, density, cellWidth)
        }
    }
    val totalLines = layouts.maxOf { it.body.lineCount }
    val startLine = startCharacterIndex
    val budget = availableHeightPx - cellPaddingPx * 2
    var endLine = startLine
    var height = 0
    while (endLine < minOf(totalLines, lastLineExclusive)) {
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

private fun imageHeightPx(
    block: ReaderBlock.Image,
    imageSize: IntSize?,
    pageWidthPx: Int,
    pageHeightPx: Int,
): Int {
    val sourceWidth = imageSize?.width?.takeIf { it > 0 } ?: block.width
    val sourceHeight = imageSize?.height?.takeIf { it > 0 } ?: block.height
    val aspectRatio = block.aspectRatio
    return when {
        sourceWidth != null && sourceHeight != null ->
            (pageWidthPx.toLong() * sourceHeight / sourceWidth).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        aspectRatio != null ->
            (pageWidthPx.toDouble() / aspectRatio).coerceAtMost(pageHeightPx.toDouble()).toInt()
        else -> pageHeightPx / 3
    }.coerceIn(1, pageHeightPx)
}
