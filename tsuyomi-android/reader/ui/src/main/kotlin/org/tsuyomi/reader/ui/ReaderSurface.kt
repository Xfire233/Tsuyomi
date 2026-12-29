/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.reader.ui

import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.getTextLayoutResult
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntSize
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.CoroutineScope
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.components.HostMediaImage
import org.tsuyomi.core.ui.components.EInkGrayscaleColorFilter
import org.tsuyomi.core.ui.components.TsuyomiExtendedFab
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.components.TsuyomiVisibility
import org.tsuyomi.core.ui.components.TsuyomiVisibilityEdge
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.core.ui.theme.TsuyomiDarkColorScheme
import org.tsuyomi.core.ui.theme.TsuyomiLightColorScheme
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.reader.engine.FrozenPreviewPlan
import org.tsuyomi.reader.engine.LayoutKey
import org.tsuyomi.core.ui.components.animateTsuyomiPageTurn
import org.tsuyomi.reader.engine.PreviewRelease
import org.tsuyomi.reader.engine.PreviewSession
import org.tsuyomi.reader.engine.PreviewTarget
import org.tsuyomi.reader.engine.PreviewVisualWitness
import org.tsuyomi.reader.engine.ReaderEpochs
import org.tsuyomi.reader.engine.ReaderPresentation
import org.tsuyomi.reader.engine.ReaderDocumentSession
import org.tsuyomi.reader.engine.ReaderAdjacentNavigation
import org.tsuyomi.reader.engine.effectiveReaderPresentation
import org.tsuyomi.shared.locator.namesSameBookmarkPositionAs
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.sourcecontract.ReaderInlineKind
import org.tsuyomi.shared.sourcecontract.ReaderLinkTarget
import org.tsuyomi.shared.sourcecontract.targetForAnchor
import org.tsuyomi.shared.sourcecontract.targetForNote
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.canonicalAnchorText
import org.tsuyomi.core.ui.theme.TsuyomiEInkColorScheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.ReaderNavigationCountUnit
import org.tsuyomi.shared.sourcecontract.ReaderReadingDirection
import org.tsuyomi.shared.sourcecontract.ReaderDocumentPresentation
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.style.TextOverflow
import org.tsuyomi.core.ui.components.TsuyomiIconButton
import org.tsuyomi.reader.engine.ReaderSessionCoordinator
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.focus.onFocusChanged

private fun CoverUiState?.pixels() = when (this) {
    is CoverUiState.Ready -> bitmap
    is CoverUiState.StaleReady -> bitmap
    else -> null
}

private fun CoverUiState?.failed() = this is CoverUiState.Failed || this is CoverUiState.Absent || this is CoverUiState.Fallback

private class ReaderHeldSeek {
    var previewTarget: Int? = null
    var previewSpread: ReaderSpread? = null
    var previewRevision: Int = -1
    var commitSequence: Long = -1L
    var commitSpread: ReaderSpread? = null
    var commitRevision: Int = -1

    fun clearPreview() {
        previewTarget = null
        previewSpread = null
        previewRevision = -1
    }

    fun clearAll() {
        clearPreview()
        commitSequence = -1L
        commitSpread = null
        commitRevision = -1
    }
}

private fun ReaderSpread.targetPage(layout: ReaderPageLayout, root: Int, offset: Int): ReaderPage? {
    val item = layout.itemIndexFor(root, offset, preferBody = true)
    return pages.lastOrNull { page -> page.segments.any { segment ->
        segment.itemIndex == item && segment.startCodePointOffset <= offset
    } } ?: pages.firstOrNull { page -> page.segments.any { it.itemIndex == item } }
}

internal fun ReaderPageLayout.imageAt(root: Int, offset: Int): ReaderBlock.Image? {
    val item = items.getOrNull(itemIndexFor(root, offset, preferBody = true)) ?: return null
    return if (item.canonical) item.block as? ReaderBlock.Image else null
}

private class ReaderJump(val block: Int, val offset: Int, val persist: Boolean, val adjacent: Int?)

private class ReaderPendingTarget(
    val image: ReaderBlock.Image,
    val spread: ReaderSpread?,
    val command: ReaderSessionCoordinator.Command? = null,
    val jump: ReaderJump? = null,
)

/** A foreground interest, not another image loader. Transfer to the body in the same frame. */
@Composable
private fun ReaderTargetInterest(image: ReaderBlock.Image?, onVisible: (ReaderBlock.Image) -> Unit) {
    if (image == null) return
    val owner = LocalReaderImageVisibilityOwner.current ?: return
    val release = LocalReaderImageHidden.current
    DisposableEffect(owner, image) {
        owner.mount(image, onVisible, release)
        onDispose { owner.unmount(image) }
    }
}

@Composable
private fun ReaderTargetStatus(image: ReaderBlock.Image, failed: Boolean, skipped: Int,
    onRetry: () -> Unit, modifier: Modifier) {
    val name = image.altText ?: stringResource(R.string.reader_illustration)
    Surface(modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.padding(horizontal = TsuyomiSpacing.Sm), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f, fill = false).padding(vertical = TsuyomiSpacing.Xs)) {
                Text(stringResource(if (failed) R.string.reader_target_failed else R.string.reader_target_loading, name),
                    style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (skipped > 0) Text(stringResource(R.string.reader_target_skipped, skipped),
                    style = MaterialTheme.typography.labelMedium)
            }
            if (failed) TsuyomiButton(stringResource(R.string.reader_target_retry), onRetry,
                modifier = Modifier.testTag("reader-target-retry"), style = TsuyomiButtonStyle.TEXT)
        }
    }
}

/** References canonical body images only; presentation avatars/signatures never enter this list. */
private class ReaderIllustrations(document: ReaderDocument) {
    val artworkOnly = document.identity.book is BookIdentity.Local && document.blocks.all { it is ReaderBlock.Image }
    val images by lazy(LazyThreadSafetyMode.NONE) { collectImages(document) }
    private fun collectImages(document: ReaderDocument) = buildList<ReaderBlock.Image> {
        fun append(blocks: List<ReaderBlock>) {
            for (block in blocks) when (block) {
                is ReaderBlock.Image -> add(block)
                is ReaderBlock.Post -> append(block.blocks)
                is ReaderBlock.Note -> append(block.blocks)
                is ReaderBlock.Listing -> block.items.forEach { append(it.blocks) }
                else -> Unit
            }
        }
        if (!artworkOnly) append(document.blocks)
    }
    private val indices by lazy(LazyThreadSafetyMode.NONE) {
        buildMap { images.forEachIndexed { index, image -> put(image.blockId, index) } }
    }
    var selected by mutableStateOf<Int?>(null)
    var returnFocus by mutableStateOf<Int?>(null)
    var onOpening: (() -> Boolean)? = null
    fun open(index: Int) {
        if (onOpening?.invoke() == true) {
            returnFocus = index
            selected = index
        }
    }
    fun index(block: ReaderBlock.Image): Int? = indices[block.blockId]?.takeIf { images[it] == block }
}

private val LocalReaderIllustrations = compositionLocalOf<ReaderIllustrations?> { null }
private val LocalReaderControlsActive = compositionLocalOf<() -> Boolean> { { true } }
private class ReaderImageVisibilityOwner(
    private val scope: CoroutineScope,
    val document: ReaderDocument,
) {
    private class MountedImage(val block: ReaderBlock.Image, var count: Int, var release: (ReaderBlock.Image) -> Unit)
    private val mounted = HashMap<String, MountedImage>()
    private var closed = false
    private var hiddenRelease: Job? = null

    fun mount(block: ReaderBlock.Image, request: (ReaderBlock.Image) -> Unit, release: (ReaderBlock.Image) -> Unit) {
        if (closed) return
        val previous = mounted[block.blockId]
        if (previous != null) {
            if (previous.count == 0) previous.release = release
            previous.count++
        } else {
            mounted[block.blockId] = MountedImage(block, 1, release)
            request(block)
        }
    }

    fun unmount(block: ReaderBlock.Image) {
        if (closed) return
        val current = mounted[block.blockId] ?: return
        current.count--
        if (current.count == 0 && hiddenRelease == null) {
            hiddenRelease = scope.launch {
                withFrameNanos { }
                hiddenRelease = null
                flushHidden()
            }
        }
    }

    // A same-frame reflow replacement is not a resource leaving the viewport.
    private fun flushHidden() {
        if (closed) return
        val iterator = mounted.values.iterator()
        while (iterator.hasNext()) {
            val current = iterator.next()
            if (current.count == 0) {
                iterator.remove()
                current.release(current.block)
            }
        }
    }

    fun close() {
        closed = true
        hiddenRelease?.cancel()
        mounted.values.forEach { it.release(it.block) }
        mounted.clear()
    }
}

private val LocalReaderImageVisibilityOwner = compositionLocalOf<ReaderImageVisibilityOwner?> { null }
private val LocalReaderBodyDocument = compositionLocalOf<ReaderDocument?> { null }
private val LocalReaderImageHidden = compositionLocalOf<(ReaderBlock.Image) -> Unit> { {} }
private val LocalReaderPostJump = compositionLocalOf<((String) -> Unit)?> { null }


private class ReaderPageDrag(val scope: CoroutineScope) {
    // A blocked turn has no drawable neighbour. Track its follower independently of settling motion.
    var swipeDistance = 0f
    var queuedSwipe = false
    var directionSign: Float = -1f
    var motionToken = 0L
    // Only entering/leaving a turn updates active; offsetPx writes displacement only.
    var active by mutableStateOf(false)
    var offsetPx by mutableFloatStateOf(0f)
    var settling by mutableStateOf(false)
    var origin by mutableStateOf<ReaderSpread?>(null)
    var target by mutableStateOf<ReaderSpread?>(null)
    var job: Job? = null

    fun clearSwipe() {
        swipeDistance = Float.NaN
        queuedSwipe = false
    }

    fun reset() {
        motionToken++
        clearSwipe()
        job?.cancel()
        job = null
        directionSign = -1f
        offsetPx = 0f
        settling = false
        active = false
        origin = null
        target = null
    }
}

@Stable
private class ReaderArtworkZoom {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    var fittedSize: IntSize = IntSize.Zero

    val zoomed: Boolean get() = scale > 1f

    fun reset() {
        scale = 1f
        offset = Offset.Zero
    }

    fun transform(zoom: Float, pan: Offset, centroid: Offset, viewport: IntSize) {
        val nextScale = (scale * zoom).coerceIn(1f, 5f)
        val focus = centroid - Offset(viewport.width / 2f, viewport.height / 2f)
        val nextOffset = (offset - focus) * (nextScale / scale) + focus + pan
        val extent = fittedSize.takeUnless { it.width <= 0 || it.height <= 0 } ?: viewport
        val limitX = ((extent.width * nextScale - viewport.width) / 2f).coerceAtLeast(0f)
        val limitY = ((extent.height * nextScale - viewport.height) / 2f).coerceAtLeast(0f)
        offset = Offset(nextOffset.x.coerceIn(-limitX, limitX), nextOffset.y.coerceIn(-limitY, limitY))
        scale = nextScale
    }
}

/** Only artwork owns multitouch; an unzoomed one-finger gesture remains with scroll/page input. */
private fun Modifier.readerArtworkGestures(zoom: ReaderArtworkZoom, enabled: Boolean): Modifier =
    if (!enabled) this else pointerInput(zoom) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (zoom.zoomed) down.consume()
            var transforming = zoom.zoomed
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.count { it.pressed } > 1) transforming = true
                if (transforming) {
                    val centroid = event.calculateCentroid(useCurrent = false)
                    if (centroid != Offset.Unspecified) {
                        zoom.transform(event.calculateZoom(), event.calculatePan(), centroid, size)
                    }
                    event.changes.forEach { it.consume() }
                }
            } while (event.changes.any { it.pressed })
        }
    }

/** A modal media subscriber, never a second Reader session or navigation/progress owner. */
@Composable
private fun ReaderIllustrationGallery(
    images: List<ReaderBlock.Image>, selected: Int, imageStore: ReaderImageStore,
    onVisible: (ReaderBlock.Image) -> Unit, onRetry: (ReaderBlock.Image) -> Unit,
    onSelect: (Int) -> Unit, onClose: () -> Unit,
) {
    val block = images[selected]
    val zoom = remember(block) { ReaderArtworkZoom() }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val focus = remember { FocusRequester() }
    var imageFocused by remember { mutableStateOf(false) }
    val visibilityOwner = LocalReaderImageVisibilityOwner.current
    val onHidden = LocalReaderImageHidden.current
    DisposableEffect(block, visibilityOwner) {
        visibilityOwner?.mount(block, onVisible, onHidden)
        onDispose { visibilityOwner?.unmount(block) }
    }
    val state = imageStore[block.blockId]
    val bitmap = when (state) {
        is CoverUiState.Ready -> state.bitmap
        is CoverUiState.StaleReady -> state.bitmap
        else -> null
    }
    LaunchedEffect(zoom, bitmap, viewport) {
        zoom.fittedSize = if (bitmap != null && viewport.width > 0 && viewport.height > 0) {
            val fit = minOf(viewport.width.toFloat() / bitmap.width, viewport.height.toFloat() / bitmap.height)
            IntSize((bitmap.width * fit).roundToInt(), (bitmap.height * fit).roundToInt())
        } else viewport
        if (bitmap == null) zoom.reset()
        else zoom.transform(1f, Offset.Zero, Offset(viewport.width / 2f, viewport.height / 2f), viewport)
    }
    fun select(delta: Int) { (selected + delta).takeIf { it in images.indices }?.let(onSelect) }
    fun resize(factor: Float) {
        if (bitmap != null) zoom.transform(factor, Offset.Zero,
            Offset(viewport.width / 2f, viewport.height / 2f), viewport)
    }
    fun pan(x: Float, y: Float) {
        if (bitmap != null) zoom.transform(1f,
            Offset(x, y) * (minOf(viewport.width, viewport.height) / 8f),
            Offset(viewport.width / 2f, viewport.height / 2f), viewport)
    }
    val panLeft = stringResource(R.string.reader_pan_artwork_left)
    val panRight = stringResource(R.string.reader_pan_artwork_right)
    val panUp = stringResource(R.string.reader_pan_artwork_up)
    val panDown = stringResource(R.string.reader_pan_artwork_down)
    val panActions = remember(zoom, viewport, bitmap, panLeft, panRight, panUp, panDown) {
        listOf(
            CustomAccessibilityAction(panLeft) { pan(1f, 0f); true },
            CustomAccessibilityAction(panRight) { pan(-1f, 0f); true },
            CustomAccessibilityAction(panUp) { pan(0f, 1f); true },
            CustomAccessibilityAction(panDown) { pan(0f, -1f); true },
        )
    }
    val scaleLabel = stringResource(R.string.reader_gallery_scale, (zoom.scale * 100).roundToInt())
    Dialog(onDismissRequest = onClose, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        LaunchedEffect(Unit) { focus.requestFocus() }
        Surface(Modifier.fillMaxSize().testTag("reader-illustration-gallery"), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .onPreviewKeyEvent { event ->
                    when (event.key) {
                        Key.Escape -> { if (event.type == KeyEventType.KeyUp) onClose(); true }
                        Key.Equals -> { if (event.type == KeyEventType.KeyUp) resize(1.25f); true }
                        Key.Minus -> { if (event.type == KeyEventType.KeyUp) resize(0.8f); true }
                        Key.MoveHome -> { if (event.type == KeyEventType.KeyUp) zoom.reset(); true }
                        Key.DirectionLeft, Key.DirectionRight -> {
                            if (!imageFocused) return@onPreviewKeyEvent false
                            if (event.type == KeyEventType.KeyUp) {
                                val left = event.key == Key.DirectionLeft
                                if (zoom.zoomed) pan(if (left) 1f else -1f, 0f) else select(if (left) -1 else 1)
                            }
                            true
                        }
                        Key.DirectionUp, Key.DirectionDown -> if (imageFocused && zoom.zoomed) {
                            if (event.type == KeyEventType.KeyUp) pan(0f, if (event.key == Key.DirectionUp) 1f else -1f)
                            true
                        } else false
                        // Volume paging must never reach the underlying Reader.
                        Key.VolumeUp, Key.VolumeDown -> true
                        else -> false
                    }
                }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TsuyomiIconButton(TsuyomiIcons.FullscreenExit, stringResource(R.string.reader_gallery_close), onClose)
                    Text(stringResource(R.string.reader_gallery_position, selected + 1, images.size),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                }
                Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { viewport = it }
                    .focusRequester(focus).onFocusChanged { imageFocused = it.isFocused }
                    .focusable().testTag("reader-gallery-image")
                    .semantics {
                        stateDescription = scaleLabel
                        customActions = panActions
                    }
                    .readerArtworkGestures(zoom, enabled = bitmap != null)
                    .pointerInput(selected, zoom) {
                        var distance = 0f
                        var fitted = false
                        detectHorizontalDragGestures(
                            onDragStart = { distance = 0f; fitted = !zoom.zoomed },
                            onHorizontalDrag = { change, amount ->
                                if (fitted && !zoom.zoomed) { distance += amount; change.consume() }
                                else fitted = false
                            },
                            onDragEnd = {
                                if (fitted && !zoom.zoomed && abs(distance) >= size.width * ReaderPageSwipeThresholdFraction) {
                                    select(if (distance < 0f) 1 else -1)
                                }
                            },
                            onDragCancel = { fitted = false },
                        )
                    }) {
                    HostMediaImage(state, block.altText, { onRetry(block) }, Modifier.fillMaxSize(),
                        imageModifier = Modifier.graphicsLayer {
                            scaleX = zoom.scale; scaleY = zoom.scale
                            translationX = zoom.offset.x; translationY = zoom.offset.y
                        })
                }
                // Bounded height leaves image space at large type; every command remains reachable.
                Column(Modifier.fillMaxWidth().height(112.dp).verticalScroll(rememberScrollState())) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        TsuyomiButton(stringResource(R.string.reader_gallery_previous), { select(-1) },
                            enabled = selected > 0, style = TsuyomiButtonStyle.TEXT)
                        TsuyomiButton(stringResource(R.string.reader_gallery_next), { select(1) },
                            enabled = selected < images.lastIndex, style = TsuyomiButtonStyle.TEXT)
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        TsuyomiButton(stringResource(R.string.reader_zoom_out_artwork), { resize(0.8f) },
                            enabled = bitmap != null && zoom.zoomed, style = TsuyomiButtonStyle.TEXT)
                        TsuyomiButton(stringResource(R.string.reader_zoom_in_artwork), { resize(1.25f) },
                            enabled = bitmap != null && zoom.scale < 5f, style = TsuyomiButtonStyle.TEXT)
                        TsuyomiButton(stringResource(R.string.reader_reset_artwork), zoom::reset,
                            style = TsuyomiButtonStyle.TEXT)
                    }
                }
            }
        }
    }
}

private enum class ReaderOverlay {
    AUXILIARY,
    SETTINGS,
}

private enum class ScrollSeekPhase {
    IDLE,
    PREVIEWING,
    RESTORING,
}

@Stable
class ReaderReturnAnchorState internal constructor() {
    var anchor by mutableStateOf<ReaderLocator?>(null)
        private set

    private var pendingOrigin: ReaderLocator? = null
    private var returning = false
    private var ordinaryAdvanceCount = 0
    internal var pendingHead by mutableStateOf<ReaderSessionCoordinator.Command?>(null)
        private set
    internal val commands = ReaderSessionCoordinator { pendingHead = it }
    internal var handoffCommand: ReaderSessionCoordinator.Command? = null
    var unfinishedTurns by mutableIntStateOf(0)
        private set
    internal var adjacentFrom by mutableStateOf<Any?>(null)
    internal var pendingAdvance = false
    private var retryMatches: (() -> Boolean)? = null
    private var droppedBeforeRetry = 0

    internal fun commitInternalJump(origin: ReaderLocator, target: ReaderLocator) {
        if (anchor == null && !origin.namesSameBookmarkPositionAs(target)) {
            anchor = origin
            ordinaryAdvanceCount = 0
        }
    }

    internal fun requestExternalJump(origin: ReaderLocator) {
        if (anchor == null && pendingOrigin == null) pendingOrigin = origin
    }

    internal fun beginAdjacent(from: Any, forward: Boolean, command: ReaderSessionCoordinator.Command? = null) {
        unfinishedTurns = 0
        droppedBeforeRetry = 0
        retryMatches = null
        adjacentFrom = from
        pendingAdvance = forward
        handoffCommand = command
    }

    /** The host owns the failed target. The dialog keeps only its origin and direction, never the old queue. */
    fun captureAdjacentRetry(matches: (() -> Boolean)? = null): (() -> Unit)? {
        val from = adjacentFrom ?: return null
        val forward = pendingAdvance
        return {
            val dropped = unfinishedTurns
            beginAdjacent(from, forward)
            droppedBeforeRetry = dropped
            retryMatches = matches
        }
    }

    internal fun cancelRetry() {
        retryMatches = null
        droppedBeforeRetry = 0
    }

    internal fun navigationMounted(locator: ReaderLocator? = anchor) {
        if (retryMatches?.invoke() == false) {
            navigationFailed()
            return
        }
        cancelRetry()
        unfinishedTurns = 0
        handoffCommand?.let { commands.apply(it) }
        handoffCommand = null
        when {
            returning && locator != null && anchor?.namesSameBookmarkPositionAs(locator) == true -> clear()
            returning -> returning = false
            pendingOrigin != null -> {
                anchor = pendingOrigin
                pendingOrigin = null
                ordinaryAdvanceCount = 0
            }
        }
        if (pendingAdvance) ordinaryAdvance()
        pendingAdvance = false
    }

    fun navigationFailed() {
        retryMatches = null
        val command = handoffCommand
        unfinishedTurns = droppedBeforeRetry + when {
            command != null -> commands.fail(command)
            adjacentFrom != null -> commands.size
            else -> 0
        }
        droppedBeforeRetry = 0
        handoffCommand = null
        pendingOrigin = null
        returning = false
        pendingAdvance = false
        adjacentFrom = null
        commands.cancel()
    }

    internal fun ordinaryAdvance() {
        if (anchor == null) return
        ordinaryAdvanceCount += 1
        if (ordinaryAdvanceCount >= 3) clear()
    }

    internal fun returnToOrigin(navigate: (ReaderLocator) -> Unit) {
        val target = anchor ?: return
        returning = true
        navigate(target)
    }

    private fun clear() {
        anchor = null
        pendingOrigin = null
        returning = false
        ordinaryAdvanceCount = 0
    }
}

@Composable
fun rememberReaderReturnAnchorState(bookIdentity: BookIdentity?): ReaderReturnAnchorState =
    remember(bookIdentity) { ReaderReturnAnchorState() }

