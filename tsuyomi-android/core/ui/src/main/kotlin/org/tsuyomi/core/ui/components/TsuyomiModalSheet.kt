/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ModalBottomSheetDefaults
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.display.displayGrayscaleLayer
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.core.ui.theme.TsuyomiEInkPalette
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import org.tsuyomi.core.ui.R
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier

/**
 * Core-owned modal sheet state facade. Feature code can preserve partial/expanded transitions
 * without importing Material sheet types.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Stable
class TsuyomiModalSheetController internal constructor(
    internal val delegate: SheetState,
) {
    internal var instantDismiss: (() -> Unit)? = null
    val isExpanded: Boolean
        get() = instantDismiss != null || delegate.currentValue == SheetValue.Expanded

    val targetExpanded: Boolean
        get() = instantDismiss != null || delegate.targetValue == SheetValue.Expanded

    internal var programmaticPartial = false
    internal var swipeDismissInFlight = false

    suspend fun expand() {
        if (instantDismiss == null) delegate.expand()
    }

    /** Falls back to hiding when layout supplies no partial-expanded anchor. */
    suspend fun partialExpand() {
        instantDismiss?.let { it(); return }
        programmaticPartial = true
        try {
            if (delegate.hasPartiallyExpandedState) delegate.partialExpand() else delegate.hide()
        } finally {
            programmaticPartial = false
        }
    }

    suspend fun hide() {
        val dismiss = instantDismiss
        if (dismiss == null) delegate.hide() else dismiss()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberTsuyomiModalSheetController(
    allowPartiallyExpanded: Boolean = false,
    onExpandedSwipeDismiss: (() -> Unit)? = null,
): TsuyomiModalSheetController {
    val scope = rememberCoroutineScope()
    val latestSwipeDismiss = rememberUpdatedState(onExpandedSwipeDismiss)
    val controllerHolder = remember { arrayOfNulls<TsuyomiModalSheetController>(1) }
    val delegate = rememberModalBottomSheetState(
        skipPartiallyExpanded = !allowPartiallyExpanded,
        confirmValueChange = { target ->
            val current = controllerHolder[0]
            if (target == SheetValue.PartiallyExpanded && latestSwipeDismiss.value != null &&
                current != null && !current.programmaticPartial && (current.isExpanded || current.targetExpanded)
            ) {
                if (!current.swipeDismissInFlight) {
                    current.swipeDismissInFlight = true
                    scope.launch {
                        try {
                            current.hide()
                            latestSwipeDismiss.value?.invoke()
                        } finally {
                            current.swipeDismissInFlight = false
                        }
                    }
                }
                false
            } else true
        },
    )
    val controller = remember(delegate) { TsuyomiModalSheetController(delegate) }
    SideEffect { controllerHolder[0] = controller }
    return controller
}

/** Host-owned Material 3 modal sheet for feature-supplied semantic content. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TsuyomiModalSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    controller: TsuyomiModalSheetController? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val colorScheme = MaterialTheme.colorScheme
    val resolvedController = controller ?: rememberTsuyomiModalSheetController()
    val modalController = LocalTsuyomiModalController.current
    val latestDismiss = rememberUpdatedState(onDismissRequest)
    if (eInk) {
        DisposableEffect(resolvedController) {
            modalController.push()
            resolvedController.instantDismiss = { latestDismiss.value() }
            onDispose {
                resolvedController.instantDismiss = null
                modalController.pop()
            }
        }
        Popup(
            popupPositionProvider = FullWindowPopupPositionProvider,
            onDismissRequest = onDismissRequest,
            properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = false, clippingEnabled = false),
        ) {
            androidx.compose.material3.Surface(
                modifier = modifier.fillMaxSize().displayGrayscaleLayer(),
                color = TsuyomiEInkPalette.Paper,
                contentColor = TsuyomiEInkPalette.Ink,
            ) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
                    TsuyomiButton(
                        text = stringResource(R.string.coreui_close),
                        onClick = onDismissRequest,
                        style = TsuyomiButtonStyle.SECONDARY,
                        modifier = Modifier.align(Alignment.End).padding(TsuyomiSpacing.Sm),
                    )
                    Column(Modifier.fillMaxWidth().weight(1f), content = content)
                }
            }
        }
        return
    }
    val sheetShape = if (eInk) RoundedCornerShape(4.dp) else BottomSheetDefaults.ExpandedShape
    val sheetModifier = if (eInk) {
        modifier.border(BorderStroke(1.dp, colorScheme.outline), sheetShape)
    } else {
        modifier
    }
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = resolvedController.delegate,
        modifier = sheetModifier.displayGrayscaleLayer(),
        sheetGesturesEnabled = !eInk,
        shape = sheetShape,
        containerColor = if (eInk) TsuyomiEInkPalette.Paper else colorScheme.surfaceContainerLow,
        contentColor = colorScheme.onSurface,
        tonalElevation = 0.dp,
        scrimColor = if (eInk) Color.Transparent else BottomSheetDefaults.ScrimColor,
        dragHandle = if (eInk) null else { { BottomSheetDefaults.DragHandle() } },
        properties = if (eInk) {
            ModalBottomSheetProperties(shouldDismissOnClickOutside = false)
        } else {
            ModalBottomSheetDefaults.properties
        },
        content = content,
    )
}

/**
 * Host controller for [TsuyomiInWindowBottomSheet] allowing callers to trigger an animated dismiss
 * from system back handlers without requiring activity dependencies in `:core:ui`.
 */
@Stable
class TsuyomiInWindowSheetController {
    internal var onRequestDismiss: (() -> Unit)? = null

    fun dismiss() {
        onRequestDismiss?.invoke()
    }
}

/**
 * In-window modal bottom sheet avoiding a second WindowManager Dialog window on Standard displays.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TsuyomiInWindowBottomSheet(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    controller: TsuyomiInWindowSheetController? = null,
    dismissContentDescription: String = stringResource(R.string.coreui_close),
    content: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    val latestOnDismiss by rememberUpdatedState(onDismissRequest)
    val latestOnExpandedChange by rememberUpdatedState(onExpandedChange)
    val instantMotion = LocalDisplayEnvironment.current.instantMotion || rememberSystemReducedMotion()
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 80.dp.toPx() }
    val expandThresholdPx = with(density) { 48.dp.toPx() }
    val dismissVelocityPx = with(density) { 600.dp.toPx() }
    var rawDragOffsetPx by remember { mutableFloatStateOf(0f) }
    val sheetHeightPx = remember { mutableFloatStateOf(0f) }
    var snapJob by remember { mutableStateOf<Job?>(null) }
    var dismissing by remember { mutableStateOf(false) }

    fun animateOffset(target: Float, onFinished: (() -> Unit)? = null) {
        snapJob?.cancel()
        if (instantMotion) {
            rawDragOffsetPx = target
            onFinished?.invoke()
            return
        }
        val start = rawDragOffsetPx
        snapJob = scope.launch {
            Animatable(start).animateTo(target, tween(durationMillis = 150)) {
                rawDragOffsetPx = value
            }
            onFinished?.invoke()
        }
    }

    fun dismissSheet() {
        if (dismissing) return
        dismissing = true
        val targetOffset = sheetHeightPx.floatValue.takeIf { it > 0f } ?: with(density) { 480.dp.toPx() }
        animateOffset(targetOffset) { latestOnDismiss() }
    }

    fun settleSheetDrag(velocityY: Float, fromHandle: Boolean = false) {
        if (dismissing) return
        val offset = rawDragOffsetPx
        when {
            offset >= dismissThresholdPx || ((fromHandle || offset > 0f) && velocityY >= dismissVelocityPx) -> dismissSheet()
            !expanded && (offset <= -expandThresholdPx || velocityY <= -dismissVelocityPx) -> {
                latestOnExpandedChange(true)
                animateOffset(0f)
            }
            else -> animateOffset(0f)
        }
    }

    fun applyDragDelta(delta: Float): Float {
        if (dismissing) return 0f
        snapJob?.cancel()
        val current = rawDragOffsetPx
        val minOffset = if (expanded) 0f else -expandThresholdPx * 1.5f
        val next = (current + delta).coerceAtLeast(minOffset)
        rawDragOffsetPx = next
        return next - current
    }

    val nestedScrollConnection = remember(expanded, density, instantMotion) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                val current = rawDragOffsetPx
                if (current > 0f && available.y < 0f) {
                    return Offset(0f, applyDragDelta(available.y))
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (available.y > 0f || (!expanded && available.y < 0f)) {
                    return Offset(0f, applyDragDelta(available.y))
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (rawDragOffsetPx > 0f || (!expanded && rawDragOffsetPx < 0f)) {
                    settleSheetDrag(available.y, fromHandle = false)
                    return available
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (rawDragOffsetPx != 0f) {
                    settleSheetDrag(available.y, fromHandle = false)
                }
                return Velocity.Zero
            }
        }
    }

    val baseScrimAlpha = BottomSheetDefaults.ScrimColor.alpha
    val latestDismissSheet by rememberUpdatedState(::dismissSheet)
    DisposableEffect(controller) {
        if (controller == null) return@DisposableEffect onDispose {}
        val action: () -> Unit = { latestDismissSheet() }
        controller.onRequestDismiss = action
        onDispose {
            if (controller.onRequestDismiss === action) {
                controller.onRequestDismiss = null
            }
        }
    }
    val sheetFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { sheetFocusRequester.requestFocus() }
    val scrimFade = remember { Animatable(if (instantMotion) 1f else 0f) }
    LaunchedEffect(instantMotion) {
        if (instantMotion) scrimFade.snapTo(1f)
        else scrimFade.animateTo(1f, tween(durationMillis = 100))
    }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(dismissing) {
                if (!dismissing) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                }
            },
    ) {
        val scrimBaseColor = BottomSheetDefaults.ScrimColor
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    val height = sheetHeightPx.floatValue
                    val dragFade = if (height <= 0f || rawDragOffsetPx <= 0f) 1f
                    else (1f - (rawDragOffsetPx / height).coerceIn(0f, 1f))
                    val effectiveAlpha = baseScrimAlpha * scrimFade.value * dragFade
                    if (effectiveAlpha > 0f) drawRect(scrimBaseColor.copy(alpha = effectiveAlpha))
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var cancelled = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            event.changes.forEach { it.consume() }
                            if (change == null) {
                                cancelled = true
                                break
                            }
                            if (event.changes.count { it.pressed } > 1 ||
                                (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                            ) {
                                cancelled = true
                            }
                            if (!change.pressed) {
                                if (!cancelled &&
                                    change.previousPressed &&
                                    change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis
                                ) {
                                    dismissSheet()
                                }
                                break
                            }
                        }
                    }
                }
                .semantics {
                    contentDescription = dismissContentDescription
                    onClick(label = dismissContentDescription) { dismissSheet(); true }
                },
        )
        Box(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        ) {
            val containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            val contentColor = MaterialTheme.colorScheme.onSurface
            val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            Box(
                modifier = modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .then(if (expanded) Modifier.fillMaxHeight(0.92f) else Modifier.wrapContentHeight())
                    .onSizeChanged { sheetHeightPx.floatValue = it.height.toFloat() }
                    .graphicsLayer { translationY = rawDragOffsetPx.coerceAtLeast(0f) }
                    .clipToBounds()
                    .drawBehind {
                        val radiusPx = 28.dp.toPx()
                        val borderPx = 1.dp.toPx()
                        val cornerRadius = CornerRadius(radiusPx, radiusPx)
                        drawRoundRect(
                            color = containerColor,
                            topLeft = Offset.Zero,
                            size = Size(size.width, size.height + radiusPx),
                            cornerRadius = cornerRadius,
                        )
                        drawRoundRect(
                            color = borderColor,
                            topLeft = Offset(borderPx * 0.5f, borderPx * 0.5f),
                            size = Size((size.width - borderPx).coerceAtLeast(0f), size.height + radiusPx),
                            cornerRadius = cornerRadius,
                            style = Stroke(width = borderPx),
                        )
                    }
                    .nestedScroll(nestedScrollConnection)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .focusRequester(sheetFocusRequester)
                    .focusProperties { onExit = { cancelFocusChange() } }
                    .focusGroup()
                    .focusable()
                    .semantics { isTraversalGroup = true }
                    .onPreviewKeyEvent { event ->
                        if (event.key == Key.Escape && event.type == KeyEventType.KeyUp) {
                            dismissSheet()
                            true
                        } else {
                            false
                        }
                    }
                    .displayGrayscaleLayer(),
            ) {
                CompositionLocalProvider(LocalContentColor provides contentColor) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .then(if (expanded) Modifier.fillMaxHeight() else Modifier.wrapContentHeight())
                            .navigationBarsPadding()
                            .imePadding(),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .draggable(
                                    orientation = Orientation.Vertical,
                                    state = rememberDraggableState { applyDragDelta(it) },
                                    onDragStopped = { velocity -> settleSheetDrag(velocity, fromHandle = true) },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            BottomSheetDefaults.DragHandle()
                        }
                        content()
                    }
                }
            }
        }
    }
}