@Composable
fun ReaderSurface(
    document: ReaderDocument,
    auxiliarySheetState: ReaderAuxiliarySheetState,
    restoredLocator: ReaderLocator?,
    restorationGeneration: Long,
    onLocatorChanged: (ReaderLocator, LocatorPrecision) -> Unit,
    navigationTargets: List<ReaderNavigationTarget>,
    currentContentId: String,
    bookmarks: List<ReaderLocator>,
    onToggleBookmark: (ReaderLocator) -> Unit,
    onRemoveBookmark: (ReaderLocator) -> Unit,
    onSelectBookmark: (ReaderLocator) -> Unit,
    requestedFlow: String,
    hasFlowOverride: Boolean,
    onFlowOverrideChanged: (String?) -> Unit,
    onSelectContent: (ReaderNavigationTarget) -> Unit,
    onNavigateLink: (ReaderLinkTarget) -> Unit,
    onNavigateUp: () -> Unit,
    modifier: Modifier = Modifier,
    navigationCountUnit: ReaderNavigationCountUnit = ReaderNavigationCountUnit.CHAPTER,
    onChapterCompleted: (String) -> Unit = {},
    imageStates: Map<String, CoverUiState> = emptyMap(),
    onImageVisible: (ReaderBlock.Image) -> Unit = {},
    onRetryImage: (ReaderBlock.Image) -> Unit = {},
    imageStore: ReaderImageStore? = null,
    preferences: PortableReaderPreferences = PortableReaderPreferences(
        flow = "scroll",
        fontScale = 1.0,
        lineHeight = 1.5,
        theme = "paper",
    ),
    onPreferencesChanged: (PortableReaderPreferences) -> Unit = {},
    onReturnToOrigin: (ReaderLocator) -> Unit,
    returnAnchorState: ReaderReturnAnchorState? = null,
    onImageHidden: (ReaderBlock.Image) -> Unit = {},
    /** Media authority/content lifetime, independent of same-document locator restoration. */
    imageVisibilityGeneration: Long = 0L,
    onSelectAdjacentContent: ((ReaderNavigationTarget, Boolean) -> Unit)? = null,
    chapterNavigationEnabled: Boolean = true,
    directoryControls: (@Composable (onDismissDirectory: () -> Unit) -> Unit)? = null,
    showPostHeaders: Boolean = true,
    postPresentation: List<org.tsuyomi.shared.sourcecontract.ForumPostPresentation> = emptyList(),
    adjacentNavigation: ReaderAdjacentNavigation? = null,
    storyEndLabel: String? = null,
    onSelectPost: ((String) -> Unit)? = null,
    /** False for admitted readable content whose full chapter boundary is still unresolved. */
    chapterContentComplete: Boolean = true,
    /** First measured settled viewport per document session, not an ordinary reading advance. */
    onMountedLocator: ((ReaderLocator, LocatorPrecision) -> Unit)? = null,
    chapterCompletionEnabled: Boolean = chapterContentComplete,
    segmentedContent: Boolean = false,
    dualPageLeadingSkip: Int = 0,
    /** Optional host identity for a bounded local window; null results remain explicitly unknown. */
    contentPositionLabel: ((ReaderLocator) -> String?)? = null,
    onRefresh: (() -> Unit)? = null,
    replyPostIds: Set<String>? = null,
    replySetting: (@Composable () -> Unit)? = null,
    onCancelAdjacent: (() -> Unit)? = null,
) {
    val effectiveReturnAnchorState = returnAnchorState
        ?: rememberReaderReturnAnchorState(document.identity.book)
    val imageVisibilityScope = rememberCoroutineScope()
    val imageVisibilityOwner = remember(document, imageVisibilityGeneration) { ReaderImageVisibilityOwner(imageVisibilityScope, document) }
    val store = imageStore ?: remember(document, imageVisibilityGeneration) { ReaderImageStore() }.also { it.replaceAll(imageStates) }
    DisposableEffect(imageVisibilityOwner) { onDispose { imageVisibilityOwner.close() } }
    val illustrations = remember(document, imageVisibilityGeneration) { ReaderIllustrations(document) }
    var activeTheme by remember(document.identity.book) { mutableStateOf(readerTheme(preferences.theme)) }
    var activeForegroundColor by remember(document.identity.book) { mutableStateOf(preferences.foregroundColor) }
    var activeBackgroundColor by remember(document.identity.book) { mutableStateOf(preferences.backgroundColor) }
    LaunchedEffect(preferences.theme, preferences.foregroundColor, preferences.backgroundColor) {
        activeTheme = readerTheme(preferences.theme)
        activeForegroundColor = preferences.foregroundColor
        activeBackgroundColor = preferences.backgroundColor
    }
    MaterialTheme(
        colorScheme = if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
            TsuyomiEInkColorScheme
        } else remember(activeTheme, activeForegroundColor, activeBackgroundColor) {
            readerColorScheme(activeTheme, activeForegroundColor, activeBackgroundColor)
        },
    ) {
        CompositionLocalProvider(
            LocalReaderImageVisibilityOwner provides imageVisibilityOwner,
            LocalReaderImageHidden provides onImageHidden,
            LocalReaderIllustrations provides illustrations,
        ) {
        ReaderSurfaceContent(
            document = document,
            auxiliarySheetState = auxiliarySheetState,
            restoredLocator = restoredLocator,
            restorationGeneration = restorationGeneration,
            onLocatorChanged = onLocatorChanged,
            onMountedLocator = onMountedLocator,
            navigationTargets = navigationTargets,
            navigationCountUnit = navigationCountUnit,
            currentContentId = currentContentId,
            bookmarks = bookmarks,
            onToggleBookmark = onToggleBookmark,
            onRemoveBookmark = onRemoveBookmark,
            onSelectBookmark = onSelectBookmark,
            onReturnToOrigin = onReturnToOrigin,
            returnAnchorState = effectiveReturnAnchorState,
            requestedFlow = requestedFlow,
            hasFlowOverride = hasFlowOverride,
            onFlowOverrideChanged = onFlowOverrideChanged,
            onSelectContent = onSelectContent,
            onSelectAdjacentContent = onSelectAdjacentContent,
            chapterNavigationEnabled = chapterNavigationEnabled,
            onCancelAdjacent = onCancelAdjacent,
            directoryControls = directoryControls,
            showPostHeaders = showPostHeaders,
            postPresentation = postPresentation,
            replyPostIds = replyPostIds,
            replySetting = replySetting,
            adjacentNavigation = adjacentNavigation,
            storyEndLabel = storyEndLabel,
            chapterContentComplete = chapterContentComplete,
            chapterCompletionEnabled = chapterCompletionEnabled,
            segmentedContent = segmentedContent,
            dualPageLeadingSkip = dualPageLeadingSkip,
            contentPositionLabel = contentPositionLabel,
            onSelectPost = onSelectPost,
            onNavigateLink = onNavigateLink,
            onNavigateUp = onNavigateUp,
            onRefresh = onRefresh,
            onChapterCompleted = onChapterCompleted,
            imageStore = store,
            onImageVisible = onImageVisible,
            onRetryImage = onRetryImage,
            preferences = preferences,
            onPreferencesChanged = onPreferencesChanged,
            onReaderAppearanceChanged = { theme, foreground, background ->
                activeTheme = theme
                activeForegroundColor = foreground
                activeBackgroundColor = background
            },
            modifier = modifier,
        )
        }
    }
    // Outside Reader appearance: gallery commands always use neutral host chrome.
    illustrations.selected?.let { selected ->
        val environment = LocalDisplayEnvironment.current
        MaterialTheme(colorScheme = when {
            environment.effectiveProfile == DisplayProfile.EINK -> TsuyomiEInkColorScheme
            environment.effectiveDarkTheme -> TsuyomiDarkColorScheme
            else -> TsuyomiLightColorScheme
        }) {
            CompositionLocalProvider(
                LocalReaderImageVisibilityOwner provides imageVisibilityOwner,
                LocalReaderImageHidden provides onImageHidden,
            ) {
                ReaderIllustrationGallery(illustrations.images, selected, store,
                    onImageVisible, onRetryImage, onSelect = { illustrations.selected = it },
                    onClose = { illustrations.selected = null })
            }
        }
    }
}

private fun PortableReaderPreferences.readerSettings(requestedFlow: String) = ReaderSettingsUiState(
    fontSize = (18.0 * (fontScale ?: 1.0)).toFloat(),
    lineHeight = (lineHeight ?: 1.5).toFloat(),
    horizontalMargin = (horizontalMargin ?: 24.0).toFloat(),
    paragraphSpacing = (paragraphSpacing ?: 12.0).toFloat(),
    fontFamily = fontFamily ?: "system",
    fontWeight = fontWeight ?: 400,
    letterSpacing = (letterSpacing ?: 0.0).toFloat(),
    firstLineIndent = (firstLineIndent ?: 0.0).toFloat(),
    verticalMargin = (verticalMargin ?: 24.0).toFloat(),
    textAlignment = textAlignment ?: "start",
    foregroundColor = foregroundColor,
    backgroundColor = backgroundColor,
    flow = requestedFlow.readerFlow(),
    theme = readerTheme(theme),
    lockPortrait = lockPortrait ?: false,
    progressVisible = progressVisible ?: true,
    immersive = immersive ?: false,
    keepAwake = keepAwake ?: true,
    volumePaging = volumePaging ?: true,
)

@Composable
private fun ReaderSurfaceContent(
    document: ReaderDocument,
    auxiliarySheetState: ReaderAuxiliarySheetState,
    restoredLocator: ReaderLocator?,
    restorationGeneration: Long,
    onLocatorChanged: (ReaderLocator, LocatorPrecision) -> Unit,
    onMountedLocator: ((ReaderLocator, LocatorPrecision) -> Unit)?,
    navigationTargets: List<ReaderNavigationTarget>,
    navigationCountUnit: ReaderNavigationCountUnit,
    currentContentId: String,
    bookmarks: List<ReaderLocator>,
    onToggleBookmark: (ReaderLocator) -> Unit,
    onRemoveBookmark: (ReaderLocator) -> Unit,
    onSelectBookmark: (ReaderLocator) -> Unit,
    onReturnToOrigin: (ReaderLocator) -> Unit,
    returnAnchorState: ReaderReturnAnchorState,
    requestedFlow: String,
    hasFlowOverride: Boolean,
    onFlowOverrideChanged: (String?) -> Unit,
    onSelectContent: (ReaderNavigationTarget) -> Unit,
    onSelectAdjacentContent: ((ReaderNavigationTarget, Boolean) -> Unit)?,
    chapterNavigationEnabled: Boolean,
    onCancelAdjacent: (() -> Unit)?,
    directoryControls: (@Composable (onDismissDirectory: () -> Unit) -> Unit)?,
    showPostHeaders: Boolean,
    postPresentation: List<org.tsuyomi.shared.sourcecontract.ForumPostPresentation>,
    replyPostIds: Set<String>?,
    replySetting: (@Composable () -> Unit)?,
    adjacentNavigation: ReaderAdjacentNavigation?,
    storyEndLabel: String?,
    chapterContentComplete: Boolean,
    chapterCompletionEnabled: Boolean,
    segmentedContent: Boolean,
    dualPageLeadingSkip: Int,
    contentPositionLabel: ((ReaderLocator) -> String?)?,
    onSelectPost: ((String) -> Unit)?,
    onNavigateLink: (ReaderLinkTarget) -> Unit,
    onNavigateUp: () -> Unit,
    onRefresh: (() -> Unit)?,
    onChapterCompleted: (String) -> Unit,
    imageStore: ReaderImageStore,
    onImageVisible: (ReaderBlock.Image) -> Unit,
    onRetryImage: (ReaderBlock.Image) -> Unit,
    preferences: PortableReaderPreferences,
    onPreferencesChanged: (PortableReaderPreferences) -> Unit,
    onReaderAppearanceChanged: (ReaderTheme, String?, String?) -> Unit,
    modifier: Modifier,
) {
    val preparedLayout = rememberReaderLayoutItems(document, showPostHeaders, postPresentation, replyPostIds)
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val illustrations = LocalReaderIllustrations.current
    var eInkFlow by rememberSaveable(document.identity.book.storageKey) { mutableStateOf<String?>(null) }
    val profileRequestedFlow = if (eInk) (eInkFlow ?: "paged").takeUnless { it == "scroll" } ?: "paged" else requestedFlow
    var settings by rememberSaveable(
        document.identity.book.storageKey,
        stateSaver = remember(profileRequestedFlow) { readerSettingsSaver(profileRequestedFlow.readerFlow()) },
    ) {
        mutableStateOf(preferences.readerSettings(profileRequestedFlow))
    }
    LaunchedEffect(preferences, profileRequestedFlow) {
        settings = preferences.readerSettings(profileRequestedFlow)
    }
    val requestedPresentation = if (eInk && settings.flow == ReaderFlow.SCROLL) {
        ReaderPresentation.PAGED
    } else {
        settings.flow.presentation()
    }
    // Scroll measures the actual slot below. A chapter turn isn't a resize of that slot.
    val viewportOwner: Any = if (requestedPresentation == ReaderPresentation.SCROLL) document.identity.book else document.identity
    var viewportSize by remember(viewportOwner) {
        mutableStateOf(IntSize.Zero)
    }
    // Keep chrome visibility stable across chapter switches and content revisions within the same book.
    var chromeVisible by rememberSaveable(document.identity.book.storageKey) { mutableStateOf(true) }
    var overlay by rememberSaveable(document.identity) { mutableStateOf<ReaderOverlay?>(null) }
    val completeLayoutItems = preparedLayout.items
    val density = LocalDensity.current
    val artworkOnly = illustrations?.artworkOnly == true
    val horizontalMarginPx = if (artworkOnly) 0 else with(density) { settings.horizontalMargin.dp.roundToPx() }
    val minimumDualWindowPx = with(density) { 600.dp.roundToPx() }
    val minimumDualColumnPx = with(density) { 260.dp.roundToPx() }
    val dualPageEligible =
        viewportSize.width >= minimumDualWindowPx &&
            viewportSize.width - horizontalMarginPx * 3 >= minimumDualColumnPx * 2
    val effectivePresentation = effectiveReaderPresentation(requestedPresentation, dualPageEligible)
    val effectiveFlow = effectivePresentation.flow()
    val session = remember(
        document,
        restorationGeneration,
    ) {
        ReaderDocumentSession(document, restoredLocator, effectivePresentation)
    }
    val resolver = androidx.compose.ui.platform.LocalFontFamilyResolver.current
    val layoutDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
    val layoutInputs = remember(eInk, document.presentation, document.readingDirection, effectivePresentation,
        settings, preparedLayout.generation, restorationGeneration, density.density, density.fontScale,
        resolver, layoutDirection) {
        "$eInk:${document.presentation}:${document.readingDirection}:${effectivePresentation.name}:" +
            "${density.density}:${density.fontScale}:${layoutDirection}:${System.identityHashCode(resolver)}:" +
            "${settings.fontSize}:${settings.lineHeight}:${settings.horizontalMargin}:${settings.verticalMargin}:" +
            "${settings.paragraphSpacing}:${settings.fontFamily}:${settings.fontWeight}:${settings.letterSpacing}:" +
            "${settings.firstLineIndent}:${settings.textAlignment}:prepared=${preparedLayout.generation}:document=$restorationGeneration"
    }
    val previewLayoutKey = remember(layoutInputs, viewportSize) {
        LayoutKey("$layoutInputs:${viewportSize.width}x${viewportSize.height}")
    }
    val previewEpochs by remember(session, previewLayoutKey) {
        lazy(LazyThreadSafetyMode.NONE) {
            ReaderEpochs(
                document = session.identity,
                documentRevision = session.documentRevision,
                contentDigest = session.contentDigest,
                documentEpoch = 0,
                sessionEpoch = 0,
                layoutKey = previewLayoutKey,
                layoutEpoch = previewLayoutKey.value.hashCode().toLong().let { if (it < 0L) -it else it },
                navigationEpoch = 0,
            )
        }
    }
    var renderedBlockIndex by remember(session) { mutableIntStateOf(session.position.blockIndex) }
    var renderedCodePointOffset by remember(session) { mutableIntStateOf(session.position.characterOffset) }
    var renderedPositionIsExact by remember(session) { mutableStateOf(true) }
    var internalNavigationGeneration by remember(session) { mutableLongStateOf(0L) }
    val mountedViewportObserved = remember(session) { mutableStateOf(false) }
    val commands = returnAnchorState.commands
    val sessionToken = remember(session) { Any() }
    // The book owns the queue only for the duration of an explicit adjacent handoff.
    DisposableEffect(session) {
        onDispose {
            if (returnAnchorState.adjacentFrom !== sessionToken) commands.cancel()
        }
    }
    var scrollStep by remember(session) { mutableStateOf(ReaderScrollStep(0L, 0)) }
    val dualPrefixNeedsReset = effectivePresentation == ReaderPresentation.DUAL_PAGE &&
        document.presentation == ReaderDocumentPresentation.FIXED_IMAGE && renderedBlockIndex < dualPageLeadingSkip
    val projectedLeadingSkip = if (effectivePresentation == ReaderPresentation.DUAL_PAGE &&
        document.presentation == ReaderDocumentPresentation.FIXED_IMAGE && !dualPrefixNeedsReset) dualPageLeadingSkip else 0
    val rawLayoutItems = remember(completeLayoutItems, projectedLeadingSkip) {
        if (projectedLeadingSkip > 0) completeLayoutItems.filter { it.rootBlockIndex >= projectedLeadingSkip }
            .ifEmpty { completeLayoutItems } else completeLayoutItems
    }
    // Restoration or a flow change must not show a different page for the retained locator.
    // Expose its prefix immediately while the existing host path resets the window projection.
    if (dualPrefixNeedsReset) LaunchedEffect(session, effectivePresentation, dualPageLeadingSkip) {
        onSelectBookmark(session.previewPositionAtBlock(renderedBlockIndex, renderedCodePointOffset).locator)
    }
    val rightToLeft = document.readingDirection == ReaderReadingDirection.RTL
    val physicalForward = if (rightToLeft) -1 else 1
    val artworkZoom = if (artworkOnly) remember(session, previewLayoutKey) { ReaderArtworkZoom() } else null
    if (artworkZoom != null && effectivePresentation != ReaderPresentation.SCROLL) LaunchedEffect(renderedBlockIndex, renderedCodePointOffset) {
        artworkZoom.reset()
    }
    val artworkActions = if (artworkZoom == null) emptyList() else {
        val zoomInLabel = stringResource(R.string.reader_zoom_in_artwork)
        val zoomOutLabel = stringResource(R.string.reader_zoom_out_artwork)
        val resetArtworkLabel = stringResource(R.string.reader_reset_artwork)
        val panLeftLabel = stringResource(R.string.reader_pan_artwork_left)
        val panRightLabel = stringResource(R.string.reader_pan_artwork_right)
        val panUpLabel = stringResource(R.string.reader_pan_artwork_up)
        val panDownLabel = stringResource(R.string.reader_pan_artwork_down)
        remember(artworkZoom, viewportSize, zoomInLabel, zoomOutLabel,
            resetArtworkLabel, panLeftLabel, panRightLabel, panUpLabel, panDownLabel) {
            val center = Offset(viewportSize.width / 2f, viewportSize.height / 2f)
            val step = minOf(viewportSize.width, viewportSize.height) / 8f
            listOf(
                CustomAccessibilityAction(zoomInLabel) { artworkZoom.transform(1.25f, Offset.Zero, center, viewportSize); true },
                CustomAccessibilityAction(zoomOutLabel) { artworkZoom.transform(0.8f, Offset.Zero, center, viewportSize); true },
                CustomAccessibilityAction(resetArtworkLabel) { artworkZoom.reset(); true },
                CustomAccessibilityAction(panLeftLabel) { artworkZoom.transform(1f, Offset(step, 0f), center, viewportSize); true },
                CustomAccessibilityAction(panRightLabel) { artworkZoom.transform(1f, Offset(-step, 0f), center, viewportSize); true },
                CustomAccessibilityAction(panUpLabel) { artworkZoom.transform(1f, Offset(0f, step), center, viewportSize); true },
                CustomAccessibilityAction(panDownLabel) { artworkZoom.transform(1f, Offset(0f, -step), center, viewportSize); true },
            )
        }
    }
    val imageSizesPx = if (effectivePresentation == ReaderPresentation.SCROLL) emptyMap() else imageStore.sizes
    // Scroll navigation addresses source offsets, not width-dependent ruby continuations.
    // Only the measured body projects those offsets into visible items.
    val pageLayout = if (effectiveFlow == ReaderFlow.SCROLL) {
        remember(rawLayoutItems) { ReaderPageLayout(rawLayoutItems, emptyList()) }
    } else rememberReaderPageLayout(
        document = document,
        items = rawLayoutItems,
        imageSizesPx = imageSizesPx,
        settings = settings,
        viewportSize = viewportSize,
        dual = effectivePresentation == ReaderPresentation.DUAL_PAGE,
        enabled = true,
    )
    val layoutItems = pageLayout.items
    val window = pageLayout.window
    if (eInk) window?.finish()
    if (window != null) ReaderMemoryPressure(window) { window.trimMemory() }
    var renderedSpread by remember(session, pageLayout) {
        mutableStateOf(window?.resolve(pageLayout.itemIndexFor(renderedBlockIndex, renderedCodePointOffset,
            includeLeadingDecoration = restoredLocator == null && renderedBlockIndex == 0), renderedCodePointOffset))
    }
    // A long reply header may itself take several pages. It is navigable but not a
    // canonical visit. Do not mount an offscreen body (especially an image) on its behalf.
    val headerOnly = renderedSpread?.pages?.none { it.hasCanonicalContent } == true
    var lastDirection by remember(session) { mutableIntStateOf(1) }
    val pageStep = if (effectivePresentation == ReaderPresentation.DUAL_PAGE &&
        (!artworkOnly || document.presentation == ReaderDocumentPresentation.FIXED_IMAGE)
    ) 2 else 1
    val measuredNumber = window?.number(renderedSpread)
    val renderedPageIndex = measuredNumber ?: 0
    if (artworkZoom != null) SideEffect {
        val image = document.blocks.getOrNull(renderedBlockIndex) as? ReaderBlock.Image
        val size = image?.let {
            val width = it.width
            val height = it.height
            val bitmap = when (val state = imageStore[it.blockId]) {
                is CoverUiState.Ready -> state.bitmap
                is CoverUiState.StaleReady -> state.bitmap
                else -> null
            }
            bitmap?.let { decoded -> IntSize(decoded.width, decoded.height) }
                ?: if (width != null && height != null) IntSize(width, height) else null
        }
        artworkZoom.fittedSize = if (pageStep == 1 && size != null && size.width > 0 && size.height > 0) {
            val fit = minOf(viewportSize.width.toFloat() / size.width, viewportSize.height.toFloat() / size.height)
            IntSize((size.width * fit).roundToInt(), (size.height * fit).roundToInt())
        } else viewportSize
    }
    val pageDrag = if (eInk || effectiveFlow == ReaderFlow.SCROLL) null else {
        val scope = rememberCoroutineScope()
        remember(session, pageLayout, effectiveFlow) { ReaderPageDrag(scope) }
    }
    if (pageDrag != null) DisposableEffect(pageDrag) { onDispose { pageDrag.reset() } }
    val instantPageMotion = pageDrag == null || LocalDisplayEnvironment.current.instantMotion || rememberSystemReducedMotion()
    val currentPageLayout by rememberUpdatedState(pageLayout)
    val currentSession by rememberUpdatedState(session)
    val scrollPositions = remember(session) { ReaderScrollPositions(session) }
    var scrollViewportAtEnd by remember(session, effectivePresentation) { mutableStateOf(false) }
    var scrollViewportObserved by remember(session, effectivePresentation) { mutableStateOf(false) }
    var userProgressed by remember(session, effectivePresentation) { mutableStateOf(false) }
    val readerPosition = if (effectivePresentation == ReaderPresentation.SCROLL) {
        if (scrollViewportAtEnd && chapterContentComplete) ReaderPosition(100, 101, 101)
        else scrollPositions.position(renderedBlockIndex, renderedCodePointOffset)
    } else if (measuredNumber != null && window != null) {
        ReaderPosition.fromPageIndex(measuredNumber, window.count, pageStep)
    } else {
        scrollPositions.position(renderedBlockIndex, renderedCodePointOffset)
    }
    val atChapterEnd = if (effectivePresentation == ReaderPresentation.SCROLL) {
        scrollViewportAtEnd
    } else {
        renderedSpread?.let { window?.atEnd(it) } == true
    }
    var chapterCompletionReported by remember(session, currentContentId) { mutableStateOf(false) }
    val seekSessionState = remember(session) { mutableStateOf<PreviewSession?>(null) }
    var seekSession by seekSessionState
    val seekTargets = remember(session) { HashMap<Int, PreviewTarget>() }
    var seekWitness by remember(session) { mutableStateOf<PreviewVisualWitness?>(null) }
    var seekSessionId by remember(session) { mutableLongStateOf(0L) }
    var seekVisualEpoch by remember(session) { mutableLongStateOf(0L) }
    var seekGestureGeneration by remember(session) { mutableLongStateOf(0L) }
    var pendingSeekRelease by remember(session) { mutableStateOf<Int?>(null) }
    var seekPreview by remember(session) { mutableStateOf<Int?>(null) }
    var pagedSeekLayout by remember(session) { mutableStateOf<ReaderPageLayout?>(null) }
    var frozenPageCount by remember(session, pageLayout) { mutableIntStateOf(0) }
    val heldSeek = remember(session, pageLayout) { ReaderHeldSeek() }
    var pending by remember(session, pageLayout, illustrations) { mutableStateOf<ReaderPendingTarget?>(null) }
    var failed by remember(session, pageLayout, illustrations) { mutableStateOf<ReaderPendingTarget?>(null) }
    var skipped by remember(session, pageLayout) { mutableIntStateOf(0) }
    var retryState by remember(session, pageLayout, illustrations) { mutableStateOf<CoverUiState?>(null) }
    var scrollSeekPhase by remember(session) { mutableStateOf(ScrollSeekPhase.IDLE) }
    val seekCallbackLifetime = remember(session, pageLayout, illustrations, eInk, seekGestureGeneration,
        if (effectiveFlow == ReaderFlow.SCROLL) layoutInputs else null) { ReaderCallbackLifetime() }
    val currentSeekCallbackLifetime by rememberUpdatedState(seekCallbackLifetime)
    DisposableEffect(seekCallbackLifetime) {
        onDispose { seekCallbackLifetime.active = false }
    }
    DisposableEffect(seekSessionState) {
        onDispose { seekSessionState.value?.cancel() }
    }
    DisposableEffect(illustrations) {
        onDispose { illustrations?.onOpening = null }
    }
    var readingInfoHeightPx by remember { mutableIntStateOf(0) }
    var bottomChromeHeightPx by remember { mutableIntStateOf(0) }
    val postIndices by remember(document) {
        lazy(LazyThreadSafetyMode.NONE) {
            buildMap {
                document.blocks.forEachIndexed { index, block -> if (block is ReaderBlock.Post) put(block.postId, index) }
            }
        }
    }
    // Only aliases of this chapter can change selection while the user scrolls.
    val firstContentIndex = remember(navigationTargets, currentContentId) { navigationTargets.indexOfFirst { it.contentId == currentContentId } }
    val directoryPositions = remember(document, navigationTargets, currentContentId) {
        buildMap {
            navigationTargets.forEachIndexed { index, target ->
                if (target.contentId != currentContentId) return@forEachIndexed
                val anchor = target.fragment?.let(document::targetForAnchor)
                if (target.fragment != null && anchor == null) return@forEachIndexed
                val blockIndex = anchor?.let { value -> document.blocks.indexOfFirst { it.blockId == value.blockId } } ?: 0
                if (blockIndex >= 0) put(index, blockIndex to (anchor?.codePointOffset ?: 0))
            }
        }
    }
    val currentContentIndex = remember(directoryPositions, firstContentIndex, renderedBlockIndex, renderedCodePointOffset) {
        var result = -1
        var bestBlock = -1
        var bestOffset = -1
        for ((index, position) in directoryPositions) {
            if ((position.first < renderedBlockIndex ||
                    position.first == renderedBlockIndex && position.second <= renderedCodePointOffset) &&
                (position.first > bestBlock || position.first == bestBlock && position.second > bestOffset)
            ) {
                result = index
                bestBlock = position.first
                bestOffset = position.second
            }
        }
        if (result >= 0) result else firstContentIndex
    }
    val readerFocusRequester = remember { FocusRequester() }
    var readerFocused by remember { mutableStateOf(false) }
    val readerView = LocalView.current
    val activity = LocalActivity.current
    val latestOnLocatorChanged by rememberUpdatedState(onLocatorChanged)
    val visiblePositionIsExact = remember(pageLayout, effectivePresentation, renderedPositionIsExact,
        renderedBlockIndex, renderedCodePointOffset, renderedSpread) {
        renderedPositionIsExact && if (effectivePresentation == ReaderPresentation.SCROLL) {
            readerPositionIsExact(pageLayout, renderedBlockIndex, renderedCodePointOffset)
        } else renderedSpread?.targetPage(pageLayout, renderedBlockIndex, renderedCodePointOffset)?.positionIsExact == true
    }
    val committedBookmarkLocator = remember(session, renderedBlockIndex, renderedCodePointOffset, visiblePositionIsExact) {
        session.previewPositionAtBlock(renderedBlockIndex, renderedCodePointOffset, exact = visiblePositionIsExact).locator
    }
    val matchedBookmark = remember(document, bookmarks, committedBookmarkLocator, renderedBlockIndex) {
        bookmarks.firstOrNull { it.namesSameBookmarkPositionAs(committedBookmarkLocator) }
            ?: if (document.identity.book is BookIdentity.Local && committedBookmarkLocator.precision == LocatorPrecision.EXACT) {
                val renderedBlockId = document.blocks[renderedBlockIndex.coerceIn(document.blocks.indices)].blockId
                // Reuse the exact resolved capture; digest-only relocation must not select a legacy mark.
                bookmarks.firstOrNull { bookmark ->
                    bookmark.document.namesSameDocumentAs(document.identity) &&
                        !bookmark.document.namesSameRevisionAs(document.identity) &&
                        (bookmark.blockId == committedBookmarkLocator.blockId || bookmark.blockId == renderedBlockId) &&
                        bookmark.precision == LocatorPrecision.EXACT &&
                        bookmark.characterOffset == committedBookmarkLocator.characterOffset &&
                        bookmark.textAnchorDigest == committedBookmarkLocator.textAnchorDigest
                }
            } else null
    }

    fun commitPosition(
        blockIndex: Int,
        codePointOffset: Int = 0,
        ordinaryAdvance: Boolean = true,
        exact: Boolean = true,
        onPositionChanged: (ReaderLocator, LocatorPrecision) -> Unit = latestOnLocatorChanged,
    ): ReaderLocator {
        val isExact = exact && readerPositionIsExact(pageLayout, blockIndex, codePointOffset)
        val resolved = session.navigateToBlock(blockIndex.coerceIn(document.blocks.indices), codePointOffset, isExact)
        renderedBlockIndex = resolved.blockIndex
        renderedCodePointOffset = resolved.characterOffset
        renderedPositionIsExact = resolved.precision == LocatorPrecision.EXACT
        val locator = session.capture()
        onPositionChanged(locator, resolved.precision)
        if (ordinaryAdvance) {
            userProgressed = true
            returnAnchorState.ordinaryAdvance()
        }
        return locator
    }
    fun cancelCommands() {
        pageDrag?.clearSwipe()
        if (returnAnchorState.adjacentFrom === sessionToken) {
            onCancelAdjacent?.invoke()
            returnAnchorState.adjacentFrom = null
            returnAnchorState.pendingAdvance = false
            returnAnchorState.handoffCommand = null
            returnAnchorState.cancelRetry()
        }
        if (returnAnchorState.adjacentFrom != null) returnAnchorState.navigationFailed()
        commands.cancel()
        heldSeek.commitSequence = -1L
        heldSeek.commitSpread = null
        heldSeek.commitRevision = -1
        scrollStep = ReaderScrollStep(0L, 0)
        pending = null
        failed = null
        retryState = null
        skipped = 0
    }
    SideEffect {
        illustrations?.onOpening = {
            if (overlay != null || seekPreview != null || returnAnchorState.adjacentFrom != null) false else {
                cancelCommands()
                pageDrag?.reset()
                true
            }
        }
    }
    fun beginInternalNavigation() {
        // Navigation retires callbacks/gestures, not the mounted body or its prepared layout.
        internalNavigationGeneration++
        seekCallbackLifetime.active = false
        seekGestureGeneration++
        pageDrag?.reset()
        scrollSeekPhase = ScrollSeekPhase.IDLE
        artworkZoom?.reset()
    }
    fun jumpWithinDocument(blockIndex: Int, codePointOffset: Int, persist: Boolean = true, adjacent: Int? = null) {
        val origin = committedBookmarkLocator
        val image = pageLayout.imageAt(blockIndex, codePointOffset)
        if (image != null && imageStore[image.blockId].pixels() == null) {
            pending = ReaderPendingTarget(image, null, commands.head.takeIf { adjacent != null },
                ReaderJump(blockIndex, codePointOffset, persist, adjacent))
            return
        }
        if (blockIndex < projectedLeadingSkip) {
            returnAnchorState.requestExternalJump(origin)
            onSelectBookmark(session.previewPositionAtBlock(blockIndex, codePointOffset).locator)
            return
        }
        beginInternalNavigation()
        renderedSpread = window?.resolve(pageLayout.itemIndexFor(blockIndex, codePointOffset), codePointOffset)
        renderedSpread?.let { window?.pin(it) }
        val target = if (persist) {
            commitPosition(blockIndex, codePointOffset, ordinaryAdvance = false)
        } else {
            val preview = session.previewPositionAtBlock(blockIndex, codePointOffset,
                exact = readerPositionIsExact(pageLayout, blockIndex, codePointOffset))
            renderedBlockIndex = preview.blockIndex
            renderedCodePointOffset = preview.characterOffset
            renderedPositionIsExact = preview.precision == LocatorPrecision.EXACT
            preview.locator
        }
        if (adjacent == null) returnAnchorState.commitInternalJump(origin, target)
        else if (adjacent > 0) returnAnchorState.ordinaryAdvance()
    }

    fun dispatchInlineAction(kind: ReaderInlineKind) {
        when (kind) {
            is ReaderInlineKind.Link -> when (val target = kind.target) {
                is ReaderLinkTarget.Internal -> {
                    if (target.contentId != document.identity.contentId) {
                        returnAnchorState.requestExternalJump(committedBookmarkLocator)
                        onNavigateLink(target)
                    } else if (target.fragment == null) {
                        if (projectedLeadingSkip == 0) jumpWithinDocument(0, 0)
                        else {
                            returnAnchorState.requestExternalJump(committedBookmarkLocator)
                            onNavigateLink(target)
                        }
                    } else {
                        val anchor = document.targetForAnchor(requireNotNull(target.fragment))
                        val targetBlockIndex = anchor?.let { value -> document.blocks.indexOfFirst { it.blockId == value.blockId } } ?: -1
                        if (anchor != null && targetBlockIndex >= projectedLeadingSkip) {
                            jumpWithinDocument(targetBlockIndex, anchor.codePointOffset)
                        } else {
                            returnAnchorState.requestExternalJump(committedBookmarkLocator)
                            onNavigateLink(target)
                        }
                    }
                }
                is ReaderLinkTarget.ExternalHttps -> onNavigateLink(target)
            }
            is ReaderInlineKind.NoteReference -> {
                val anchor = document.targetForNote(kind.noteId) ?: return
                val targetBlockIndex = document.blocks.indexOfFirst { it.blockId == anchor.blockId }
                if (targetBlockIndex >= 0) {
                    jumpWithinDocument(targetBlockIndex, anchor.codePointOffset, persist = false)
                }
            }
            else -> Unit
        }
    }

    fun commitPage(spread: ReaderSpread, ordinaryAdvance: Boolean = true, addressed: Boolean = false): ReaderLocator? {
        val position = spread.requestedPosition.takeIf { addressed }
        val page = if (position == null) spread.pages.firstOrNull { it.hasCanonicalContent }
            else spread.targetPage(pageLayout, position.first, position.second) ?: return null
        window?.pin(spread, renderedSpread)
        renderedSpread = spread
        if (page == null || !mountedViewportObserved.value) return null
        return commitPosition(position?.first ?: page.startBlockIndex, position?.second ?: page.startCodePointOffset,
            ordinaryAdvance, exact = page.positionIsExact)
    }

    fun cancelSeek() {
        if (seekPreview == null) return
        if (commands.head?.seek != null) cancelCommands()
        seekSession?.cancel()
        seekCallbackLifetime.active = false
        seekSession = null
        seekWitness = null
        pendingSeekRelease = null
        pagedSeekLayout = null
        if (scrollSeekPhase != ScrollSeekPhase.IDLE) scrollSeekPhase = ScrollSeekPhase.RESTORING
        seekPreview = null
        heldSeek.clearAll()
        seekTargets.clear()
        seekGestureGeneration += 1
    }

    fun openOverlay(target: ReaderOverlay) {
        cancelCommands()
        cancelSeek()
        pageDrag?.reset()
        overlay = target
    }

    fun releaseScrollPreviewIfReady() {
        if (!seekCallbackLifetime.active || currentSeekCallbackLifetime !== seekCallbackLifetime) return
        val pendingTarget = pendingSeekRelease ?: return
        val preview = seekSession ?: return
        val expectedTarget = seekTargets[pendingTarget.coerceIn(0, 100)] ?: return
        val request = preview.currentRequest ?: return
        if (request.target != expectedTarget) return
        val witness = seekWitness ?: return
        when (val release = preview.release(witness, previewEpochs, previewEpochs.layoutEpoch)) {
            is PreviewRelease.Committed -> {
                val progress = release.target.id.toIntOrNull() ?: return
                val (index, offset) = scrollPositions.target(progress)
                val command = commands.head ?: return
                if (command.seek != progress || !commands.apply(command)) return
                val origin = committedBookmarkLocator
                val target = commitPosition(index, offset, ordinaryAdvance = false)
                returnAnchorState.commitInternalJump(origin, target)
                seekSession = null
                seekWitness = null
                pendingSeekRelease = null
                pagedSeekLayout = null
                scrollSeekPhase = ScrollSeekPhase.IDLE
                seekTargets.clear()
                seekPreview = null
                seekCallbackLifetime.active = false
                seekGestureGeneration++
                pending = null
            }
            is PreviewRelease.Rejected -> cancelSeek()
        }
    }

    fun recordScrollPreviewVisualCommit(blockIndex: Int, codePointOffset: Int) {
        val preview = seekSession ?: return
        val request = preview.currentRequest ?: return
        if (!seekCallbackLifetime.active || currentSeekCallbackLifetime !== seekCallbackLifetime ||
            seekSession !== preview || preview.currentRequest != request || preview.epochs != previewEpochs
        ) return
        val currentTarget = seekPreview ?: return
        if (scrollPositions.target(currentTarget) != (blockIndex to codePointOffset)) return
        if (request.target != seekTargets[currentTarget]) return
        seekVisualEpoch += 1
        seekWitness = PreviewVisualWitness(
            sessionId = preview.sessionId,
            target = request.target,
            epochs = preview.epochs,
            planRevision = preview.plan.revision,
            requestGeneration = request.generation,
            visualEpoch = seekVisualEpoch,
        )
        releaseScrollPreviewIfReady()
    }


    fun startScrollPreview(targetValue: Int) {
        if (!seekCallbackLifetime.active || currentSeekCallbackLifetime !== seekCallbackLifetime) return
        val targetProgress = targetValue.coerceIn(0, 100)
        val existing = seekSession?.takeIf {
            it.epochs == previewEpochs && it.plan.revision == previewEpochs.layoutEpoch
        }
        if (existing == null) {
            seekSession?.cancel()
            seekTargets.clear()
            val rootLocators = HashMap<Int, ReaderLocator>()
            for (progress in 0..100) {
                val (index, offset) = scrollPositions.target(progress)
                val root = rootLocators.getOrPut(index) { session.previewPositionAtBlock(index).locator }
                seekTargets[progress] = PreviewTarget(progress.toString(), root.copy(
                    characterOffset = offset,
                    chapterProgress = scrollPositions.fraction(index, offset),
                ))
            }
        }
        val preview = existing ?: PreviewSession(
            sessionId = seekSessionId + 1,
            epochs = previewEpochs,
            plan = FrozenPreviewPlan(previewEpochs.layoutEpoch, seekTargets.values),
        ).also {
            seekSessionId = it.sessionId
            seekSession = it
        }
        val target = seekTargets[targetProgress] ?: return
        val previousRequest = preview.currentRequest
        preview.requestTarget(target)
        if (preview.currentRequest != previousRequest) seekWitness = null
        pendingSeekRelease = null
        scrollSeekPhase = ScrollSeekPhase.PREVIEWING
        seekPreview = targetProgress
    }

    fun reportChapterCompletion(atEnd: Boolean = atChapterEnd) {
        if (chapterCompletionEnabled && mountedViewportObserved.value && atEnd && !chapterCompletionReported) {
            chapterCompletionReported = true
            onChapterCompleted(currentContentId)
        }
    }
    LaunchedEffect(
        document.identity,
        currentContentId,
        chapterCompletionEnabled,
        mountedViewportObserved.value,
        chapterContentComplete,
        atChapterEnd,
        userProgressed,
        seekPreview,
        scrollSeekPhase,
    ) {
        if (effectiveFlow == ReaderFlow.SCROLL && chapterContentComplete && userProgressed && atChapterEnd &&
            seekPreview == null && scrollSeekPhase == ScrollSeekPhase.IDLE) {
            reportChapterCompletion()
        }
    }

    fun selectAdjacentChapter(direction: Int, scrollBoundary: Boolean = false,
        command: ReaderSessionCoordinator.Command? = null): Boolean {
        if (!chapterNavigationEnabled) return false
        if (direction > 0) reportChapterCompletion(if (effectiveFlow == ReaderFlow.SCROLL) atChapterEnd else
            renderedSpread?.let { window?.atEnd(it) } == true)
        val landAtEnd = scrollBoundary && direction < 0
        fun handoff(target: ReaderNavigationTarget? = null) {
            returnAnchorState.beginAdjacent(sessionToken, direction > 0, command)
            if (target != null) {
                if (onSelectAdjacentContent != null) onSelectAdjacentContent(target, landAtEnd)
                else onSelectContent(target)
            }
        }
        adjacentNavigation?.let { navigation ->
            if (if (direction > 0) !navigation.nextAvailable else !navigation.previousAvailable) return false
            handoff()
            navigation.onNavigate(direction > 0, landAtEnd)
            return true
        }
        if (currentContentIndex < 0) return false
        val currentTarget = navigationTargets[currentContentIndex]
        var targetIndex = currentContentIndex + if (direction < 0) -1 else 1
        while (targetIndex in navigationTargets.indices) {
            val candidate = navigationTargets[targetIndex]
            if (candidate.contentId != currentTarget.contentId || candidate.fragment != currentTarget.fragment) break
            targetIndex += if (direction < 0) -1 else 1
        }
        val target = navigationTargets.getOrNull(targetIndex) ?: return false
        val fragment = target.fragment
        if (target.contentId == currentContentId && fragment != null) {
            val anchor = document.targetForAnchor(fragment) ?: run {
                handoff(target)
                return true
            }
            val blockIndex = document.blocks.indexOfFirst { it.blockId == anchor.blockId }
            if (blockIndex < 0) return false
            if (landAtEnd) {
                val currentStart = directoryPositions[currentContentIndex] ?: return false
                if (currentStart.second > 0) {
                    jumpWithinDocument(currentStart.first, currentStart.second - 1, adjacent = direction)
                } else {
                    val endBlock = currentStart.first - 1
                    if (endBlock < blockIndex) return false
                    val text = document.blocks[endBlock].canonicalAnchorText()
                    jumpWithinDocument(endBlock, text.codePointCount(0, text.length), adjacent = direction)
                }
            } else {
                jumpWithinDocument(blockIndex, anchor.codePointOffset, adjacent = direction)
            }
        } else {
            handoff(target)
        }
        return true
    }

    fun resolveBoundaryTurn(command: ReaderSessionCoordinator.Command, atBoundary: Boolean): Boolean {
        // The new viewport can mount before publication returns. Keep the head until navigation resumes.
        if (atBoundary && !chapterNavigationEnabled) return true
        // A failed page reconstruction or a blocked scroll is not proof of a chapter edge.
        val handled = atBoundary && selectAdjacentChapter(command.direction,
            scrollBoundary = effectiveFlow == ReaderFlow.SCROLL, command = command)
        if (!handled) skipped = commands.fail(command)
        else if (returnAnchorState.adjacentFrom == null && pending == null) commands.apply(command)
        return handled
    }

    fun pageTarget(direction: Int): ReaderSpread? {
        val current = renderedSpread ?: return null
        return window?.adjacent(current, direction)
    }

    fun resolveSeek(value: Int): ReaderSpread? {
        if (window == null) return null
        if (frozenPageCount > 0) {
            val selected = ReaderPosition.fromPageIndex(value, frozenPageCount, pageStep)
            return window.seekPage(selected.page - 1)
        }
        val position = session.chapterTarget(value)
        val (block, offset) = position
        val target = window.resolve(pageLayout.itemIndexFor(block, offset, preferBody = true), offset)
        return ReaderSpread(target.start, target.end, target.pages, requestedPosition = position)
    }

    fun requiredImage(spread: ReaderSpread?, seek: Int?): ReaderBlock.Image? {
        if (seek != null && (window == null || frozenPageCount == 0)) {
            val (block, offset) = spread?.requestedPosition ?: session.chapterTarget(seek)
            return pageLayout.imageAt(block, offset)
        }
        val target = spread?.pages?.firstOrNull { it.hasCanonicalContent } ?: return null
        val image = pageLayout.imageAt(target.startBlockIndex, target.startCodePointOffset) ?: return null
        if (seek != null) return image
        val hasReadableText = target.segments.any { seg ->
            val item = pageLayout.items.getOrNull(seg.itemIndex)
            item != null && item.canonical && item.image == null
        }
        val hasStableSize = (image.width != null && image.height != null) || imageSizesPx[image.blockId] != null
        return if (hasReadableText && hasStableSize) null else image
    }

    fun launchPageMotion(
        drag: ReaderPageDrag,
        from: Float,
        to: Float,
        instant: Boolean,
    ) {
        val token = ++drag.motionToken
        drag.job?.cancel()
        drag.job = drag.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (instant) {
                    drag.offsetPx = to
                } else {
                    animateTsuyomiPageTurn(
                        from = from,
                        to = to,
                        onFrame = { drag.offsetPx = it },
                    )
                }
            } finally {
                if (drag.motionToken == token) {
                    drag.target = null
                    drag.offsetPx = 0f
                    drag.settling = false
                    drag.active = false
                    drag.origin = null
                    drag.job = null
                }
            }
        }
    }

    fun startTurnMotion(drag: ReaderPageDrag, origin: ReaderSpread, direction: Int) {
        val width = viewportSize.width.toFloat()
        if (width <= 0f) return
        drag.motionToken++
        drag.job?.cancel()
        val sign = if (direction * physicalForward > 0) -1f else 1f
        drag.directionSign = sign
        drag.target = null
        drag.origin = origin
        drag.settling = true
        drag.active = true
        drag.offsetPx = 0f
        launchPageMotion(drag, from = 0f, to = sign * width, instant = false)
    }

    fun applyPage(command: ReaderSessionCoordinator.Command, target: ReaderSpread, drag: Boolean) {
        if (!commands.apply(command)) return
        pending = null
        heldSeek.clearAll()
        val seek = command.seek
        if (seek != null) {
            val origin = committedBookmarkLocator
            val locator = commitPage(target, ordinaryAdvance = false, addressed = true)
            if (locator != null) returnAnchorState.commitInternalJump(origin, locator)
            pagedSeekLayout = null
        } else {
            val origin = renderedSpread
            val activeDrag = pageDrag
            val animate = !drag && activeDrag != null && !instantPageMotion && origin != null && origin.start != target.start
            lastDirection = command.direction
            commitPage(target, ordinaryAdvance = command.direction > 0)
            if (animate) startTurnMotion(activeDrag, origin, command.direction)
            if (command.direction > 0 && chapterContentComplete && window?.atEnd(target) == true) reportChapterCompletion(true)
        }
    }

    fun drainCommands(drag: Boolean = false): Boolean {
        if (pending != null || returnAnchorState.adjacentFrom != null || !mountedViewportObserved.value && !headerOnly) return true
        val command = commands.head ?: return false
        if (effectiveFlow == ReaderFlow.SCROLL) {
            if (command.seek == null && scrollStep.generation != command.sequence) {
                scrollStep = ReaderScrollStep(command.sequence, command.direction)
            }
            return true
        }
        if (window == null) return true
        val seek = command.seek
        val target = when {
            seek != null -> heldSeek.commitSpread?.takeIf {
                heldSeek.commitSequence == command.sequence && heldSeek.commitRevision == window.revision
            } ?: resolveSeek(seek)
            drag -> pageDrag?.target
            else -> pageTarget(command.direction)
        }
        if (target == null) {
            val edge = renderedSpread?.let { if (command.direction > 0) window.atEnd(it) else window.atStart(it) } == true
            return resolveBoundaryTurn(command, edge)
        }
        val image = requiredImage(target, seek)
        if (image != null && imageStore[image.blockId].pixels() == null) {
            pending = ReaderPendingTarget(image, target, command)
        } else applyPage(command, target, drag)
        return true
    }

    fun turnRenderedPage(direction: Int): Boolean {
        if (!seekCallbackLifetime.active || seekPreview != null && pendingSeekRelease == null || artworkZoom?.zoomed == true ||
            illustrations?.selected != null || overlay != null) return false
        if (pageDrag?.settling == true) pageDrag.reset()
        if (pending?.jump != null) cancelCommands()
        failed = null
        skipped = 0
        val accepted = commands.turn(direction)
        return commands.head !== accepted || drainCommands()
    }

    fun updatePageDrag(dragAmount: Float) {
        val drag = pageDrag ?: return
        if (drag.swipeDistance.isNaN() || seekPreview != null || overlay != null || artworkZoom?.zoomed == true ||
            illustrations?.selected != null || !seekCallbackLifetime.active || renderedSpread == null) return
        if (drag.settling && commands.head == null) {
            val accumulated = drag.swipeDistance
            drag.reset()
            drag.swipeDistance = accumulated
        }
        drag.swipeDistance += dragAmount
        if (commands.head != null || drag.settling) drag.queuedSwipe = true
        if (drag.queuedSwipe) return
        val proposed = drag.swipeDistance.coerceIn(-viewportSize.width.toFloat(), viewportSize.width.toFloat())
        val direction = (if (proposed < 0f) 1 else -1) * physicalForward
        if (proposed == 0f || drag.target == null || (proposed > 0) != (drag.offsetPx > 0)) {
            drag.target = if (proposed == 0f) null else pageTarget(direction)
        }
        drag.offsetPx = if (drag.target != null) proposed else 0f
        drag.active = drag.target != null && proposed != 0f
    }

    fun settlePageDrag(released: Boolean) {
        val drag = pageDrag ?: return
        val distance = drag.swipeDistance
        val commit = released && abs(distance) >= viewportSize.width * ReaderPageSwipeThresholdFraction
        val enqueue = drag.queuedSwipe || commands.head != null
        drag.clearSwipe()
        if (overlay != null || seekPreview != null || illustrations?.selected != null || !seekCallbackLifetime.active) return
        if (enqueue && !distance.isNaN()) {
            if (commit) turnRenderedPage((if (distance < 0f) 1 else -1) * physicalForward)
            return
        }
        if (drag.settling || drag.offsetPx == 0f) return
        val openingOffset = drag.offsetPx
        val direction = (if (openingOffset < 0f) 1 else -1) * physicalForward
        val targetPage = drag.target
        val origin = renderedSpread
        val shouldCommit = if (commit && targetPage != null) {
            commands.turn(direction)
            drainCommands(drag = true)
            pending == null && renderedSpread !== origin
        } else false
        val targetOffset = if (shouldCommit) {
            if (openingOffset < 0f) -viewportSize.width.toFloat() else viewportSize.width.toFloat()
        } else {
            0f
        }
        drag.directionSign = if (openingOffset < 0f) -1f else 1f
        drag.settling = true
        drag.active = true
        drag.origin = origin.takeIf { shouldCommit }
        launchPageMotion(drag, from = openingOffset, to = targetOffset, instant = instantPageMotion)
    }

    fun updateSettings(action: ReaderSettingsAction) {
        if (eInk && action is ReaderSettingsAction.Flow && action.value == ReaderFlow.SCROLL) return
        val updated = when (action) {
            is ReaderSettingsAction.FontSize -> settings.copy(fontSize = action.value)
            is ReaderSettingsAction.LineHeight -> settings.copy(lineHeight = action.value)
            is ReaderSettingsAction.HorizontalMargin -> settings.copy(horizontalMargin = action.value)
            is ReaderSettingsAction.ParagraphSpacing -> settings.copy(paragraphSpacing = action.value)
            is ReaderSettingsAction.FontFamily -> settings.copy(fontFamily = action.value)
            is ReaderSettingsAction.FontWeight -> settings.copy(fontWeight = action.value)
            is ReaderSettingsAction.LetterSpacing -> settings.copy(letterSpacing = action.value)
            is ReaderSettingsAction.FirstLineIndent -> settings.copy(firstLineIndent = action.value)
            is ReaderSettingsAction.VerticalMargin -> settings.copy(verticalMargin = action.value)
            is ReaderSettingsAction.TextAlignment -> settings.copy(textAlignment = action.value)
            is ReaderSettingsAction.ForegroundColor -> settings.copy(foregroundColor = action.value)
            is ReaderSettingsAction.BackgroundColor -> settings.copy(backgroundColor = action.value)
            is ReaderSettingsAction.Theme -> settings.copy(theme = action.value)
            is ReaderSettingsAction.Flow -> settings.copy(flow = action.value)
            is ReaderSettingsAction.LockPortrait -> settings.copy(lockPortrait = action.value)
            is ReaderSettingsAction.ProgressVisible -> settings.copy(progressVisible = action.value)
            is ReaderSettingsAction.Immersive -> settings.copy(immersive = action.value)
            is ReaderSettingsAction.KeepAwake -> settings.copy(keepAwake = action.value)
            is ReaderSettingsAction.VolumePaging -> settings.copy(volumePaging = action.value)
        }
        settings = updated
        onReaderAppearanceChanged(updated.theme, updated.foregroundColor, updated.backgroundColor)
        if (action is ReaderSettingsAction.Flow) {
            if (eInk) eInkFlow = updated.flow.portableValue()
            else onFlowOverrideChanged(updated.flow.portableValue())
        } else {
            onPreferencesChanged(
                preferences.copy(
                    flow = null,
                    fontScale = (updated.fontSize / 18f).toDouble(),
                    lineHeight = updated.lineHeight.toDouble(),
                    horizontalMargin = updated.horizontalMargin.toDouble(),
                    paragraphSpacing = updated.paragraphSpacing.toDouble(),
                    fontFamily = updated.fontFamily,
                    fontWeight = updated.fontWeight,
                    letterSpacing = updated.letterSpacing.toDouble(),
                    firstLineIndent = updated.firstLineIndent.toDouble(),
                    verticalMargin = updated.verticalMargin.toDouble(),
                    textAlignment = updated.textAlignment,
                    foregroundColor = updated.foregroundColor,
                    backgroundColor = updated.backgroundColor,
                    lockPortrait = updated.lockPortrait,
                    theme = updated.theme.portableValue(),
                    progressVisible = updated.progressVisible,
                    immersive = updated.immersive,
                    keepAwake = updated.keepAwake,
                    volumePaging = updated.volumePaging,
                ),
            )
        }
    }

    fun followGlobalFlow() {
        if (eInk) {
            eInkFlow = null
            settings = settings.copy(flow = ReaderFlow.PAGED)
        } else {
            onFlowOverrideChanged(null)
            settings = settings.copy(flow = requestedFlow.readerFlow())
        }
    }

    DisposableEffect(settings.keepAwake, readerView) {
        readerView.keepScreenOn = settings.keepAwake
        onDispose { readerView.keepScreenOn = false }
    }
    DisposableEffect(settings.lockPortrait, activity) {
        val previousOrientation = activity?.requestedOrientation
        activity?.requestedOrientation = if (settings.lockPortrait) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        onDispose {
            if (activity != null && previousOrientation != null) activity.requestedOrientation = previousOrientation
        }
    }
    val immersiveActive = settings.immersive && !chromeVisible && overlay == null
    var wasImmersive by remember(activity, readerView) { mutableStateOf(false) }
    DisposableEffect(immersiveActive, activity, readerView) {
        val window = activity?.window
        val controller = if ((immersiveActive || wasImmersive) && window != null) {
            WindowCompat.getInsetsController(window, readerView)
        } else null
        if (immersiveActive) {
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
            wasImmersive = true
        } else if (wasImmersive) {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            wasImmersive = false
        }
        onDispose {
            if (wasImmersive) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
                wasImmersive = false
            }
        }
    }
    LaunchedEffect(effectivePresentation) {
        session.switchPresentation(effectivePresentation)
        if (effectivePresentation != ReaderPresentation.SCROLL && scrollSeekPhase == ScrollSeekPhase.RESTORING) {
            scrollSeekPhase = ScrollSeekPhase.IDLE
        }
    }
    LaunchedEffect(
        session,
        eInk,
        document.identity,
        effectivePresentation,
        viewportSize,
        settings.fontSize,
        settings.lineHeight,
        settings.horizontalMargin,
        settings.paragraphSpacing,
        settings.fontFamily,
        settings.fontWeight,
        settings.letterSpacing,
        settings.firstLineIndent,
        settings.verticalMargin,
        settings.textAlignment,
        pageLayout,
    ) {
        if (commands.head?.seek != null && pagedSeekLayout != null && pagedSeekLayout !== pageLayout) {
            cancelCommands()
            pagedSeekLayout = null
        }
        if (seekPreview != null) {
            seekSession?.invalidateIfStale(previewEpochs, previewEpochs.layoutEpoch)
            cancelSeek()
        }
    }
    LaunchedEffect(settings.keepAwake, overlay) {
        if (overlay == null) readerFocusRequester.requestFocus()
    }
    LaunchedEffect(settings.progressVisible) {
        if (!settings.progressVisible) readingInfoHeightPx = 0
    }

    BackHandler(enabled = overlay != null) { overlay = null }
    BackHandler(enabled = seekPreview != null) { cancelSeek() }
    BackHandler(enabled = overlay == null && seekPreview == null && chromeVisible) { chromeVisible = false }
    if (artworkZoom != null) BackHandler(enabled = overlay == null && seekPreview == null && artworkZoom.zoomed) { artworkZoom.reset() }
    BackHandler(enabled = overlay == null && (pending != null || failed != null || returnAnchorState.adjacentFrom != null ||
        returnAnchorState.pendingHead != null)) {
        cancelCommands()
        cancelSeek()
    }
    if (artworkZoom != null) LaunchedEffect(seekPreview, overlay) {
        if (seekPreview != null || overlay != null) artworkZoom.reset()
    }

    val semanticRange = effectiveFlow == ReaderFlow.SCROLL || !eInk &&
        (if (seekPreview != null) frozenPageCount == 0 else measuredNumber == null)
    val previewSpread = remember(pageLayout, seekPreview, frozenPageCount) {
        if (pagedSeekLayout === pageLayout) {
            seekPreview?.let { target ->
                resolveSeek(target)?.also { spread ->
                    heldSeek.previewTarget = target
                    heldSeek.previewSpread = spread
                    heldSeek.previewRevision = window?.revision ?: -1
                }
            }
        } else null
    }
    val previewImage = seekPreview?.let { requiredImage(previewSpread, it) }
    val previewReady = previewImage == null || imageStore[previewImage.blockId].pixels() != null
    val previewScrollPosition = if (effectiveFlow == ReaderFlow.SCROLL && previewReady) seekPreview?.let(scrollPositions::target) else null
    val displayBlockIndex = previewScrollPosition?.first ?: renderedBlockIndex
    val displayCodePointOffset = previewScrollPosition?.second ?: renderedCodePointOffset
    val displaySpread = previewSpread?.takeIf { previewReady } ?: renderedSpread
    val displayPosition = when {
        seekPreview == null -> readerPosition
        semanticRange -> ReaderPosition(requireNotNull(seekPreview), 1, 1)
        else -> ReaderPosition.fromPageIndex(requireNotNull(seekPreview), frozenPageCount, pageStep)
    }
    val boundedContentPositionLabel = if (!chapterContentComplete && semanticRange) {
        val locator = if (seekPreview == null) committedBookmarkLocator else seekTargets[seekPreview]?.locator
            ?: session.chapterTarget(requireNotNull(seekPreview)).let { (block, offset) ->
                session.previewPositionAtBlock(block, offset).locator
            }
        locator?.let { contentPositionLabel?.invoke(it) } ?: stringResource(R.string.reader_position_unknown)
    } else null
    val openingImage = if (headerOnly) null else remember(pageLayout, renderedBlockIndex, renderedCodePointOffset) {
        pageLayout.imageAt(renderedBlockIndex, renderedCodePointOffset)
    }
    val mountedReady = openingImage == null || imageStore[openingImage.blockId].pixels() != null
    val openingState = openingImage?.let { imageStore[it.blockId] }
    val openingFailed = !mountedViewportObserved.value && openingState.failed()
    LaunchedEffect(openingFailed, returnAnchorState.pendingHead) {
        if (openingFailed && (commands.head != null || returnAnchorState.adjacentFrom != null)) {
            val count = commands.size
            val handoff = returnAnchorState.adjacentFrom != null
            cancelSeek()
            returnAnchorState.navigationFailed()
            skipped = if (handoff) returnAnchorState.unfinishedTurns else count
        }
    }
    val waiting = pending
    val promoted = waiting?.image ?: previewImage
    ReaderTargetInterest(promoted, onImageVisible)
    if (seekPreview != null || waiting != null) ReaderTargetInterest(openingImage, onImageVisible)
    if (seekPreview != null && renderedSpread != null) {
        // The preview replaces the mounted body. Retain the origin's existing media interests,
        // not just the first canonical image (which may be absent on a mixed or dual spread).
        renderedSpread?.pages?.forEach { page ->
            page.segments.forEach { segment ->
                val image = layoutItems[segment.itemIndex].image
                if (image != null && image != openingImage) key(image.blockId) { ReaderTargetInterest(image, onImageVisible) }
            }
        }
    }
    val promotedState = promoted?.let { imageStore[it.blockId] }
    if (window != null) {
        val preparing = waiting != null || failed != null || seekPreview != null ||
            !mountedViewportObserved.value || returnAnchorState.adjacentFrom != null || returnAnchorState.pendingHead != null
        LaunchedEffect(window, imageSizesPx, renderedSpread, preparing, eInk) {
            if (preparing || eInk) return@LaunchedEffect
            if (pageDrag == null) {
                window.learn(imageSizesPx, renderedSpread)
            } else {
                snapshotFlow { pageDrag.active }.distinctUntilChanged().collectLatest { active ->
                    if (!active) window.learn(imageSizesPx, renderedSpread)
                }
            }
        }
        LaunchedEffect(window, renderedSpread, preparing, window.revision, eInk) {
            val spread = renderedSpread ?: return@LaunchedEffect
            if (preparing || eInk) return@LaunchedEffect
            if (pageDrag == null) {
                window.prepareNeighbours(spread, lastDirection)
            } else {
                snapshotFlow { pageDrag.active && !pageDrag.settling }.distinctUntilChanged().collectLatest { dragging ->
                    if (!dragging) window.prepareNeighbours(spread, lastDirection)
                }
            }
        }
        LaunchedEffect(window, renderedSpread, preparing, window.revision, eInk) {
            val spread = renderedSpread ?: return@LaunchedEffect
            if (preparing || eInk) return@LaunchedEffect
            if (pageDrag == null) {
                window.backfill()
            } else {
                snapshotFlow { pageDrag.active }.distinctUntilChanged().collectLatest { active ->
                    if (!active) window.backfill()
                }
            }
        }
    }
    LaunchedEffect(session, pageLayout, mountedViewportObserved.value, returnAnchorState.adjacentFrom,
        returnAnchorState.pendingHead, waiting, promotedState, seekPreview, pendingSeekRelease, chapterNavigationEnabled,
        seekCallbackLifetime) {
        if (currentSession !== session || currentPageLayout !== pageLayout || !seekCallbackLifetime.active) return@LaunchedEffect
        if (waiting != null && pending === waiting) {
            val command = waiting.command
            if (retryState != null && promotedState === retryState) return@LaunchedEffect
            retryState = null
            if (promotedState.failed()) {
                pageDrag?.clearSwipe()
                skipped = if (command == null) 0 else commands.fail(command)
                failed = waiting
                pending = null
                if (seekPreview != null) cancelSeek()
                return@LaunchedEffect
            }
            if (promotedState.pixels() == null) return@LaunchedEffect
            pending = null
            if (waiting.jump != null) {
                if (command != null && !commands.apply(command)) return@LaunchedEffect
                jumpWithinDocument(waiting.jump.block, waiting.jump.offset, waiting.jump.persist, waiting.jump.adjacent)
            }
            else if (command != null && waiting.spread != null) applyPage(command, waiting.spread, drag = false)
        }
        if (mountedViewportObserved.value && returnAnchorState.adjacentFrom == null && pending == null &&
            seekPreview == null && commands.head != null) drainCommands()
    }
    val contentInsets = if (settings.immersive) WindowInsets.displayCutout else WindowInsets.safeDrawing
    fun overlayBottomPadding() = with(density) {
        val overlap = if (chromeVisible || overlay != null) (bottomChromeHeightPx - readingInfoHeightPx).coerceAtLeast(0) else 0
        overlap.toDp() + TsuyomiSpacing.Md
    }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .then(
                if (overlay != null) {
                    Modifier
                        .semantics { hideFromAccessibility() }
                        .focusProperties {
                            canFocus = false
                            onEnter = { cancelFocusChange() }
                        }
                } else {
                    Modifier
                },
            )
            .focusRequester(readerFocusRequester)
            .onFocusChanged { readerFocused = it.isFocused }
            .focusable(enabled = overlay == null)
            .onPreviewKeyEvent { event ->
                if (overlay != null || illustrations?.selected != null) return@onPreviewKeyEvent false
                if (artworkZoom != null && seekPreview == null) {
                    val handled = when (event.key) {
                        Key.Equals -> { if (event.type == KeyEventType.KeyUp) artworkZoom.transform(1.25f, Offset.Zero,
                            Offset(viewportSize.width / 2f, viewportSize.height / 2f), viewportSize); true }
                        Key.Minus -> { if (event.type == KeyEventType.KeyUp) artworkZoom.transform(0.8f, Offset.Zero,
                            Offset(viewportSize.width / 2f, viewportSize.height / 2f), viewportSize); true }
                        Key.Escape -> if (artworkZoom.zoomed) { if (event.type == KeyEventType.KeyUp) artworkZoom.reset(); true } else false
                        Key.DirectionLeft, Key.DirectionRight, Key.DirectionUp, Key.DirectionDown -> if (artworkZoom.zoomed) {
                            if (event.type == KeyEventType.KeyUp) {
                                val step = viewportSize.width.coerceAtMost(viewportSize.height) / 8f
                                val pan = when (event.key) {
                                    Key.DirectionLeft -> Offset(step, 0f)
                                    Key.DirectionRight -> Offset(-step, 0f)
                                    Key.DirectionUp -> Offset(0f, step)
                                    else -> Offset(0f, -step)
                                }
                                artworkZoom.transform(1f, pan, Offset.Zero, viewportSize)
                            }
                            true
                        } else false
                        else -> false
                    }
                    if (handled) return@onPreviewKeyEvent true
                }
                when (event.key) {
                    Key.VolumeUp -> if (settings.volumePaging) {
                        if (event.type == KeyEventType.KeyUp) turnRenderedPage(-1)
                        true
                    } else {
                        false
                    }
                    Key.VolumeDown -> if (settings.volumePaging) {
                        if (event.type == KeyEventType.KeyUp) turnRenderedPage(1)
                        true
                    } else {
                        false
                    }
                    Key.PageUp -> { if (event.type == KeyEventType.KeyUp) turnRenderedPage(-1); true }
                    Key.PageDown -> { if (event.type == KeyEventType.KeyUp) turnRenderedPage(1); true }
                    Key.DirectionLeft, Key.DirectionRight -> if (readerFocused) {
                        if (event.type == KeyEventType.KeyUp) turnRenderedPage(if (event.key == Key.DirectionLeft) -physicalForward else physicalForward)
                        true
                    } else false
                    else -> false
                }
            },
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        Box(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(contentInsets),
            ) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    ReaderBodyViewport(
                        effectiveFlow, viewportSize, pageLayout, document, settings,
                        modifier = Modifier
                            .fillMaxSize()
                            .onSizeChanged { size ->
                                // The source index survives a resize. Retire held scroll gestures
                                // on real reflow, not on the first measurement of a new surface.
                                if (effectiveFlow == ReaderFlow.SCROLL && viewportSize != size &&
                                    viewportSize.width > 0 && viewportSize.height > 0) {
                                    seekCallbackLifetime.active = false
                                    seekGestureGeneration++
                                }
                                viewportSize = size
                            }
                            .testTag("reader-content-surface")
                            .readerTapZones(
                                gestureOwner = seekCallbackLifetime,
                                pagingEnabled = pageDrag != null && seekPreview == null &&
                                    overlay == null && illustrations?.selected == null,
                                tapPagingEnabled = effectiveFlow != ReaderFlow.SCROLL && (seekPreview == null || pendingSeekRelease != null),
                                inputEnabled = overlay == null && (seekPreview == null || pendingSeekRelease != null) && illustrations?.selected == null,
                                onPrevious = { turnRenderedPage(-1) },
                                onCenter = toggleChrome@{
                                    // A body drag can reach the tap handler while seek owns scrolling.
                                    if (seekPreview != null && pendingSeekRelease == null) return@toggleChrome false
                                    chromeVisible = !chromeVisible
                                    true
                                },
                                onNext = { turnRenderedPage(1) },
                                // Local callable-reference equality omits the captured page/layout.
                                // A lambda lets updated callbacks track the actual rendered owner.
                                onDragStart = {
                                    pageDrag?.apply {
                                        if (settling && commands.head == null) reset()
                                        swipeDistance = 0f
                                        queuedSwipe = false
                                    }
                                },
                                onDrag = { amount -> updatePageDrag(amount) },
                                onDragEnd = { settlePageDrag(released = true) },
                                onDragCancel = { settlePageDrag(released = false) },
                                rightToLeft = rightToLeft,
                                artworkActions = if (seekPreview == null && overlay == null) artworkActions else emptyList(),
                            ),
                    ) { size, bodyLayout ->
                            val tableScrollStates = remember(session, layoutInputs, size, bodyLayout) {
                                mutableMapOf<String, ScrollState>()
                            }
                            key(if (segmentedContent) document.identity else session, layoutInputs, size,
                                if (segmentedContent) null else bodyLayout) {
                            val bodyNavigationGeneration = internalNavigationGeneration
                            val callbackLifetime = remember(bodyNavigationGeneration) { ReaderCallbackLifetime() }
                            DisposableEffect(callbackLifetime) { onDispose { callbackLifetime.active = false } }
                            fun callbackIsCurrent() = callbackLifetime.active &&
                                internalNavigationGeneration == bodyNavigationGeneration
                            val postJump: ((String) -> Unit)? = onSelectPost?.takeIf { chapterNavigationEnabled }?.let { selectPost -> { pid: String ->
                                if (callbackIsCurrent() && chapterNavigationEnabled && overlay == null) {
                                    cancelCommands()
                                    cancelSeek()
                                    val index = postIndices[pid] ?: -1
                                    if (index >= 0) jumpWithinDocument(index, 0)
                                    else {
                                        returnAnchorState.requestExternalJump(committedBookmarkLocator)
                                        selectPost(pid)
                                    }
                                }
                            } }
                            val latestControlsActive by rememberUpdatedState {
                                callbackIsCurrent() && seekPreview == null && overlay == null && pageDrag?.settling != true &&
                                    illustrations?.selected == null && returnAnchorState.adjacentFrom == null &&
                                    (effectiveFlow == ReaderFlow.SCROLL || renderedSpread === displaySpread)
                            }
                            val stableControlsActive = remember { { latestControlsActive() } }
                            val supportsChapterEdge = !eInk && overlay == null && seekPreview == null &&
                                artworkZoom?.zoomed != true && illustrations?.selected == null &&
                                (document.kind == org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.CHAPTER ||
                                    adjacentNavigation?.scrollContinuationEnabled == true)
                            val latestScrollStepApplied by rememberUpdatedState { generation: Long, missing: ReaderBlock.Image?, position: ScrollSemanticPosition?, atBoundary: Boolean ->
                                val command = commands.head
                                if (callbackIsCurrent() && command != null && command.sequence == generation &&
                                    scrollStep.generation == generation) {
                                    scrollStep = ReaderScrollStep(0L, 0)
                                    if (missing != null) pending = ReaderPendingTarget(missing, null, command)
                                    else if (position == null) resolveBoundaryTurn(command, atBoundary && supportsChapterEdge)
                                    else {
                                        val forward = position.blockIndex > renderedBlockIndex ||
                                            position.blockIndex == renderedBlockIndex && position.codePointOffset > renderedCodePointOffset
                                        commitPosition(position.blockIndex, position.codePointOffset, forward, position.exact)
                                        if (commands.apply(command)) drainCommands()
                                    }
                                }
                            }
                            val stableScrollStepApplied = remember {
                                { generation: Long, missing: ReaderBlock.Image?, position: ScrollSemanticPosition?, atBoundary: Boolean ->
                                    latestScrollStepApplied(generation, missing, position, atBoundary)
                                }
                            }
                            CompositionLocalProvider(LocalReaderPostJump provides postJump,
                                LocalReaderControlsActive provides stableControlsActive,
                                LocalReaderScrollStepApplied provides stableScrollStepApplied) {
                            val latestOnImageVisible by rememberUpdatedState { image: ReaderBlock.Image ->
                                if (callbackIsCurrent()) onImageVisible(image)
                            }
                            val stableOnImageVisible = remember {
                                { image: ReaderBlock.Image -> latestOnImageVisible(image) }
                            }
                            val latestOnRetryImage by rememberUpdatedState { image: ReaderBlock.Image ->
                                if (callbackIsCurrent()) onRetryImage(image)
                            }
                            val stableOnRetryImage = remember {
                                { image: ReaderBlock.Image -> latestOnRetryImage(image) }
                            }
                            val latestOnInlineAction by rememberUpdatedState { action: ReaderInlineKind ->
                                if (callbackIsCurrent()) {
                                    cancelCommands()
                                    cancelSeek()
                                    dispatchInlineAction(action)
                                }
                            }
                            val stableOnInlineAction = remember {
                                { action: ReaderInlineKind -> latestOnInlineAction(action) }
                            }
                            ReaderDocumentBody(
                                document = document,
                                flow = effectiveFlow,
                                tableScrollStates = tableScrollStates,
                                settings = settings,
                                settledIndex = renderedBlockIndex,
                                settledCodePointOffset = renderedCodePointOffset,
                                viewport = size,
                                displayIndex = displayBlockIndex,
                                displayCodePointOffset = displayCodePointOffset,
                                scrollSeekProgress = seekPreview.takeIf { previewReady },
                                pageLayout = bodyLayout,
                                displaySpread = displaySpread,
                                renderedSpread = renderedSpread,
                                pageDrag = pageDrag,
                                seeking = seekPreview != null,
                                overlayOpen = overlay != null,
                                scrollSeekPhase = scrollSeekPhase,
                                scrollStep = scrollStep,
                                navigationGeneration = bodyNavigationGeneration,
                                observeInitialViewport = !mountedViewportObserved.value && mountedReady && illustrations?.selected == null,
                                onSettledPositionChanged = { index, offset, exact, ordinaryAdvance ->
                                    if (callbackIsCurrent() && illustrations?.selected == null) {
                                        if (ordinaryAdvance && mountedViewportObserved.value) {
                                            val forward = index > renderedBlockIndex || index == renderedBlockIndex && offset > renderedCodePointOffset
                                            commitPosition(index, offset, ordinaryAdvance = forward, exact = exact)
                                        } else if (!ordinaryAdvance && !mountedViewportObserved.value) {
                                            mountedViewportObserved.value = true
                                            val locator = commitPosition(index, offset, ordinaryAdvance = false, exact = exact,
                                                onPositionChanged = onMountedLocator ?: { _, _ -> })
                                            returnAnchorState.navigationMounted(locator)
                                            if (returnAnchorState.adjacentFrom !== sessionToken) returnAnchorState.adjacentFrom = null
                                        }
                                    }
                                },
                                onScrollPreviewRestored = { if (callbackIsCurrent()) scrollSeekPhase = ScrollSeekPhase.IDLE },
                                onScrollPreviewVisualCommit = { index, offset -> if (callbackIsCurrent()) recordScrollPreviewVisualCommit(index, offset) },
                                onScrollAtEndChanged = { atEnd ->
                                    if (callbackIsCurrent()) {
                                        if (atEnd && !scrollViewportAtEnd && scrollViewportObserved && mountedViewportObserved.value &&
                                            seekPreview == null && scrollSeekPhase == ScrollSeekPhase.IDLE && pending == null) {
                                            userProgressed = true
                                        }
                                        scrollViewportObserved = true
                                        scrollViewportAtEnd = atEnd
                                    }
                                },
                                chapterEdgeEnabled = supportsChapterEdge && chapterNavigationEnabled,
                                onChapterEdge = { if (callbackIsCurrent()) selectAdjacentChapter(it, scrollBoundary = true) },
                                canPreviousChapter = adjacentNavigation?.previousAvailable ?: (currentContentIndex > 0),
                                canNextChapter = adjacentNavigation?.nextAvailable ?: (currentContentIndex in 0 until navigationTargets.lastIndex),
                                imageStore = imageStore,
                                onImageVisible = stableOnImageVisible,
                                onRetryImage = stableOnRetryImage,
                                onInlineAction = stableOnInlineAction,
                                modifier = Modifier.fillMaxSize()
                                    .then(if (artworkZoom == null) Modifier else Modifier
                                        .clipToBounds()
                                        .readerArtworkGestures(artworkZoom, seekPreview == null && overlay == null)
                                        .graphicsLayer {
                                            scaleX = artworkZoom.scale
                                            scaleY = artworkZoom.scale
                                            translationX = artworkZoom.offset.x
                                            translationY = artworkZoom.offset.y
                                        }),
                            )
                            }
                            }
                    }
                    val statusImage = failed?.image ?: promoted?.takeIf { imageStore[it.blockId].pixels() == null }
                    if (statusImage != null) {
                        ReaderTargetStatus(statusImage, failed != null, skipped, onRetry = {
                            val retry = failed
                            if (retry != null) {
                                failed = null
                                skipped = 0
                                val command = retry.command?.let { original ->
                                    original.seek?.let { commands.seek(it) } ?: commands.turn(original.direction)
                                }
                                pending = ReaderPendingTarget(retry.image, retry.spread, command, retry.jump)
                                retryState = imageStore[retry.image.blockId]?.takeIf { it.failed() }
                                if (command?.seek != null && effectiveFlow == ReaderFlow.SCROLL) {
                                    startScrollPreview(requireNotNull(command.seek))
                                    pendingSeekRelease = command.seek
                                }
                                onRetryImage(retry.image)
                            }
                        }, modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp))
                    }
                    if (statusImage == null && skipped > 0) {
                        Text(stringResource(R.string.reader_target_skipped, skipped),
                            modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.labelMedium)
                    }
                    // Host evidence supplies the status; mounted geometry decides when to show it.
                    // This overlay never becomes prose or changes the semantic/page layout.
                    if (storyEndLabel != null && mountedViewportObserved.value && atChapterEnd && seekPreview == null && overlay == null) {
                        Surface(
                            modifier = Modifier.align(Alignment.BottomCenter)
                                .padding(start = TsuyomiSpacing.Md, end = TsuyomiSpacing.Md,
                                    bottom = overlayBottomPadding()),
                            color = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ) {
                            Text(storyEndLabel, modifier = Modifier.padding(TsuyomiSpacing.Xs),
                                style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (artworkZoom?.zoomed == true && overlay == null) {
                        TsuyomiButton(
                            text = stringResource(R.string.reader_reset_artwork),
                            onClick = artworkZoom::reset,
                            style = TsuyomiButtonStyle.PRIMARY,
                            modifier = Modifier.align(Alignment.BottomCenter)
                                .padding(bottom = overlayBottomPadding())
                                .testTag("reader-artwork-reset"),
                        )
                    }
                    if (returnAnchorState.anchor != null && overlay == null &&
                        (!artworkOnly || chromeVisible) && !(eInk && seekPreview != null)
                    ) {
                        TsuyomiExtendedFab(
                            text = stringResource(R.string.reader_return_to_origin),
                            imageVector = TsuyomiIcons.Recent,
                            contentDescription = stringResource(R.string.reader_return_to_origin),
                            onClick = { cancelCommands(); cancelSeek(); returnAnchorState.returnToOrigin(onReturnToOrigin) },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(
                                    end = TsuyomiSpacing.Md,
                                    bottom = overlayBottomPadding(),
                                )
                                .testTag("reader-return-origin"),
                        )
                    }
                }
                ReaderReadingInfoBar(
                    chapterTitle = document.title,
                    progress = displayPosition.progress,
                    position = displayPosition,
                    continuous = semanticRange,
                    visible = settings.progressVisible,
                    chapterContentComplete = chapterContentComplete,
                    contentPositionLabel = boundedContentPositionLabel,
                    modifier = Modifier.onSizeChanged { readingInfoHeightPx = it.height },
                )
            }
            TsuyomiVisibility(
                visible = (chromeVisible || overlay != null) && !(eInk && seekPreview != null),
                modifier = Modifier.align(Alignment.TopCenter),
                enterFrom = TsuyomiVisibilityEdge.TOP,
                exitTo = TsuyomiVisibilityEdge.TOP,
            ) {
                ReaderTopChrome(
                    chapterTitle = document.title,
                    bookmarked = matchedBookmark != null,
                    onUp = { cancelCommands(); cancelSeek(); onNavigateUp() },
                    onRefresh = onRefresh?.let { refresh -> { cancelCommands(); cancelSeek(); refresh() } },
                    onToggleBookmark = {
                        val bookmark = matchedBookmark
                        if (bookmark != null && !bookmark.document.namesSameRevisionAs(document.identity)) {
                            onRemoveBookmark(bookmark)
                        } else {
                            onToggleBookmark(committedBookmarkLocator)
                        }
                    },
                    onOpenSearch = {
                        auxiliarySheetState.select(ReaderAuxiliaryTab.SEARCH)
                        openOverlay(ReaderOverlay.AUXILIARY)
                    },
                )
            }
            TsuyomiVisibility(
                visible = chromeVisible || overlay != null,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .onSizeChanged { bottomChromeHeightPx = it.height },
                enterFrom = TsuyomiVisibilityEdge.BOTTOM,
                exitTo = TsuyomiVisibilityEdge.BOTTOM,
            ) {
                ReaderBottomChrome(
                    seekOwner = seekCallbackLifetime,
                    chapterIndex = currentContentIndex,
                    chapterCount = navigationTargets.size,
                    canPreviousChapter = chapterNavigationEnabled &&
                        (adjacentNavigation?.previousAvailable ?: (currentContentIndex > 0)),
                    canNextChapter = chapterNavigationEnabled &&
                        (adjacentNavigation?.nextAvailable ?: (currentContentIndex in 0 until navigationTargets.lastIndex)),
                    chapterProgress = if (eInk || !semanticRange) renderedPageIndex else readerPosition.progress,
                    modifier = Modifier.testTag("reader-bottom-chrome"),
                    position = readerPosition,
                    eInk = eInk,
                    canPreviousPage = seekPreview == null && (pending != null || renderedSpread?.let { window?.atStart(it) } == false),
                    canNextPage = seekPreview == null && (pending != null || renderedSpread?.let { window?.atEnd(it) } == false),
                    onPreviousPage = { turnRenderedPage(-1) },
                    onNextPage = { turnRenderedPage(1) },
                    continuousSeek = semanticRange,
                    chapterContentComplete = chapterContentComplete,
                    contentPositionLabel = boundedContentPositionLabel,
                    seekPreview = seekPreview,
                    onSeekPreview = preview@{ target ->
                        if (!seekCallbackLifetime.active || currentSeekCallbackLifetime !== seekCallbackLifetime) return@preview
                        if (seekPreview == null || pendingSeekRelease != null) {
                            cancelCommands()
                            pageDrag?.reset()
                            renderedSpread?.let { window?.pin(it) }
                            frozenPageCount = if (measuredNumber != null) window?.count ?: 0 else 0
                        }
                        if (effectivePresentation == ReaderPresentation.SCROLL) {
                            startScrollPreview(target)
                        } else {
                            if (seekPreview == null) pagedSeekLayout = pageLayout
                            seekPreview = target
                        }
                    },
                    onSeekCommit = commit@{ targetProgress ->
                        if (!seekCallbackLifetime.active || currentSeekCallbackLifetime !== seekCallbackLifetime) return@commit
                        if (effectivePresentation != ReaderPresentation.SCROLL &&
                            (currentPageLayout !== pageLayout || pagedSeekLayout !== pageLayout)
                        ) {
                            cancelSeek()
                            return@commit
                        }
                        if (effectivePresentation == ReaderPresentation.SCROLL) {
                            if (seekPreview != targetProgress.coerceIn(0, 100)) startScrollPreview(targetProgress)
                            val progress = targetProgress.coerceIn(0, 100)
                            pendingSeekRelease = progress
                            val command = commands.seek(progress)
                            val image = requiredImage(null, progress)
                            if (image != null && imageStore[image.blockId].pixels() == null) {
                                pending = ReaderPendingTarget(image, null, command)
                            }
                            releaseScrollPreviewIfReady()
                        } else if (seekPreview != null) {
                            val rev = window?.revision ?: -1
                            val matched = if (heldSeek.previewTarget == targetProgress && heldSeek.previewRevision == rev) {
                                heldSeek.previewSpread
                            } else null
                            val command = commands.seek(targetProgress)
                            heldSeek.commitSequence = command.sequence
                            heldSeek.commitSpread = matched ?: resolveSeek(targetProgress)
                            heldSeek.commitRevision = rev
                            heldSeek.clearPreview()
                            seekPreview = null
                            drainCommands()
                        }
                    },
                    onSeekCancel = {
                        if (seekCallbackLifetime.active && currentSeekCallbackLifetime === seekCallbackLifetime) cancelSeek()
                    },
                    onPreviousChapter = { cancelCommands(); cancelSeek(); selectAdjacentChapter(-1) },
                    onOpenContents = { openOverlay(ReaderOverlay.AUXILIARY) },
                    onOpenSettings = { openOverlay(ReaderOverlay.SETTINGS) },
                    onNextChapter = { cancelCommands(); cancelSeek(); selectAdjacentChapter(1) },
                )
            }
        }
    }

    when (overlay) {
        ReaderOverlay.AUXILIARY -> ReaderAuxiliarySheet(
            state = auxiliarySheetState,
            navigationTargets = navigationTargets,
            navigationCountUnit = navigationCountUnit,
            currentContentId = currentContentId,
            currentFragment = navigationTargets.getOrNull(currentContentIndex)?.fragment,
            directoryControls = if (directoryControls != null) ({ directoryControls { overlay = null } }) else null,
            bookmarks = bookmarks,
            onDismiss = { overlay = null },
            onSelectContent = { target ->
                cancelSeek()
                val anchor = target.fragment?.let(document::targetForAnchor)
                val blockIndex = anchor?.let { value -> document.blocks.indexOfFirst { it.blockId == value.blockId } } ?: -1
                if (target.contentId == currentContentId && target.fragment != null && blockIndex >= projectedLeadingSkip) {
                    dispatchInlineAction(ReaderInlineKind.Link(ReaderLinkTarget.Internal(target.contentId, target.fragment)))
                } else {
                    returnAnchorState.requestExternalJump(committedBookmarkLocator)
                    onSelectContent(target)
                }
                overlay = null
            },
            onSelectBookmark = { locator ->
                if (!locator.namesSameBookmarkPositionAs(committedBookmarkLocator)) {
                    returnAnchorState.requestExternalJump(committedBookmarkLocator)
                }
                onSelectBookmark(locator)
                overlay = null
            },
            onRemoveBookmark = onRemoveBookmark,
        )
        ReaderOverlay.SETTINGS -> ReaderSettingsSheet(
            settingsIdentity = document.identity.book.storageKey,
            state = settings,
            effectiveFlow = effectiveFlow,
            dualPageEligible = dualPageEligible,
            hasFlowOverride = if (eInk) eInkFlow != null else hasFlowOverride,
            onAction = { updateSettings(it) },
            onFollowGlobalFlow = { followGlobalFlow() },
            replySetting = replySetting,
            onDismiss = { overlay = null },
        )
        null -> Unit
    }
}

@Composable
private fun ReaderBodyViewport(
    flow: ReaderFlow,
    pageSize: IntSize,
    layout: ReaderPageLayout,
    document: ReaderDocument,
    settings: ReaderSettingsUiState,
    modifier: Modifier,
    content: @Composable (IntSize, ReaderPageLayout) -> Unit,
) {
    if (flow != ReaderFlow.SCROLL) {
        Box(modifier) {
            CompositionLocalProvider(LocalReaderBodyDocument provides document) {
                content(pageSize, layout)
            }
        }
        return
    }
    BoxWithConstraints(modifier) {
        if (!constraints.hasBoundedWidth || !constraints.hasBoundedHeight ||
            constraints.maxWidth == 0 || constraints.maxHeight == 0) return@BoxWithConstraints
        val size = IntSize(constraints.maxWidth, constraints.maxHeight)
        val measured = rememberReaderPageLayout(document, layout.items, emptyMap(), settings, size,
            dual = false, enabled = false, scrollSource = layout)
        CompositionLocalProvider(LocalReaderBodyDocument provides document) {
            content(size, measured)
        }
    }
}

@Composable
private fun ReaderDocumentBody(
    document: ReaderDocument,
    flow: ReaderFlow,
    settings: ReaderSettingsUiState,
    settledIndex: Int,
    settledCodePointOffset: Int,
    viewport: IntSize,
    displayIndex: Int,
    displayCodePointOffset: Int,
    scrollSeekProgress: Int?,
    tableScrollStates: MutableMap<String, ScrollState>,
    pageLayout: ReaderPageLayout,
    displaySpread: ReaderSpread?,
    renderedSpread: ReaderSpread?,
    pageDrag: ReaderPageDrag?,
    seeking: Boolean,
    overlayOpen: Boolean = false,
    scrollSeekPhase: ScrollSeekPhase,
    scrollStep: ReaderScrollStep,
    navigationGeneration: Long,
    observeInitialViewport: Boolean,
    onSettledPositionChanged: (Int, Int, Boolean, Boolean) -> Unit,
    onScrollPreviewRestored: () -> Unit,
    onScrollPreviewVisualCommit: (Int, Int) -> Unit,
    onScrollAtEndChanged: (Boolean) -> Unit,
    chapterEdgeEnabled: Boolean,
    onChapterEdge: (Int) -> Unit,
    canPreviousChapter: Boolean,
    canNextChapter: Boolean,
    imageStore: ReaderImageStore,
    onImageVisible: (ReaderBlock.Image) -> Unit,
    onRetryImage: (ReaderBlock.Image) -> Unit,
    onInlineAction: (ReaderInlineKind) -> Unit,
    modifier: Modifier,
) {
    val density = LocalDensity.current
    val initialItem = remember(pageLayout, settledIndex, settledCodePointOffset) {
        pageLayout.items.getOrNull(pageLayout.itemIndexFor(settledIndex, settledCodePointOffset))
    }
    val bodyStyle = if (initialItem?.kind == ReaderLayoutItemKind.TABLE_ROW) readerBodyStyle(settings) else null
    fun tableSemanticScrollOffset(item: ReaderLayoutItem): Int {
        val margin = with(density) { pageLayout.marginHorizontal.roundToPx() }
        val width = viewport.width - margin * 2
        val pageWidth = if (flow == ReaderFlow.DUAL) (width - margin) / 2 else width
        val columnWidth = readerTableColumnWidthPx(item, item.contentWidth(pageWidth, density), requireNotNull(bodyStyle), density)
        val cells = item.tableCells.orEmpty()
        var offset = (settledCodePointOffset - item.rootCodePointStart).coerceAtLeast(0)
        var column = 0
        while (column < cells.lastIndex) {
            val length = cells[column].sourceCodePointLength
            if (offset <= length) break
            offset -= length + 1
            column++
        }
        return column * columnWidth
    }
    if (initialItem?.kind == ReaderLayoutItemKind.TABLE_ROW && initialItem.block.blockId !in tableScrollStates) {
        tableScrollStates[initialItem.block.blockId] = ScrollState(tableSemanticScrollOffset(initialItem))
    }
    var consumedTableNavigationGeneration by remember { mutableLongStateOf(navigationGeneration) }
    if (consumedTableNavigationGeneration != navigationGeneration) {
        LaunchedEffect(navigationGeneration) {
            if (initialItem?.kind == ReaderLayoutItemKind.TABLE_ROW) {
                tableScrollStates[initialItem.block.blockId]?.scrollTo(tableSemanticScrollOffset(initialItem))
                currentCoroutineContext().ensureActive()
            }
            consumedTableNavigationGeneration = navigationGeneration
        }
    }
    when (flow) {
        ReaderFlow.SCROLL -> ScrollReaderBody(
            pageLayout = pageLayout,
            tableScrollStates = tableScrollStates,
            settings = settings,
            settledIndex = settledIndex,
            settledCodePointOffset = settledCodePointOffset,
            viewportSize = viewport,
            displayIndex = displayIndex,
            displayCodePointOffset = displayCodePointOffset,
            seekProgress = scrollSeekProgress,
            seeking = seeking,
            overlayOpen = overlayOpen,
            seekPhase = scrollSeekPhase,
            scrollStep = scrollStep,
            navigationGeneration = navigationGeneration,
            observeInitialViewport = observeInitialViewport,
            onSettledPositionChanged = onSettledPositionChanged,
            onPreviewRestored = onScrollPreviewRestored,
            onPreviewVisualCommit = onScrollPreviewVisualCommit,
            onAtEndChanged = onScrollAtEndChanged,
            chapterEdgeEnabled = chapterEdgeEnabled,
            onChapterEdge = onChapterEdge,
            canPreviousChapter = canPreviousChapter,
            canNextChapter = canNextChapter,
            imageStore = imageStore,
            onImageVisible = onImageVisible,
            onRetryImage = onRetryImage,
            onInlineAction = onInlineAction,
            modifier = modifier,
        )
        ReaderFlow.PAGED, ReaderFlow.DUAL -> PagedReaderBody(
            settings = settings,
            pageLayout = pageLayout,
            tableScrollStates = tableScrollStates,
            viewportWidthPx = viewport.width,
            displaySpread = displaySpread ?: return,
            renderedSpread = renderedSpread,
            seeking = seeking,
            pageDrag = pageDrag,
            dual = flow == ReaderFlow.DUAL,
            imageStore = imageStore,
            onImageVisible = onImageVisible,
            onRetryImage = onRetryImage,
            onInlineAction = onInlineAction,
            settledIndex = settledIndex,
            settledCodePointOffset = settledCodePointOffset,
            observeInitialViewport = observeInitialViewport,
            onSettledPositionChanged = onSettledPositionChanged,
            modifier = modifier,
        )
    }
}

private class ReaderCallbackLifetime { var active = true }

private data class ScrollViewport(
    val firstVisibleItemIndex: Int,
    val firstVisibleItemScrollOffset: Int,
)

private val LocalReaderScrollStepApplied = compositionLocalOf<(Long, ReaderBlock.Image?, ScrollSemanticPosition?, Boolean) -> Unit> {
    { _, _, _, _ -> }
}

private data class ReaderScrollStep(val generation: Long, val direction: Int)

private data class ScrollSemanticPosition(val blockIndex: Int, val codePointOffset: Int, val exact: Boolean = true)

@Composable
private fun ScrollReaderBody(
    pageLayout: ReaderPageLayout,
    tableScrollStates: MutableMap<String, ScrollState>,
    settings: ReaderSettingsUiState,
    settledIndex: Int,
    settledCodePointOffset: Int,
    viewportSize: IntSize,
    displayIndex: Int,
    displayCodePointOffset: Int,
    seekProgress: Int?,
    seeking: Boolean,
    overlayOpen: Boolean = false,
    seekPhase: ScrollSeekPhase,
    scrollStep: ReaderScrollStep,
    navigationGeneration: Long,
    observeInitialViewport: Boolean,
    onSettledPositionChanged: (Int, Int, Boolean, Boolean) -> Unit,
    onPreviewRestored: () -> Unit,
    onPreviewVisualCommit: (Int, Int) -> Unit,
    onAtEndChanged: (Boolean) -> Unit,
    chapterEdgeEnabled: Boolean,
    onChapterEdge: (Int) -> Unit,
    canPreviousChapter: Boolean,
    canNextChapter: Boolean,
    imageStore: ReaderImageStore,
    onImageVisible: (ReaderBlock.Image) -> Unit,
    onRetryImage: (ReaderBlock.Image) -> Unit,
    onInlineAction: (ReaderInlineKind) -> Unit,
    modifier: Modifier,
) {
    val layoutItems = pageLayout.items
    val density = LocalDensity.current
    val artworkOnly = pageLayout.artworkOnly
    val horizontalMarginPx = with(density) { pageLayout.marginHorizontal.roundToPx() }
    val verticalMarginPx = with(density) { pageLayout.marginVertical.roundToPx() }
    val textWidth = viewportSize.width - horizontalMarginPx * 2
    val textMeasurer = rememberTextMeasurer(cacheSize = 256)
    val bodyStyle = readerBodyStyle(settings)
    val headingStyle = readerHeadingStyle(settings)
    // The same native plan drives initial restore, live seek and drawing. Keep a bounded
    // working set for a reverse scroll, never premeasure the entire discussion.
    val textPlans = remember(pageLayout, textWidth, bodyStyle, headingStyle, density, textMeasurer) {
        android.util.LruCache<Int, MeasuredReaderText>(256)
    }
    ReaderMemoryPressure(textPlans) { textPlans.evictAll() }
    fun itemText(index: Int, item: ReaderLayoutItem): MeasuredReaderText {
        textPlans.get(index)?.let { return it }
        val text = requireNotNull(item.richText)
        val style = item.textStyle(bodyStyle, headingStyle).let {
            if (item.continuation) it.copy(textIndent = androidx.compose.ui.text.style.TextIndent.None) else it
        }
        val quote = if (item.block is ReaderBlock.Quote) with(density) { 8.dp.roundToPx() * 2 } else 0
        val width = item.contentWidth(textWidth, density) - quote - readerListMarkerWidthPx(item, style, textMeasurer, density)
        return measureReaderText(text, 0, text.displayText.length, style, textMeasurer, density, width)
            .also { textPlans.put(index, it) }
    }
    fun topInset(index: Int, item: ReaderLayoutItem): Int = with(density) {
        item.spacingBefore(index == 0 || artworkOnly, settings.paragraphSpacing.dp).roundToPx()
    }
    fun tableWidth(item: ReaderLayoutItem) = readerTableColumnWidthPx(item, item.contentWidth(textWidth, density), bodyStyle, density)
    val initialItemIndex = remember(pageLayout, navigationGeneration) {
        pageLayout.itemIndexFor(settledIndex, settledCodePointOffset, includeLeadingDecoration = true)
    }
    fun scrollOffsetFor(itemIndex: Int, codePointOffset: Int): Int {
        val item = layoutItems.getOrNull(itemIndex) ?: return 0
        val richText = item.richText
        val paragraphInset = topInset(itemIndex, item)
        return if (item.kind == ReaderLayoutItemKind.TABLE_ROW) {
            val table = item.block as ReaderBlock.Table
            val cells = item.tableCells.orEmpty()
            val cellPadding = with(density) { 4.dp.roundToPx() }
            val cellWidth = tableWidth(item) - cellPadding * 2
            var localOffset = (codePointOffset - item.rootCodePointStart).coerceAtLeast(0)
            var cellIndex = 0
            while (cellIndex < cells.lastIndex) {
                val length = cells[cellIndex].sourceCodePointLength
                if (localOffset <= length) break
                localOffset -= length + 1
                cellIndex++
            }
            val cell = cells[cellIndex]
            val style = bodyStyle.copy(fontWeight = if (table.rows[item.tableRowIndex!!].cells[cellIndex].header) {
                FontWeight.SemiBold
            } else bodyStyle.fontWeight)
            val layout = measureReaderText(cell, 0, cell.displayText.length, style, textMeasurer, density, cellWidth).body
            val top = layout.getLineTop(layout.getLineForOffset(cell.displayOffsetAt(localOffset))).roundToInt()
            if (top > 0) top + cellPadding + verticalMarginPx + paragraphInset else paragraphInset
        } else if (richText == null || !item.canonical) {
            0
        } else {
            val localCodePointOffset = (codePointOffset - item.rootCodePointStart).coerceAtLeast(0)
            if (localCodePointOffset == 0) {
                paragraphInset
            } else {
                val quoteInset = if (item.block is ReaderBlock.Quote) with(density) { 8.dp.roundToPx() } else 0
                val layout = itemText(itemIndex, item).body
                val displayOffset = richText.displayOffsetAt(localCodePointOffset)
                val top = layout.getLineTop(layout.getLineForOffset(displayOffset)).roundToInt()
                if (top > 0) top + verticalMarginPx + quoteInset + paragraphInset else paragraphInset
            }
        }
    }
    val initialOffset = remember(textPlans, initialItemIndex, navigationGeneration, verticalMarginPx) {
        scrollOffsetFor(initialItemIndex, settledCodePointOffset)
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialItemIndex,
        initialFirstVisibleItemScrollOffset = initialOffset,
    )
    val tableLayouts = remember { mutableStateMapOf<Pair<Int, Int>, TextLayoutResult>() }
    var openingViewport by remember(listState) { mutableStateOf<ScrollViewport?>(null) }
    val openingTableOffsets = remember(listState) { HashMap<String, Int>() }
    var mountedPositionObserved by remember(listState) { mutableStateOf(false) }
    var settledStep by remember { mutableLongStateOf(0L) }
    val currentStep by rememberUpdatedState(scrollStep)
    val onStepApplied by rememberUpdatedState(LocalReaderScrollStepApplied.current)
    var consumedNavigationGeneration by remember { mutableLongStateOf(navigationGeneration) }
    if (navigationGeneration != consumedNavigationGeneration) {
        LaunchedEffect(navigationGeneration) {
            openingViewport = null
            settledStep = 0L
            listState.scrollToItem(initialItemIndex, initialOffset)
            currentCoroutineContext().ensureActive()
            consumedNavigationGeneration = navigationGeneration
        }
    }
    if (scrollStep.generation != 0L && seekPhase == ScrollSeekPhase.IDLE) {
        LaunchedEffect(scrollStep, navigationGeneration) {
            if (scrollStep.generation == settledStep) return@LaunchedEffect
            snapshotFlow { consumedNavigationGeneration == navigationGeneration && !listState.isScrollInProgress &&
                listState.layoutInfo.visibleItemsInfo.isNotEmpty() }.first { it }
            val origin = ScrollViewport(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
            val viewport = listState.layoutInfo
            val screenHeight = (viewport.viewportEndOffset - viewport.viewportStartOffset).coerceAtLeast(1)
            val distance = listState.scrollBy(screenHeight.toFloat() * scrollStep.direction)
            currentCoroutineContext().ensureActive()
            val first = listState.layoutInfo.visibleItemsInfo.firstOrNull { layoutItems[it.index].canonical }
            val image = first?.let { layoutItems[it.index].block as? ReaderBlock.Image }
            if (image != null && imageStore[image.blockId].pixels() == null) {
                // Never promote an empty slot to the new stable viewport. This happens in
                // the same scroll mutation frame, before a collector can accept the target.
                listState.scrollToItem(origin.firstVisibleItemIndex, origin.firstVisibleItemScrollOffset)
                onStepApplied(scrollStep.generation, image, null, false)
            } else if (distance == 0f) {
                val layout = listState.layoutInfo
                val atBoundary = layout.totalItemsCount == layoutItems.size && if (scrollStep.direction > 0) {
                    !listState.canScrollForward && layout.visibleItemsInfo.lastOrNull()?.index == layoutItems.lastIndex
                } else {
                    !listState.canScrollBackward && layout.visibleItemsInfo.firstOrNull()?.index == 0
                }
                onStepApplied(scrollStep.generation, null, null, atBoundary)
            } else {
                // Only the native line/table/image observer below can acknowledge a landing.
                settledStep = scrollStep.generation
            }
        }
    }
    val previewItemIndex = if (!seeking || seekProgress == null) -1 else remember(pageLayout, displayIndex, displayCodePointOffset) {
        pageLayout.itemIndexFor(displayIndex, displayCodePointOffset, preferBody = true)
    }
    LaunchedEffect(seekPhase, seeking, seekProgress, displayIndex, displayCodePointOffset, previewItemIndex, navigationGeneration) {
        when (seekPhase) {
            ScrollSeekPhase.PREVIEWING -> if (seeking && seekProgress != null) {
                if (openingViewport == null) {
                    openingViewport = ScrollViewport(
                        firstVisibleItemIndex = listState.firstVisibleItemIndex,
                        firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                    )
                }
                val item = layoutItems.getOrNull(previewItemIndex) ?: return@LaunchedEffect
                if (!item.canonical) return@LaunchedEffect
                if (item.kind == ReaderLayoutItemKind.TABLE_ROW) {
                    var local = (displayCodePointOffset - item.rootCodePointStart).coerceAtLeast(0)
                    var column = 0
                    val cells = item.tableCells.orEmpty()
                    while (column < cells.lastIndex && local > cells[column].sourceCodePointLength) {
                        local -= cells[column].sourceCodePointLength + 1
                        column++
                    }
                    val width = tableWidth(item)
                    val tableScroll = tableScrollStates.getOrPut(item.block.blockId) { ScrollState(0) }
                    openingTableOffsets.putIfAbsent(item.block.blockId, tableScroll.value)
                    tableScroll.scrollTo(column * width)
                }
                listState.scrollToItem(previewItemIndex, scrollOffsetFor(previewItemIndex, displayCodePointOffset))
                // A completed scroll request is not a visual witness. Wait for this canonical
                // target's actual mounted text line (or image) in the real viewport.
                val targetVisibility = snapshotFlow {
                    val viewport = listState.layoutInfo
                    val info = viewport.visibleItemsInfo.firstOrNull { it.index == previewItemIndex }
                        ?: return@snapshotFlow false
                    if (item.block is ReaderBlock.Image && imageStore[item.block.blockId].pixels() == null) return@snapshotFlow false
                    val paragraphTop = topInset(previewItemIndex, item)
                    val quoteTop = if (item.block is ReaderBlock.Quote) with(density) { 8.dp.roundToPx() } else 0
                    var local = displayCodePointOffset - item.rootCodePointStart
                    var richText = item.richText
                    var layout: TextLayoutResult? = null
                    var inset = quoteTop
                    if (item.kind == ReaderLayoutItemKind.TABLE_ROW) {
                        val cells = item.tableCells.orEmpty()
                        var column = 0
                        while (column < cells.lastIndex && local > cells[column].sourceCodePointLength) {
                            local -= cells[column].sourceCodePointLength + 1
                            column++
                        }
                        richText = cells.getOrNull(column)
                        layout = tableLayouts[previewItemIndex to column]
                        inset = with(density) { 4.dp.roundToPx() }
                        val cell = richText ?: return@snapshotFlow false
                        val mounted = layout ?: return@snapshotFlow false
                        val cursor = mounted.getCursorRect(cell.displayOffsetAt(local))
                        val width = tableWidth(item)
                        val left = column * width - (tableScrollStates[item.block.blockId]?.value ?: 0) + inset
                        if (left + cursor.right < 0f || left + cursor.left >= item.contentWidth(textWidth, density)) return@snapshotFlow false
                    }
                    if (richText != null) {
                        if (richText.annotationOnly) return@snapshotFlow false
                        val mounted = layout ?: itemText(previewItemIndex, item).body
                        val line = mounted.getLineForOffset(richText.displayOffsetAt(local))
                        val top = info.offset + paragraphTop + inset
                        top + mounted.getLineBottom(line) > viewport.viewportStartOffset &&
                            top + mounted.getLineTop(line) < viewport.viewportEndOffset
                    } else info.offset + info.size > viewport.viewportStartOffset && info.offset < viewport.viewportEndOffset
                }
                targetVisibility.first { it }
                withFrameNanos { }
                currentCoroutineContext().ensureActive()
                targetVisibility.first { it }
                onPreviewVisualCommit(displayIndex, displayCodePointOffset)
            }
            ScrollSeekPhase.RESTORING -> {
                val opening = openingViewport ?: ScrollViewport(initialItemIndex, initialOffset)
                listState.scrollToItem(opening.firstVisibleItemIndex, opening.firstVisibleItemScrollOffset)
                for ((blockId, offset) in openingTableOffsets) tableScrollStates[blockId]?.scrollTo(offset)
                openingTableOffsets.clear()
                openingViewport = null
                onPreviewRestored()
            }
            ScrollSeekPhase.IDLE -> {
                openingViewport = null
                openingTableOffsets.clear()
            }
        }
    }
    LaunchedEffect(listState, seekPhase, layoutItems, navigationGeneration, observeInitialViewport, scrollStep) {
        if (seekPhase == ScrollSeekPhase.IDLE) {
            // A new mounted body must publish its first measured viewport without user input.
            // Collector restarts during seek/navigation still discard their restoration echo.
            val reportInitialMount = observeInitialViewport && !mountedPositionObserved
            val generation = scrollStep.generation
            val targetIndex = if (reportInitialMount) pageLayout.itemIndexFor(settledIndex, settledCodePointOffset) else -1
            snapshotFlow {
                if (currentStep.generation != generation || generation != 0L && settledStep != generation) return@snapshotFlow null
                if (consumedNavigationGeneration != navigationGeneration) return@snapshotFlow null
                if (listState.isScrollInProgress) return@snapshotFlow null
                val first = listState.firstVisibleItemIndex
                val viewport = listState.layoutInfo
                if (viewport.visibleItemsInfo.isEmpty()) return@snapshotFlow null
                // Keep this decision fixed for the collector lifetime: consuming the mount is not viewport movement.
                if (reportInitialMount) {
                    val targetInfo = viewport.visibleItemsInfo.firstOrNull { it.index == targetIndex }
                    val target = layoutItems.getOrNull(targetIndex)
                    if (targetInfo != null && target?.canonical == true && target.rootBlockIndex == settledIndex) {
                        if (target.block is ReaderBlock.Image && imageStore[target.block.blockId].pixels() == null) return@snapshotFlow null
                        val paragraphTop = topInset(targetIndex, target)
                        val quoteTop = if (target.block is ReaderBlock.Quote) with(density) { 8.dp.roundToPx() } else 0
                        var local = settledCodePointOffset - target.rootCodePointStart
                        val richText = target.richText
                        val targetVisible = if (richText != null && richText.containsCodePointOffset(local)) {
                            val layout = itemText(targetIndex, target).body
                            val line = layout.getLineForOffset(richText.displayOffsetAt(local))
                            val top = targetInfo.offset + paragraphTop + quoteTop
                            top + layout.getLineBottom(line) > viewport.viewportStartOffset &&
                                top + layout.getLineTop(line) < viewport.viewportEndOffset
                        } else if (richText != null) false else if (target.kind == ReaderLayoutItemKind.TABLE_ROW) {
                            val columnWidth = tableWidth(target)
                            val tableScroll = tableScrollStates[target.block.blockId]
                            if (tableScroll?.isScrollInProgress == true) return@snapshotFlow null
                            var column = 0
                            val cells = target.tableCells.orEmpty()
                            while (column < cells.lastIndex && local > cells[column].sourceCodePointLength) {
                                local -= cells[column].sourceCodePointLength + 1
                                column++
                            }
                            val cell = cells.getOrNull(column) ?: return@snapshotFlow null
                            val layout = tableLayouts[targetIndex to column] ?: return@snapshotFlow null
                            val cursor = layout.getCursorRect(cell.displayOffsetAt(local))
                            val padding = with(density) { 4.dp.toPx() }
                            val top = targetInfo.offset + paragraphTop + padding
                            val left = column * columnWidth + padding - (tableScroll?.value ?: 0)
                            top + cursor.bottom > viewport.viewportStartOffset && top + cursor.top < viewport.viewportEndOffset &&
                                left + cursor.right >= 0f && left + cursor.left < target.contentWidth(textWidth, density)
                        } else targetInfo.offset + targetInfo.size > viewport.viewportStartOffset && targetInfo.offset < viewport.viewportEndOffset
                        if (targetVisible) {
                            // The restored canonical target is inside the measured viewport, not necessarily at its line start.
                            return@snapshotFlow ScrollSemanticPosition(settledIndex, settledCodePointOffset,
                                readerPositionIsExact(pageLayout, settledIndex, settledCodePointOffset))
                        }
                    }
                }
                val visible = viewport.visibleItemsInfo.firstOrNull { layoutItems.getOrNull(it.index)?.canonical == true }
                val index = visible?.index ?: first
                val item = layoutItems.getOrNull(index) ?: return@snapshotFlow null
                if (item.block is ReaderBlock.Image && imageStore[item.block.blockId].pixels() == null) return@snapshotFlow null
                val scrollOffset = if (index == first) listState.firstVisibleItemScrollOffset else 0
                val paragraphInset = topInset(index, item)
                if (!item.canonical) {
                    ScrollSemanticPosition(item.rootBlockIndex, item.rootCodePointStart, exact = false)
                } else if (item.kind == ReaderLayoutItemKind.TABLE_ROW) {
                    val top = (scrollOffset + listState.layoutInfo.viewportStartOffset -
                        with(density) { 4.dp.roundToPx() } - paragraphInset).coerceAtLeast(0).toFloat()
                    var cellOffset = item.rootCodePointStart
                    val columnWidth = tableWidth(item)
                    val tableScrollState = tableScrollStates[item.block.blockId]
                    if (tableScrollState?.isScrollInProgress == true) return@snapshotFlow null
                    val firstVisibleColumn = (tableScrollState?.value ?: 0) / columnWidth
                    var position: ScrollSemanticPosition? = null
                    for ((cellIndex, cell) in item.tableCells.orEmpty().withIndex()) {
                        val layout = tableLayouts[index to cellIndex] ?: return@snapshotFlow null
                        if (cellIndex >= firstVisibleColumn && position == null && layout.size.height > top) {
                            val lineStart = layout.getLineStart(layout.getLineForVerticalPosition(top))
                            position = ScrollSemanticPosition(item.rootBlockIndex, cellOffset + cell.codePointOffsetAt(lineStart),
                                (!item.continuation || cell.displayText.isNotEmpty()) && cell.hasExactPositionAt(lineStart))
                        }
                        cellOffset += cell.sourceCodePointLength + 1
                    }
                    position ?: ScrollSemanticPosition(item.rootBlockIndex, cellOffset - 1)
                } else if (item.kind != ReaderLayoutItemKind.CONTENT || item.richText == null) {
                    ScrollSemanticPosition(item.rootBlockIndex, item.rootCodePointStart)
                } else {
                    val layout = itemText(index, item).body
                    val quoteInset = if (item.block is ReaderBlock.Quote) with(density) { 8.dp.roundToPx() } else 0
                    val visibleTop = (scrollOffset + listState.layoutInfo.viewportStartOffset - quoteInset - paragraphInset)
                        .coerceAtLeast(0).toFloat()
                    val lineStart = layout.getLineStart(layout.getLineForVerticalPosition(visibleTop))
                    val codePointOffset = item.rootCodePointStart + item.richText.codePointOffsetAt(lineStart)
                    ScrollSemanticPosition(item.rootBlockIndex, codePointOffset, item.richText.hasExactPositionAt(lineStart))
                }
            }
                .filterNotNull()
                .distinctUntilChanged()
                .drop(if (reportInitialMount || generation != 0L) 0 else 1)
                .collect { position ->
                    if (generation != 0L) {
                        onStepApplied(generation, null, position, false)
                        return@collect
                    }
                    val ordinaryAdvance = !reportInitialMount || mountedPositionObserved
                    mountedPositionObserved = true
                    onSettledPositionChanged(position.blockIndex, position.codePointOffset, position.exact, ordinaryAdvance)
                }
        }
    }
    LaunchedEffect(listState, navigationGeneration) {
        snapshotFlow {
            if (consumedNavigationGeneration != navigationGeneration) return@snapshotFlow null
            // Away from the boundary, don't subscribe to the per-pixel layout snapshot.
            if (listState.canScrollForward) return@snapshotFlow false
            val viewport = listState.layoutInfo
            if (viewport.totalItemsCount == 0) {
                return@snapshotFlow if (layoutItems.isEmpty()) false else null
            }
            val last = viewport.visibleItemsInfo.lastOrNull { layoutItems.getOrNull(it.index)?.canonical == true }
            val image = last?.let { layoutItems[it.index].block as? ReaderBlock.Image }
            if (image != null && imageStore[image.blockId].pixels() == null) return@snapshotFlow null
            true
        }.filterNotNull().distinctUntilChanged().collect(onAtEndChanged)
    }
    var edgeCue by remember(listState) { mutableIntStateOf(0) }
    val latestChapterEdge by rememberUpdatedState(onChapterEdge)
    val latestCanPreviousChapter by rememberUpdatedState(canPreviousChapter)
    val latestCanNextChapter by rememberUpdatedState(canNextChapter)
    val edgeThresholdPx = with(density) { 64.dp.toPx() }
    Box(modifier) {
    val artworkHeightPx = viewportSize.height
    LazyColumn(
        state = listState,
        userScrollEnabled = !overlayOpen && seekPhase == ScrollSeekPhase.IDLE,
        modifier = Modifier.fillMaxSize().testTag("reader-document-scroll")
            .pointerInput(listState, chapterEdgeEnabled, overlayOpen, seekPhase, edgeThresholdPx) {
                if (!chapterEdgeEnabled || overlayOpen || seekPhase != ScrollSeekPhase.IDLE) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val atStart = !listState.canScrollBackward
                    val atEnd = !listState.canScrollForward
                    if (down.isConsumed || listState.isScrollInProgress || (!atStart && !atEnd) ||
                        listState.layoutInfo.totalItemsCount == 0
                    ) return@awaitEachGesture
                    // Child handlers run first in Main; parent tap-zone consumption runs afterward.
                    val childDown = awaitPointerEvent(PointerEventPass.Main).changes.firstOrNull { it.id == down.id }
                    if (childDown == null || childDown.isConsumed) return@awaitEachGesture
                    var claimed = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (event.changes.count { it.pressed } > 1 || change.isConsumed) break
                            val delta = change.position - down.position
                            val outward = when {
                                delta.y < 0f && atEnd && latestCanNextChapter -> 1
                                delta.y > 0f && atStart && latestCanPreviousChapter -> -1
                                else -> 0
                            }
                            if (abs(delta.x) > viewConfiguration.touchSlop && abs(delta.x) >= abs(delta.y)) break
                            if (!claimed && change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                            if (outward == 0 && abs(delta.y) > viewConfiguration.touchSlop) break
                            if (outward != 0 && abs(delta.y) > viewConfiguration.touchSlop) claimed = true
                            if (claimed) {
                                val ready = outward != 0 && abs(delta.y) >= edgeThresholdPx
                                edgeCue = if (ready) outward else 0
                                if (!change.pressed) {
                                    val released = change.previousPressed && ready
                                    change.consume()
                                    if (released) latestChapterEdge(outward)
                                    break
                                }
                                change.consume()
                            } else if (!change.pressed) break
                        }
                    } finally {
                        edgeCue = 0
                    }
                }
            },
        contentPadding = PaddingValues(
            horizontal = pageLayout.marginHorizontal,
            vertical = pageLayout.marginVertical,
        ),
        verticalArrangement = Arrangement.Top,
    ) {
        itemsIndexed(layoutItems, key = { _, item -> item.key }, contentType = { _, item ->
            when {
                item.block is ReaderBlock.Image -> "image"
                item.postHeader -> "post_header"
                item.block is ReaderBlock.Quote -> "quote"
                item.listMarker != null -> "list"
                else -> item.kind
            }
        }) { index, item ->
            val plan = if (item.richText != null) itemText(index, item) else null
            val cells = item.tableCells
            if (cells != null) DisposableEffect(index, cells) {
                onDispose { cells.indices.forEach { tableLayouts.remove(index to it) } }
            }
            ReaderLayoutItemView(
                item = item,
                tableScrollStates = tableScrollStates,
                settings = settings,
                imageStore = imageStore,
                onImageVisible = onImageVisible,
                onRetryImage = onRetryImage,
                onInlineAction = onInlineAction,
                columnWidthPx = textWidth,
                textMeasurer = textMeasurer,
                onTableCellLayout = { cellIndex, layout -> tableLayouts[index to cellIndex] = layout },
                modifier = Modifier.fillMaxWidth(),
                spacingBefore = item.spacingBefore(index == 0 || artworkOnly, settings.paragraphSpacing.dp),
                maximumImageHeightPx = artworkHeightPx,
                scrollImageRatios = pageLayout.scrollImageRatios,
                imageHeightPx = artworkHeightPx.takeIf { artworkOnly },
                measuredText = plan,
                artwork = artworkOnly,
            )
        }
    }
    if (edgeCue != 0) {
        Surface(
            modifier = Modifier.align(if (edgeCue < 0) Alignment.TopCenter else Alignment.BottomCenter)
                .padding(TsuyomiSpacing.Sm).testTag("reader-chapter-edge-cue"),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Text(
                stringResource(if (edgeCue < 0) R.string.reader_release_previous_chapter else R.string.reader_release_next_chapter),
                modifier = Modifier.padding(horizontal = TsuyomiSpacing.Sm, vertical = TsuyomiSpacing.Xs),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
    }
}

private fun readerPositionIsExact(layout: ReaderPageLayout, blockIndex: Int, codePointOffset: Int): Boolean {
    // This lookup selects the canonical base, not a ruby annotation sharing its start offset.
    // Annotation/page ambiguity remains in the caller's mounted-position precision.
    val item = layout.items.getOrNull(layout.itemIndexFor(blockIndex, codePointOffset, preferBody = true)) ?: return true
    var local = codePointOffset - item.rootCodePointStart
    item.richText?.let { return it.containsCodePointOffset(local) }
    for (cell in item.tableCells.orEmpty()) {
        if (local <= cell.sourceCodePointLength) return (!item.continuation || cell.displayText.isNotEmpty()) &&
            cell.containsCodePointOffset(local)
        local -= cell.sourceCodePointLength + 1
    }
    return true
}

@Composable
private fun PagedReaderBody(
    settings: ReaderSettingsUiState,
    pageLayout: ReaderPageLayout,
    tableScrollStates: MutableMap<String, ScrollState>,
    viewportWidthPx: Int,
    displaySpread: ReaderSpread,
    renderedSpread: ReaderSpread?,
    seeking: Boolean,
    pageDrag: ReaderPageDrag?,
    dual: Boolean,
    modifier: Modifier,
    imageStore: ReaderImageStore,
    onImageVisible: (ReaderBlock.Image) -> Unit,
    onRetryImage: (ReaderBlock.Image) -> Unit,
    onInlineAction: (ReaderInlineKind) -> Unit,
    settledIndex: Int,
    settledCodePointOffset: Int,
    observeInitialViewport: Boolean,
    onSettledPositionChanged: (Int, Int, Boolean, Boolean) -> Unit,
) {
    val dragOrigin = if (!seeking) pageDrag?.origin else null
    val dragTarget = if (!seeking && dragOrigin == null) pageDrag?.target else null
    val inMotion = !seeking && pageDrag != null && pageDrag.active && (
        (dragOrigin != null && renderedSpread != null && (dragOrigin.start != renderedSpread.start || dragOrigin.end != renderedSpread.end)) ||
            (dragTarget != null && (dragTarget.start != displaySpread.start || dragTarget.end != displaySpread.end))
    )
    val settledSpread = if (inMotion && dragOrigin != null) requireNotNull(renderedSpread) else displaySpread
    val mountedSpreadModifier = if (!observeInitialViewport || seeking) Modifier else {
        var spreadMounted by remember(pageLayout, settledSpread) { mutableStateOf(false) }
        val activeTurn = pageDrag?.active == true
        LaunchedEffect(spreadMounted, activeTurn, settledSpread) {
            if (spreadMounted && !activeTurn) {
                val page = settledSpread.targetPage(pageLayout, settledIndex, settledCodePointOffset)
                if (page != null) {
                    onSettledPositionChanged(settledIndex, settledCodePointOffset,
                        page.positionIsExact && readerPositionIsExact(pageLayout, settledIndex, settledCodePointOffset), false)
                }
            }
        }
        Modifier.onGloballyPositioned { coordinates ->
            if (coordinates.isAttached && !coordinates.boundsInWindow().isEmpty) spreadMounted = true
        }
    }
    val settlingCommit = inMotion && dragOrigin != null
    val incomingSpread = if (!inMotion) null else if (settlingCommit) renderedSpread else dragTarget
    val baseSpread = if (settlingCommit) requireNotNull(dragOrigin) else displaySpread
    val parentActive = LocalReaderControlsActive.current
    Box(modifier.clipToBounds()) {
        key(baseSpread.start, baseSpread.end) {
            val controls = remember(parentActive, pageDrag) {
                { (pageDrag == null || !pageDrag.active || pageDrag.origin == null) && parentActive() }
            }
            val baseModifier = if (pageDrag != null) {
                Modifier.fillMaxSize()
                    .graphicsLayer { translationX = if (inMotion) pageDrag.offsetPx else 0f }
                    .then(if (inMotion) Modifier else mountedSpreadModifier)
            } else {
                Modifier.fillMaxSize().then(mountedSpreadModifier)
            }
            CompositionLocalProvider(LocalReaderControlsActive provides controls) {
                ReaderPageSpread(
                    settings = settings,
                    pageLayout = pageLayout,
                    tableScrollStates = tableScrollStates,
                    spread = baseSpread,
                    dual = dual,
                    imageStore = imageStore,
                    onImageVisible = onImageVisible,
                    onRetryImage = onRetryImage,
                    onInlineAction = onInlineAction,
                    modifier = baseModifier,
                    outgoing = settlingCommit,
                )
            }
        }
        if (incomingSpread != null && (incomingSpread.start != baseSpread.start || incomingSpread.end != baseSpread.end)) {
            key(incomingSpread.start, incomingSpread.end) {
                val drag = requireNotNull(pageDrag)
                val controls = remember(parentActive, drag) {
                    { drag.origin != null && parentActive() }
                }
                val incomingModifier = Modifier.fillMaxSize()
                    .then(if (settlingCommit) mountedSpreadModifier else Modifier)
                    .graphicsLayer {
                        val offset = drag.offsetPx
                        val base = if (offset < 0f || (offset == 0f && drag.directionSign < 0f)) {
                            viewportWidthPx
                        } else {
                            -viewportWidthPx
                        }
                        translationX = base + offset
                    }
                CompositionLocalProvider(LocalReaderControlsActive provides controls) {
                    ReaderPageSpread(
                        settings = settings,
                        pageLayout = pageLayout,
                        tableScrollStates = tableScrollStates,
                        spread = incomingSpread,
                        dual = dual,
                        imageStore = imageStore,
                        onImageVisible = onImageVisible,
                        onRetryImage = onRetryImage,
                        onInlineAction = onInlineAction,
                        modifier = incomingModifier,
                    )
                }
            }
        }
    }
}



@Composable
private fun ReaderPageSpread(
    settings: ReaderSettingsUiState,
    pageLayout: ReaderPageLayout,
    tableScrollStates: MutableMap<String, ScrollState>,
    spread: ReaderSpread,
    dual: Boolean,
    imageStore: ReaderImageStore,
    onImageVisible: (ReaderBlock.Image) -> Unit,
    onRetryImage: (ReaderBlock.Image) -> Unit,
    onInlineAction: (ReaderInlineKind) -> Unit,
    modifier: Modifier,
    outgoing: Boolean = false,
) {
    val artworkOnly = pageLayout.artworkOnly
    val window = pageLayout.window
    val spreadMeasurer = if (window == null) rememberTextMeasurer() else null
    val textMeasurer = window?.textMeasurer ?: requireNotNull(spreadMeasurer)
    val columnWidthPx = window?.pageWidthPx ?: 0
    val columns = if (dual && (!artworkOnly || pageLayout.pairArtwork && spread.pages.size > 1)) 2 else 1
    Row(
        if (artworkOnly) modifier else modifier.padding(horizontal = pageLayout.marginHorizontal, vertical = pageLayout.marginVertical),
        horizontalArrangement = Arrangement.spacedBy(pageLayout.marginHorizontal),
    ) {
        repeat(columns) { visualColumn ->
            val column = if (pageLayout.rightToLeft) columns - 1 - visualColumn else visualColumn
            val page = spread.pages.getOrNull(column)
            val accessibility = if (outgoing) Modifier.clearAndSetSemantics { } else Modifier
            val overflow = if (page?.segments?.any { it.oversized } == true) Modifier.verticalScroll(rememberScrollState()) else Modifier
            Column(Modifier.weight(1f).fillMaxSize().testTag("reader-page-column-$column").then(accessibility).then(overflow)) {
                page?.segments?.forEachIndexed { segmentIndex, segment ->
                    val item = segment.projectedItem ?: pageLayout.items.getOrNull(segment.itemIndex) ?: return@forEachIndexed
                    ReaderBlockSegmentView(
                        item = item,
                        segment = segment,
                        spacingBefore = item.spacingBefore(segmentIndex == 0, settings.paragraphSpacing.dp),
                        tableScrollStates = tableScrollStates,
                        settings = settings,
                        imageStore = imageStore,
                        onImageVisible = onImageVisible,
                        onRetryImage = onRetryImage,
                        onInlineAction = onInlineAction,
                        columnWidthPx = columnWidthPx,
                        textMeasurer = textMeasurer,
                        modifier = Modifier.fillMaxWidth(),
                        artwork = artworkOnly,
                    )
                }
            }
        }
    }
}

private val PostCardShapeFull = RoundedCornerShape(12.dp)
private val PostCardShapeTop = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
private val PostCardShapeBottom = RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp)

private fun Modifier.postCardBackground(
    color: Color,
    startsCard: Boolean,
    endsCard: Boolean,
): Modifier = when {
    !startsCard && !endsCard -> background(color)
    startsCard && endsCard -> background(color, PostCardShapeFull)
    color.alpha < 1f -> background(color, if (startsCard) PostCardShapeTop else PostCardShapeBottom)
    else -> drawBehind {
        // Uniform circular drawRoundRect + flat-edge drawRect matches RoundedCornerShape(top/bottom = 12.dp)
        // pixel-for-pixel for opaque fills while reusing Skia's CircularRRectOp + FillRectOp pipelines
        // instead of compiling a separate AAConvexPathOp mid-page-turn.
        val r = 12.dp.toPx().coerceAtMost(minOf(size.width, size.height) * 0.5f)
        drawRoundRect(color = color, cornerRadius = CornerRadius(r, r))
        if (size.height > r) {
            val top = if (startsCard) size.height - r else 0f
            drawRect(color = color, topLeft = Offset(0f, top), size = Size(size.width, r))
        }
    }
}

@Composable
private fun ReaderLayoutItemView(
    item: ReaderLayoutItem,
    settings: ReaderSettingsUiState,
    tableScrollStates: MutableMap<String, ScrollState>,
    imageStore: ReaderImageStore,
    onImageVisible: (ReaderBlock.Image) -> Unit,
    onRetryImage: (ReaderBlock.Image) -> Unit,
    onInlineAction: (ReaderInlineKind) -> Unit,
    columnWidthPx: Int,
    textMeasurer: TextMeasurer,
    modifier: Modifier,
    spacingBefore: Dp,
    maximumImageHeightPx: Int,
    scrollImageRatios: MutableMap<String, Float>? = null,
    displayStart: Int = 0,
    displayEnd: Int? = null,
    completesItem: Boolean = true,
    imageHeightPx: Int? = null,
    measuredText: MeasuredReaderText? = null,
    tableSegments: List<ReaderTableSegmentCell>? = null,
    onTableCellLayout: (Int, TextLayoutResult) -> Unit = { _, _ -> },
    artwork: Boolean = false,
) {
    val group = item.postGroup
    val colors = MaterialTheme.colorScheme
    val startsCard = item.postHeader && displayStart == 0
    val endsCard = item.postGroupEnd && completesItem
    val containerColor = colors.surfaceContainer
    val cardModifier = Modifier.postCardBackground(containerColor, startsCard, endsCard)
    // Each independently virtualized fragment fills through its internal gap. Only the
    // outermost ends round off, including when a measured reply spans pages or columns.
    val groupedModifier = if (group == null) modifier.padding(top = spacingBefore) else {
        modifier.padding(top = if (startsCard) spacingBefore else 0.dp)
            .then(cardModifier)
            .padding(start = item.cardInset, end = item.cardInset,
                top = if (startsCard) 0.dp else spacingBefore, bottom = if (endsCard) item.bottomInset else 0.dp)
            .semantics { stateDescription = item.postGroupSummary ?: "" }
    }
    val density = LocalDensity.current
    val innerWidthPx = item.contentWidth(columnWidthPx, density)
    when {
        item.kind == ReaderLayoutItemKind.TABLE_ROW -> {
            val table = item.block as ReaderBlock.Table
            val row = table.rows[item.tableRowIndex ?: return]
            val columnCount = item.tableColumnCount
            val bodyStyle = readerBodyStyle(settings)
            val scrollState = tableScrollStates.getOrPut(table.blockId) { ScrollState(0) }
            Box(groupedModifier.fillMaxWidth()) {
                val columnWidthPx = readerTableColumnWidthPx(item, innerWidthPx, bodyStyle, density)
                Row(Modifier.horizontalScroll(scrollState)) {
                repeat(columnCount) { index ->
                    val cell = row.cells.getOrNull(index)
                    val cellSegment = tableSegments?.getOrNull(index)
                    val text = item.tableCells?.getOrNull(index) ?: ReaderRichText.create("", emptyList())
                    val style = bodyStyle.copy(fontWeight = if (cell?.header == true) FontWeight.SemiBold else bodyStyle.fontWeight)
                    val measurement = cellSegment?.measurement ?: remember(text, style, columnWidthPx, density, textMeasurer) {
                        val padding = with(density) { 4.dp.roundToPx() }
                        measureReaderText(text, 0, text.displayText.length, style, textMeasurer, density, columnWidthPx - 2 * padding)
                    }
                    Box(
                        Modifier.width(with(density) { columnWidthPx.toDp() })
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            .padding(4.dp),
                    ) {
                        ReaderInlineText(
                            richText = text,
                            onInlineAction = onInlineAction,
                            start = cellSegment?.start ?: 0,
                            end = cellSegment?.end ?: text.displayText.length,
                            measured = measurement,
                            onTextLayout = { layout -> onTableCellLayout(index, layout) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            }
        }
        item.block is ReaderBlock.Image -> {
            val block = item.block
            val gallery = item.canonical && !artwork
            // Geometry is fixed for this mounted slot. Late pixels are fitted, never a new lazy-item height.
            Box(groupedModifier.fillMaxWidth()) {
                val side = with(density) { 48.dp.roundToPx() }
                val controlsHeight = if (gallery) density.readerImageControlsHeightPx(innerWidthPx) else 0
                val controlsWidthPx = if (gallery && innerWidthPx < side) side else innerWidthPx
                val imageGroup = if (gallery && innerWidthPx < side) {
                    Modifier.horizontalScroll(rememberScrollState()).width(48.dp)
                } else Modifier.fillMaxWidth()
                Column(imageGroup, horizontalAlignment = Alignment.CenterHorizontally) {
                val picture = if (imageHeightPx != null) {
                    Modifier.fillMaxWidth().height(with(density) { (imageHeightPx - controlsHeight).coerceAtLeast(1).toDp() })
                } else {
                    val ratio = requireNotNull(scrollImageRatios).getOrPut(block.blockId) {
                        val width = block.width
                        val height = block.height
                        val known = imageStore[block.blockId].pixels()
                        when {
                            width != null && height != null -> width.toFloat() / height
                            block.aspectRatio != null -> requireNotNull(block.aspectRatio).toFloat()
                            known != null -> known.width.toFloat() / known.height
                            else -> 0.75f
                        }
                    }
                    Modifier.fillMaxWidth().heightIn(max = with(density) { maximumImageHeightPx.toDp() })
                        .aspectRatio(ratio)
                }
                key(block) { ReaderImageBlock(block, imageStore, onImageVisible, onRetryImage, picture,
                    artwork, controlsHeightPx = controlsHeight, controlsWidthPx = controlsWidthPx) }
                }
            }
        }
        item.block is ReaderBlock.Divider -> HorizontalDivider(modifier = groupedModifier)
        item.richText != null -> {
            val textPlan = requireNotNull(measuredText)
            val richText = item.richText
            val end = displayEnd ?: richText.displayText.length
            if (item.postHeader) {
                val jump = LocalReaderPostJump.current
                val pid = item.replyTarget
                val active = LocalReaderControlsActive.current
                Row(groupedModifier.fillMaxWidth().heightIn(min = item.headerHeight), verticalAlignment = Alignment.CenterVertically) {
                    item.avatar?.let { avatar ->
                        Box(Modifier.width(item.avatarLane)) {
                            if (displayStart == 0) ReaderImageBlock(avatar, imageStore, onImageVisible, onRetryImage,
                                Modifier.size(32.dp).clip(CircleShape), avatar = true)
                        }
                    }
                    ReaderInlineText(richText, onInlineAction, null, Modifier.weight(1f),
                        displayStart, end, textPlan, colors.onSurface)
                    if (pid != null && displayStart > 0) Spacer(Modifier.width(item.replyLane))
                    if (pid != null && displayStart == 0) {
                        val label = stringResource(R.string.reader_reply_target, pid)
                        val action = if (jump == null) Modifier else Modifier.clickable(enabled = active(), role = Role.Button,
                            onClickLabel = label) { if (active()) jump(pid) }
                        Box(Modifier.width(item.replyLane).height(item.headerHeight).then(action), contentAlignment = Alignment.Center) {
                            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, color = if (jump == null) colors.onSurfaceVariant else colors.primary)
                        }
                    }
                }
                return
            }
            val foreground = if (item.signature || item.block is ReaderBlock.Quote) colors.onSurfaceVariant else colors.onBackground
            val textModifier = when {
                item.block is ReaderBlock.Quote -> groupedModifier.background(colors.surfaceContainerHigh, MaterialTheme.shapes.small)
                    .drawBehind { drawRect(colors.onSurfaceVariant, Offset.Zero, Size(2.dp.toPx(), size.height)) }
                    .padding(8.dp)
                item.signature && item.kind == ReaderLayoutItemKind.POST_HEADER -> groupedModifier.drawBehind {
                    drawRect(colors.outlineVariant, Offset.Zero, Size(size.width, 1.dp.toPx()))
                }
                else -> groupedModifier
            }
            if (item.listMarker != null) {
                val style = item.textStyle(readerBodyStyle(settings), readerHeadingStyle(settings))
                val markerWidth = readerListMarkerWidthPx(item, style, textMeasurer, density) -
                    with(density) { ((item.listDepth - 1).coerceAtLeast(0) * 18).dp.roundToPx() }
                Row(textModifier.fillMaxWidth()) {
                    if (item.listDepth > 1) Spacer(Modifier.width(((item.listDepth - 1) * 18).dp))
                    if (displayStart == 0 && !item.continuation) {
                        Text(item.listMarker, modifier = Modifier.width(with(density) { markerWidth.toDp() }),
                            style = style.copy(textIndent = androidx.compose.ui.text.style.TextIndent.None), maxLines = 1)
                    } else {
                        Spacer(Modifier.width(with(density) { markerWidth.toDp() }))
                    }
                    ReaderInlineText(
                        richText = richText,
                        start = displayStart,
                        end = end,
                        measured = textPlan,
                        onInlineAction = onInlineAction,
                        foreground = foreground,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                ReaderInlineText(
                    richText = richText,
                    start = displayStart,
                    end = end,
                    measured = textPlan,
                    onInlineAction = onInlineAction,
                    foreground = foreground,
                    modifier = textModifier.fillMaxWidth(),
                )
            }
        }
        else -> Unit
    }
}

@Composable
private fun ReaderInlineText(
    richText: ReaderRichText,
    onInlineAction: (ReaderInlineKind) -> Unit,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    modifier: Modifier,
    start: Int = 0,
    end: Int = richText.displayText.length,
    measured: MeasuredReaderText,
    foreground: Color = MaterialTheme.colorScheme.onBackground,
) {
    val density = LocalDensity.current
    val layout = measured.body
    val actions = if (richText.hasActions) remember(richText, start, end) { richText.actions(start, end) } else emptyList()
    val accessibleText = remember(richText, start, end) { AnnotatedString(richText.accessibleText(start, end)) }
    val annotationText = if (measured.rubies.isEmpty()) "" else remember(measured) {
        measured.rubies.flatMap { it.annotations }.joinToString("\n") { it.layout.layoutInput.text.text }
    }
    if (onTextLayout != null) SideEffect { onTextLayout(layout) }
    val textModifier = modifier.fillMaxWidth().height(with(density) { layout.size.height.toDp() })
        .semantics {
            text = accessibleText
            if (annotationText.isNotEmpty()) contentDescription = annotationText
            getTextLayoutResult { result -> result.add(layout); true }
        }
    val interactive = if (actions.isEmpty()) textModifier else {
        val latestAction by rememberUpdatedState(onInlineAction)
        val active by rememberUpdatedState(LocalReaderControlsActive.current)
        textModifier.semantics {
            customActions = actions.map { (label, kind) ->
                CustomAccessibilityAction(label) { if (active()) { latestAction(kind); true } else false }
            }
        }.pointerInput(richText, start, end, measured) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val action = richText.actionAt(down.position, measured, start)
                    if (action != null) {
                        down.consume()
                        val up = awaitReaderRelease(down)
                        if (up != null) {
                            up.consume()
                            if (active() && richText.actionAt(up.position, measured, start) == action) {
                                latestAction(action)
                            }
                        }
                    }
                }
        }
    }
    Canvas(interactive) {
            drawText(layout, color = foreground)
            measured.rubies.forEachIndexed { index, ruby ->
                val bounds = layout.placeholderRects.getOrNull(index) ?: return@forEachIndexed
                ruby.annotations.forEach { annotation ->
                    drawText(annotation.layout, color = foreground,
                        topLeft = Offset(bounds.left + annotation.x, bounds.top + annotation.y))
                }
                ruby.base?.let { base ->
                    drawText(base, color = foreground, topLeft = Offset(
                        bounds.left + (bounds.width - base.size.width) / 2f, bounds.top + ruby.baseTopPx))
                }
            }
        }
}

@Composable
private fun ReaderBlockSegmentView(
    item: ReaderLayoutItem,
    segment: ReaderPageSegment,
    spacingBefore: Dp,
    tableScrollStates: MutableMap<String, ScrollState>,
    settings: ReaderSettingsUiState,
    imageStore: ReaderImageStore,
    onImageVisible: (ReaderBlock.Image) -> Unit,
    onRetryImage: (ReaderBlock.Image) -> Unit,
    onInlineAction: (ReaderInlineKind) -> Unit,
    columnWidthPx: Int,
    textMeasurer: TextMeasurer,
    modifier: Modifier,
    artwork: Boolean,
) {
    ReaderLayoutItemView(
        item = item,
        tableScrollStates = tableScrollStates,
        settings = settings,
        imageStore = imageStore,
        onImageVisible = onImageVisible,
        onRetryImage = onRetryImage,
        onInlineAction = onInlineAction,
        columnWidthPx = columnWidthPx,
        textMeasurer = textMeasurer,
        modifier = modifier,
        spacingBefore = spacingBefore,
        maximumImageHeightPx = segment.measuredHeightPx,
        displayStart = segment.startCharacterIndex,
        displayEnd = segment.endCharacterIndex,
        completesItem = segment.completes(item),
        imageHeightPx = segment.measuredHeightPx.takeIf { item.block is ReaderBlock.Image },
        measuredText = segment.measuredText,
        tableSegments = segment.tableCells.takeIf { item.kind == ReaderLayoutItemKind.TABLE_ROW },
        artwork = artwork,
    )
}

@Composable
private fun ReaderImageBlock(
    block: ReaderBlock.Image,
    imageStore: ReaderImageStore,
    onVisible: (ReaderBlock.Image) -> Unit,
    onRetry: (ReaderBlock.Image) -> Unit,
    modifier: Modifier,
    artwork: Boolean = false,
    avatar: Boolean = false,
    controlsHeightPx: Int = 0,
    controlsWidthPx: Int = 0,
) {
    val visibilityOwner = LocalReaderImageVisibilityOwner.current
    val bodyDocument = LocalReaderBodyDocument.current
    val onHidden = LocalReaderImageHidden.current
    val activeOwner = visibilityOwner?.takeIf { bodyDocument == null || it.document === bodyDocument }
    DisposableEffect(block.resource, block.blockId, visibilityOwner, bodyDocument) {
        // Visible and Hidden retain the same mount-time route epoch, even after callback replacement.
        if (visibilityOwner != null) {
            if (activeOwner != null) activeOwner.mount(block, onVisible, onHidden)
        } else {
            onVisible(block)
        }
        onDispose {
            if (visibilityOwner != null) {
                if (activeOwner != null) activeOwner.unmount(block)
            } else {
                onHidden(block)
            }
        }
    }
    val state = imageStore[block.blockId]
    val bitmap = when (state) {
        is CoverUiState.Ready -> state.bitmap
        is CoverUiState.StaleReady -> state.bitmap
        else -> null
    }
    if (avatar) {
        if (bitmap == null) Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest))
        else Image(remember(bitmap) { bitmap.asImageBitmap() }, contentDescription = null, modifier = modifier,
            contentScale = ContentScale.Crop,
            colorFilter = if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) EInkGrayscaleColorFilter else null)
        return
    }
    val illustrations = LocalReaderIllustrations.current
    val gallery = controlsHeightPx > 0
    val index = if (gallery) illustrations?.index(block) else null
    val active = LocalReaderControlsActive.current
    if (artwork && bitmap != null) {
        Image(
            bitmap = remember(bitmap) { bitmap.asImageBitmap() },
            contentDescription = block.altText,
            modifier = modifier,
            contentScale = ContentScale.Fit,
            colorFilter = if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) EInkGrayscaleColorFilter else null,
        )
        return
    }
    val label = block.altText ?: stringResource(R.string.reader_illustration)
    val failure = state.failed()
    if (failure && gallery) {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        HostMediaImage(state, label, { if (active()) onRetry(block) }, modifier, retryEnabled = active(), clipToRoundedShape = false)
    }
    if (gallery && illustrations != null && index != null) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(illustrations.selected, illustrations.returnFocus) {
            if (illustrations.selected == null && illustrations.returnFocus == index && active()) {
                illustrations.returnFocus = null
                focus.requestFocus()
            }
        }
        val density = LocalDensity.current
        val stacked = controlsHeightPx > with(density) { 48.dp.roundToPx() }
        val centeredThresholdPx = with(density) { 144.dp.roundToPx() }
        Box(Modifier.fillMaxWidth().height(with(density) { controlsHeightPx.toDp() })) {
            if (failure) {
                TsuyomiIconButton(TsuyomiIcons.Refresh, stringResource(R.string.reader_retry_image),
                    { if (active()) onRetry(block) }, Modifier.align(if (stacked) Alignment.TopCenter else Alignment.CenterStart),
                    enabled = active())
            }
            TsuyomiIconButton(TsuyomiIcons.Fullscreen, stringResource(R.string.reader_gallery_open, index + 1),
                onClick = { if (active()) illustrations.open(index) },
                modifier = Modifier.align(when {
                    stacked -> Alignment.BottomCenter
                    controlsWidthPx >= centeredThresholdPx -> Alignment.Center
                    else -> Alignment.CenterEnd
                }).focusRequester(focus),
                enabled = active(),
                iconModifier = Modifier.size(20.dp), iconTint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f))
        }
    }
}

@Composable
private fun Modifier.readerTapZones(
    gestureOwner: ReaderCallbackLifetime,
    pagingEnabled: Boolean,
    tapPagingEnabled: Boolean,
    onPrevious: () -> Boolean,
    onCenter: () -> Boolean,
    onNext: () -> Boolean,
    onDragStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    rightToLeft: Boolean,
    inputEnabled: Boolean,
    artworkActions: List<CustomAccessibilityAction> = emptyList(),
): Modifier {
    val currentTapPagingEnabled by rememberUpdatedState(tapPagingEnabled)
    val currentRightToLeft by rememberUpdatedState(rightToLeft)
    val currentInputEnabled by rememberUpdatedState(inputEnabled)
    val tap by rememberUpdatedState<(Float) -> Unit> { fraction ->
        when {
            !currentTapPagingEnabled -> onCenter()
            fraction < 0.3f -> if (!(if (currentRightToLeft) onNext() else onPrevious())) onCenter()
            fraction > 0.7f -> if (!(if (currentRightToLeft) onPrevious() else onNext())) onCenter()
            else -> onCenter()
        }
    }
    return semantics {
        onClick(label = "显示或隐藏阅读控制", action = onCenter)
        customActions = listOf(
            CustomAccessibilityAction("上一页") { onPrevious() },
            CustomAccessibilityAction("下一页") { onNext() },
        ) + artworkActions
    }.then(
        if (pagingEnabled) {
            val currentOnDragStart by rememberUpdatedState(onDragStart)
            val currentOnDrag by rememberUpdatedState(onDrag)
            val currentOnDragEnd by rememberUpdatedState(onDragEnd)
            val currentOnDragCancel by rememberUpdatedState(onDragCancel)
            // A drag changes rendering every frame; callback replacement is not a new gesture owner.
            Modifier.pointerInput(gestureOwner) {
                detectHorizontalDragGestures(
                    onDragStart = { currentOnDragStart() },
                    onHorizontalDrag = { change, dragAmount ->
                        currentOnDrag(dragAmount)
                        change.consume()
                    },
                    onDragEnd = { currentOnDragEnd() },
                    onDragCancel = { currentOnDragCancel() },
                )
            }
        } else {
            Modifier
        },
    ).pointerInput(gestureOwner) {
        awaitEachGesture {
            val down = awaitFirstDown()
            if (!currentInputEnabled) return@awaitEachGesture
            down.consume()
            val up = awaitReaderRelease(down) ?: return@awaitEachGesture
            if (!currentInputEnabled) return@awaitEachGesture
            up.consume()
            if (gestureOwner.active && up.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                tap(down.position.x / size.width)
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.awaitReaderRelease(down: PointerInputChange): PointerInputChange? {
    while (true) {
        val change = awaitPointerEvent().changes.singleOrNull() ?: return null
        if (change.isConsumed || change.id != down.id || (change.position - down.position).getDistance() > viewConfiguration.touchSlop ||
            change.position.x < 0 || change.position.y < 0 || change.position.x >= size.width || change.position.y >= size.height) return null
        if (!change.pressed) return change.takeIf { it.previousPressed }
        if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) return null
    }
}

private const val ReaderPageSwipeThresholdFraction = 0.18f

private fun readerSettingsSaver(requestedFlow: ReaderFlow) = Saver<ReaderSettingsUiState, List<Any>>(
    save = { state ->
        listOf(
            state.fontSize,
            state.lineHeight,
            state.horizontalMargin,
            state.paragraphSpacing,
            state.flow.name,
            state.lockPortrait,
            state.progressVisible,
            state.immersive,
            state.keepAwake,
            state.volumePaging,
            state.theme.name,
            state.fontFamily,
            state.fontWeight,
            state.letterSpacing,
            state.firstLineIndent,
            state.verticalMargin,
            state.textAlignment,
            state.foregroundColor.orEmpty(),
            state.backgroundColor.orEmpty(),
        )
    },
    restore = { values ->
        ReaderSettingsUiState(
            fontSize = values[0] as Float,
            lineHeight = values[1] as Float,
            horizontalMargin = values[2] as Float,
            paragraphSpacing = values[3] as Float,
            // Hydrated requested flow outranks the saved renderer's presentation on entry.
            flow = requestedFlow,
            lockPortrait = values.getOrNull(5) as? Boolean ?: false,
            progressVisible = values.getOrNull(6) as? Boolean ?: true,
            immersive = values.getOrNull(7) as? Boolean ?: false,
            keepAwake = values.getOrNull(8) as? Boolean ?: true,
            volumePaging = values.getOrNull(9) as? Boolean ?: true,
            theme = values.getOrNull(10)?.let { runCatching { ReaderTheme.valueOf(it as String) }.getOrNull() }
                ?: ReaderTheme.PAPER,
            fontFamily = values.getOrNull(11) as? String ?: "system",
            fontWeight = (values.getOrNull(12) as? Int).takeIf { it in setOf(400, 500) } ?: 400,
            letterSpacing = values.getOrNull(13) as? Float ?: 0f,
            firstLineIndent = values.getOrNull(14) as? Float ?: 0f,
            verticalMargin = values.getOrNull(15) as? Float ?: 24f,
            textAlignment = values.getOrNull(16) as? String ?: "start",
            foregroundColor = (values.getOrNull(17) as? String)?.takeIf { it.isNotEmpty() },
            backgroundColor = (values.getOrNull(18) as? String)?.takeIf { it.isNotEmpty() },
        )
    },
)

private fun derivedReaderScheme(
    background: Color,
    foreground: Color,
    secondary: Color? = null,
): androidx.compose.material3.ColorScheme {
    val isDark = background.luminance() < 0.5f
    val base = if (isDark) TsuyomiDarkColorScheme else TsuyomiLightColorScheme
    val lowest = if (isDark) androidx.compose.ui.graphics.lerp(background, Color.Black, 0.25f)
        else androidx.compose.ui.graphics.lerp(background, Color.White, 0.55f)
    return base.copy(
        background = background,
        surface = background,
        onBackground = foreground,
        onSurface = foreground,
        onSurfaceVariant = secondary ?: androidx.compose.ui.graphics.lerp(foreground, background, 0.28f),
        surfaceContainerLowest = lowest,
        surfaceContainerLow = androidx.compose.ui.graphics.lerp(background, foreground, 0.03f),
        surfaceContainer = androidx.compose.ui.graphics.lerp(background, foreground, 0.055f),
        surfaceContainerHigh = androidx.compose.ui.graphics.lerp(background, foreground, 0.085f),
        surfaceContainerHighest = androidx.compose.ui.graphics.lerp(background, foreground, 0.125f),
        surfaceVariant = androidx.compose.ui.graphics.lerp(background, foreground, 0.07f),
        outlineVariant = androidx.compose.ui.graphics.lerp(background, foreground, 0.19f),
    )
}

private fun readerColorScheme(
    theme: ReaderTheme,
    foregroundColor: String?,
    backgroundColor: String?,
) = when (theme) {
    ReaderTheme.PAPER -> TsuyomiLightColorScheme.copy(
        background = Color(0xFFFFFBF2),
        surface = Color(0xFFFFFBF2),
        onBackground = Color(0xFF292723),
        onSurface = Color(0xFF292723),
        onSurfaceVariant = Color(0xFF5F5B53),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFFAF5E8),
        surfaceContainer = Color(0xFFF4EDE0),
        surfaceContainerHigh = Color(0xFFEDE4D3),
        surfaceContainerHighest = Color(0xFFE4DAC6),
        surfaceVariant = Color(0xFFECE4D4),
        outlineVariant = Color(0xFFD5CCB9),
    )
    ReaderTheme.WARM_GRAY -> TsuyomiLightColorScheme.copy(
        background = Color(0xFFF0EEE9),
        surface = Color(0xFFF0EEE9),
        onBackground = Color(0xFF292825),
        onSurface = Color(0xFF292825),
        onSurfaceVariant = Color(0xFF5D5A54),
        surfaceContainerLowest = Color(0xFFF7F5F1),
        surfaceContainerLow = Color(0xFFEBE8E1),
        surfaceContainer = Color(0xFFE5E1D9),
        surfaceContainerHigh = Color(0xFFDED9D0),
        surfaceContainerHighest = Color(0xFFD5CFC5),
        surfaceVariant = Color(0xFFE0DCD3),
        outlineVariant = Color(0xFFC8C2B6),
    )
    ReaderTheme.NIGHT_INK -> TsuyomiDarkColorScheme.copy(
        background = Color(0xFF202124),
        surface = Color(0xFF202124),
        onBackground = Color(0xFFE8EAED),
        onSurface = Color(0xFFE8EAED),
        onSurfaceVariant = Color(0xFFBDC1C6),
        surfaceContainerLowest = Color(0xFF17181A),
        surfaceContainerLow = Color(0xFF25262A),
        surfaceContainer = Color(0xFF2B2D31),
        surfaceContainerHigh = Color(0xFF33363B),
        surfaceContainerHighest = Color(0xFF3C4046),
        surfaceVariant = Color(0xFF303236),
        outlineVariant = Color(0xFF4A4D53),
    )
    ReaderTheme.BLACK -> TsuyomiDarkColorScheme.copy(
        background = Color.Black,
        surface = Color.Black,
        onBackground = Color.White,
        onSurface = Color.White,
        onSurfaceVariant = Color(0xFFD0D0D0),
        surfaceContainerLowest = Color.Black,
        surfaceContainerLow = Color(0xFF0E0E0E),
        surfaceContainer = Color(0xFF141414),
        surfaceContainerHigh = Color(0xFF1C1C1C),
        surfaceContainerHighest = Color(0xFF262626),
        surfaceVariant = Color(0xFF1A1A1A),
        outlineVariant = Color(0xFF383838),
    )
    ReaderTheme.INK_GREEN -> TsuyomiLightColorScheme.copy(
        background = Color(0xFFEFF4E8),
        surface = Color(0xFFEFF4E8),
        onBackground = Color(0xFF1B2A1F),
        onSurface = Color(0xFF1B2A1F),
        onSurfaceVariant = Color(0xFF506055),
        surfaceContainerLowest = Color(0xFFF6FAF0),
        surfaceContainerLow = Color(0xFFE8EFE0),
        surfaceContainer = Color(0xFFE1E9D7),
        surfaceContainerHigh = Color(0xFFD8E2CC),
        surfaceContainerHighest = Color(0xFFCDD9C0),
        surfaceVariant = Color(0xFFDBE4D0),
        outlineVariant = Color(0xFFC0CCB3),
    )
    ReaderTheme.CUSTOM -> {
        val fallback = theme.palette()
        derivedReaderScheme(
            background = backgroundColor.readerColor() ?: Color(fallback.background),
            foreground = foregroundColor.readerColor() ?: Color(fallback.foreground),
        )
    }
    else -> {
        val p = theme.palette()
        derivedReaderScheme(Color(p.background), Color(p.foreground), Color(p.secondary))
    }
}

private fun String?.readerColor(): Color? =
    this?.takeIf { it.matches(Regex("^#[0-9A-F]{6}$")) }
        ?.substring(1)
        ?.toLongOrNull(16)
        ?.let { rgb -> Color(0xFF000000L or rgb) }

private fun readerTheme(value: String?): ReaderTheme = when (value) {
    "sepia" -> ReaderTheme.SEPIA
    "warmGray" -> ReaderTheme.WARM_GRAY
    "inkGreen" -> ReaderTheme.INK_GREEN
    "mistBlue" -> ReaderTheme.MIST_BLUE
    "blushPaper" -> ReaderTheme.BLUSH_PAPER
    "warmNight" -> ReaderTheme.WARM_NIGHT
    "midnightBlue" -> ReaderTheme.MIDNIGHT_BLUE
    "nightInk" -> ReaderTheme.NIGHT_INK
    "black" -> ReaderTheme.BLACK
    "custom" -> ReaderTheme.CUSTOM
    else -> ReaderTheme.PAPER
}

private fun String?.readerFlow(): ReaderFlow = when (this) {
    "scroll" -> ReaderFlow.SCROLL
    "dual" -> ReaderFlow.DUAL
    else -> ReaderFlow.PAGED
}

private fun ReaderFlow.presentation(): ReaderPresentation = when (this) {
    ReaderFlow.SCROLL -> ReaderPresentation.SCROLL
    ReaderFlow.PAGED -> ReaderPresentation.PAGED
    ReaderFlow.DUAL -> ReaderPresentation.DUAL_PAGE
}

private fun ReaderPresentation.flow(): ReaderFlow = when (this) {
    ReaderPresentation.SCROLL -> ReaderFlow.SCROLL
    ReaderPresentation.PAGED -> ReaderFlow.PAGED
    ReaderPresentation.DUAL_PAGE -> ReaderFlow.DUAL
}

private fun ReaderFlow.portableValue(): String = when (this) {
    ReaderFlow.SCROLL -> "scroll"
    ReaderFlow.PAGED -> "paged"
    ReaderFlow.DUAL -> "dual"
}

private fun ReaderTheme.portableValue(): String = when (this) {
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
}

