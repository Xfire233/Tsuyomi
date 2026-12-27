/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.library

import androidx.compose.foundation.Indication
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.combinedClickable
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import androidx.compose.foundation.indication
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.tsuyomi.shared.model.BookIdentity

enum class LibrarySelectionKind {
    BOOK,
    COLLECTION,
}

enum class LibrarySelectionDialog {
    CREATE_COLLECTION,
    ADD_TO_COLLECTION,
    CONFIRM_REMOVE,
}

sealed interface LibraryDragPayload {
    data class Books(
        val identities: Set<BookIdentity>,
        val fromShortcut: Boolean = false,
    ) : LibraryDragPayload

    data class Shortcut(val id: String) : LibraryDragPayload
}

sealed interface LibraryDropDestination {
    data class Root(val index: Int) : LibraryDropDestination
    data class Collection(val id: String) : LibraryDropDestination
    data object CreateCollection : LibraryDropDestination
    data class Book(
        val identity: BookIdentity,
        val shortcutId: String? = null,
    ) : LibraryDropDestination
    data class Library(val index: Int) : LibraryDropDestination
    data object Remove : LibraryDropDestination
    data class RemoteMirror(
        val sourceId: String,
        val targetId: String?,
        val targetName: String,
    ) : LibraryDropDestination
    data object LocalCopy : LibraryDropDestination
    data object RemoteRemove : LibraryDropDestination
}

internal enum class LibraryShortcutDropKind {
    ITEM, COLLECTION, CREATE_COLLECTION, REMOTE_MIRROR, REMOTE_FOLDER, LOCAL_COPY, REMOTE_REMOVE,
}

private data class LibraryShortcutTarget(
    val id: String,
    val index: Int,
    val kind: LibraryShortcutDropKind,
    val bounds: Rect,
    val fullBounds: Rect,
    val mirror: LibraryMirrorShortcut?,
)

private data class LibraryBookTarget(val identity: BookIdentity, val index: Int, val bounds: Rect, val fullBounds: Rect)

private fun LayoutCoordinates.fullBoundsInWindow() = Rect(
    localToWindow(Offset.Zero), localToWindow(Offset(size.width.toFloat(), size.height.toFloat())),
)

@Stable
internal class LibraryDragCoordinator(
    val acceptsBookDrops: Boolean = true,
    private val reorderNodes: Boolean = true,
) {
    var activeRailId by mutableStateOf<String?>(null)
        private set
    var activePayload by mutableStateOf<LibraryDragPayload?>(null)
        private set
    var activeSubjectKey by mutableStateOf<String?>(null)
        private set
    val activeBookIds get() = (activePayload as? LibraryDragPayload.Books)?.identities.orEmpty()
    var pointerInWindow by mutableStateOf<Offset?>(null)
        private set
    var hostOrigin by mutableStateOf(Offset.Zero)
        private set
    var destination by mutableStateOf<LibraryDropDestination?>(null)
        private set
    val isOverDelete get() = destination == LibraryDropDestination.Remove
    val bookTargetIdentity get() = (destination as? LibraryDropDestination.Book)?.identity
    val collectionTargetId get() = (destination as? LibraryDropDestination.Collection)?.id
    val libraryInsertionIndex get() = (destination as? LibraryDropDestination.Library)?.index ?: -1
    var onDrop: (LibraryDragPayload, LibraryDropDestination) -> Unit = { _, _ -> }
    var onDropRejected: ((String) -> Unit)? = null

    private var rejection: String? = null
    private var activeCanRemove = false
    private var activeLibraryReorderSource = false
    private var railBounds: Rect? = null
    private var libraryBounds: Rect? = null
    private var deleteBounds: Rect? = null
    // A rail chip and the root card for the same folder can both be mounted.
    private val rail = mutableMapOf<String, LibraryShortcutTarget>()
    private val nodes = mutableMapOf<String, LibraryShortcutTarget>()
    private val books = mutableMapOf<BookIdentity, LibraryBookTarget>()

    fun registerHost(origin: Offset) { hostOrigin = origin }

    fun registerRail(bounds: Rect?) {
        railBounds = bounds
        updateTarget()
    }

    fun registerShortcut(
        id: String, index: Int, kind: LibraryShortcutDropKind, inRail: Boolean, bounds: Rect, mirror: LibraryMirrorShortcut?,
        fullBounds: Rect = bounds,
    ) {
        val targets = if (inRail) rail else nodes
        targets[id] = LibraryShortcutTarget(id, index, kind, bounds, fullBounds, mirror)
        updateTarget()
    }

    fun updateShortcut(id: String, index: Int, kind: LibraryShortcutDropKind, inRail: Boolean, mirror: LibraryMirrorShortcut?) {
        val target = (if (inRail) rail else nodes)[id] ?: return
        if (target.index != index || target.kind != kind || target.mirror != mirror) {
            registerShortcut(id, index, kind, inRail, target.bounds, mirror, target.fullBounds)
        }
    }

    fun unregisterShortcut(id: String, inRail: Boolean) {
        (if (inRail) rail else nodes).remove(id)
        updateTarget()
    }

    fun registerBook(identity: BookIdentity, index: Int, bounds: Rect, fullBounds: Rect = bounds) {
        if (!acceptsBookDrops) return
        books[identity] = LibraryBookTarget(identity, index, bounds, fullBounds)
        updateTarget()
    }

    fun unregisterBook(identity: BookIdentity) {
        books.remove(identity)
        updateTarget()
    }

    fun registerLibrary(bounds: Rect, reorderEnabled: Boolean) {
        libraryBounds = bounds.takeIf { reorderEnabled }
        updateTarget()
    }

    fun registerDeleteTarget(bounds: Rect?) {
        deleteBounds = bounds
        updateTarget()
    }

    fun start(subjectKey: String, positionInWindow: Offset, payload: LibraryDragPayload, canRemove: Boolean, libraryReorderSource: Boolean) {
        if (activePayload != null) return
        activeSubjectKey = subjectKey
        activePayload = payload
        activeCanRemove = canRemove
        activeLibraryReorderSource = libraryReorderSource
        moveTo(positionInWindow)
    }

    fun moveTo(positionInWindow: Offset) {
        pointerInWindow = positionInWindow
        updateTarget()
    }

    fun finish() {
        val payload = activePayload ?: return
        val target = destination
        val reason = rejection
        cancel()
        if (target != null) onDrop(payload, target) else if (reason != null) onDropRejected?.invoke(reason)
    }

    fun cancel() {
        activePayload = null
        activeSubjectKey = null
        pointerInWindow = null
        destination = null
        activeRailId = null
        rejection = null
    }

    private fun updateTarget() {
        val point = pointerInWindow ?: return
        rejection = null
        activeRailId = null
        destination = hitTest(point)
    }

    private fun hitTest(point: Offset): LibraryDropDestination? {
        val ids = activeBookIds
        if (activeCanRemove && deleteBounds?.contains(point) == true) return LibraryDropDestination.Remove
        if (railBounds?.contains(point) == true) {
            val hit = rail.values.firstOrNull { it.bounds.contains(point) } ?: return null
            return hit.destination()?.also { activeRailId = hit.id }
        }
        if (ids.isNotEmpty()) {
            val node = nodes.values.firstOrNull { it.bounds.contains(point) }
            if (node != null && (node.mirror != null || node.fullBounds.collectionDropBounds().contains(point))) {
                return node.destination()
            }
            books.values.firstOrNull {
                it.identity !in ids && it.bounds.contains(point) && it.fullBounds.collectionDropBounds().contains(point)
            }?.let {
                return LibraryDropDestination.Book(it.identity)
            }
        }
        if (!activeLibraryReorderSource || libraryBounds?.contains(point) != true) return null
        var distance = Float.POSITIVE_INFINITY
        var insertion = 0
        fun consider(index: Int, visible: Rect, bounds: Rect) {
            if (visible.isEmpty) return
            val delta = point - bounds.center
            val d = if (visible.contains(point)) 0f else delta.getDistanceSquared()
            if (d >= distance) return
            distance = d
            val before = if (bounds.width > bounds.height * 1.5f) delta.y < 0 else delta.x < 0
            insertion = if (before) index else index + 1
        }
        for (book in books.values) if (book.identity !in ids) consider(book.index, book.bounds, book.fullBounds)
        if (reorderNodes) for (node in nodes.values) if (node.id != activeSubjectKey) consider(node.index, node.bounds, node.fullBounds)
        return LibraryDropDestination.Library(insertion)
    }

    private fun LibraryShortcutTarget.destination(): LibraryDropDestination? = when (kind) {
        LibraryShortcutDropKind.ITEM -> null
        LibraryShortcutDropKind.COLLECTION -> LibraryDropDestination.Collection(id.removePrefix("collection:"))
        LibraryShortcutDropKind.CREATE_COLLECTION -> LibraryDropDestination.CreateCollection
        LibraryShortcutDropKind.LOCAL_COPY -> LibraryDropDestination.LocalCopy
        LibraryShortcutDropKind.REMOTE_REMOVE -> LibraryDropDestination.RemoteRemove.takeIf { activeBookIds.size == 1 }
        LibraryShortcutDropKind.REMOTE_MIRROR, LibraryShortcutDropKind.REMOTE_FOLDER -> mirror?.let {
            rejection = when {
                it.dropUnavailableReason != null -> it.dropUnavailableReason
                it.frozen -> "网站收藏当前不可用"
                activeBookIds.size != 1 -> "网站收藏一次只能接收一本同来源书籍"
                (activeBookIds.single() as? BookIdentity.Remote)?.sourceId != it.sourceId -> "书籍与网站收藏的来源不一致"
                else -> null
            }
            if (rejection == null) LibraryDropDestination.RemoteMirror(it.sourceId, it.targetId, it.label) else null
        }
    }
}

@Composable
internal fun Modifier.libraryBookGestures(
    identity: BookIdentity,
    coordinator: LibraryDragCoordinator,
    selected: Boolean,
    selectionActive: Boolean,
    selectedBookIds: Set<BookIdentity>,
    dragEnabled: Boolean,
    longPressEnabled: Boolean,
    canRemove: Boolean,
    reorderSource: Boolean,
    scrollOrientation: Orientation,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
): Modifier {
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
        return semantics { this.selected = selected }
            .combinedClickable(
                onClick = onTap,
                onLongClickLabel = if (longPressEnabled) "选择此书" else null,
                onLongClick = if (longPressEnabled) onLongPress else null,
            )
    }
    val subjectKey = identity.stableKey()
    val currentSelectionActive by rememberUpdatedState(selectionActive)
    val currentSelected by rememberUpdatedState(selected)
    val currentSelectedBookIds by rememberUpdatedState(selectedBookIds)
    if (selected) DisposableEffect(coordinator, subjectKey, selectedBookIds) {
        onDispose { if (coordinator.activeSubjectKey == subjectKey) coordinator.cancel() }
    }
    return semantics {
        this.selected = selected
        onClick {
            onTap()
            true
        }
        if (longPressEnabled) {
            onLongClick(label = "选择此书") {
                onLongPress()
                true
            }
        }
    }
        .graphicsLayer {
            alpha = if (coordinator.activeSubjectKey == subjectKey || identity in coordinator.activeBookIds) 0.34f else 1f
        }
        .libraryPointerDragGestures(
            subjectKey = subjectKey,
            coordinator = coordinator,
            dragEnabled = dragEnabled,
            longPressEnabled = longPressEnabled,
            canRemove = canRemove,
            reorderSource = reorderSource,

            payload = {
                if (currentSelectionActive && !currentSelected) null
                else LibraryDragPayload.Books(if (currentSelected) currentSelectedBookIds else setOf(identity))
            },
            scrollOrientation = scrollOrientation,
            onTap = onTap,
            onLongPress = onLongPress,
        )
}

@Composable
internal fun Modifier.libraryShortcutGestures(
    subjectKey: String,
    coordinator: LibraryDragCoordinator,
    payload: () -> LibraryDragPayload,
    selected: Boolean,
    selectionActive: Boolean,
    dragEnabled: Boolean,
    canRemove: Boolean,
    reorderSource: Boolean = false,
    scrollOrientation: Orientation,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
): Modifier {
    return graphicsLayer {
        alpha = if (coordinator.activeSubjectKey == subjectKey) 0.34f else 1f
    }.libraryPointerDragGestures(
        subjectKey = subjectKey,
        coordinator = coordinator,
        dragEnabled = dragEnabled,
        longPressEnabled = true,
        canRemove = canRemove,
        reorderSource = reorderSource,

        payload = { if (selectionActive && !selected) null else payload() },
        scrollOrientation = scrollOrientation,
        onTap = onTap,
        onLongPress = onLongPress,
    )
}

@Composable
private fun Modifier.libraryPointerDragGestures(
    subjectKey: String,
    coordinator: LibraryDragCoordinator,
    dragEnabled: Boolean,
    longPressEnabled: Boolean,
    canRemove: Boolean,
    reorderSource: Boolean,

    payload: () -> LibraryDragPayload?,
    scrollOrientation: Orientation,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
): Modifier {
    val interactionSource = remember(subjectKey, coordinator) { MutableInteractionSource() }
    val indication: Indication = LocalIndication.current
    val haptic = LocalHapticFeedback.current
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val currentPayload by rememberUpdatedState(payload)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    return onGloballyPositioned { coordinates = it }
        .pointerInput(subjectKey, coordinator, dragEnabled, longPressEnabled, interactionSource, scrollOrientation, canRemove, reorderSource) {
            coroutineScope {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    if (coordinator.activePayload != null) return@awaitEachGesture
                    // Capture eligibility before long press can add this subject to the selection.
                    var armed: LibraryDragPayload? = null
                    // Positions belong to the event's local frame. The visible (clipped) rect is never an origin.
                    val start = coordinates?.takeIf { it.isAttached }?.localToWindow(down.position) ?: return@awaitEachGesture
                    val press = PressInteraction.Press(down.position)
                    interactionSource.tryEmit(press)
                    var current = down
                    var preHoldDistance = 0f
                    var started = false
                    var longPressActivated = false
                    var scrollGestureWon = false
                    var interactionFinished = false



                    val longPressJob = launch {
                        if (!longPressEnabled) return@launch
                        delay(viewConfiguration.longPressTimeoutMillis)
                        if (scrollGestureWon || coordinator.activePayload != null) return@launch
                        if (dragEnabled) armed = currentPayload()
                        longPressActivated = true
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (!interactionFinished) {
                            interactionSource.tryEmit(PressInteraction.Release(press))
                            interactionFinished = true
                        }
                        currentOnLongPress()
                    }
                    try {
                        while (current.pressed && !scrollGestureWon) {
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes
                                .firstOrNull { it.id == down.id }
                                ?: return@awaitEachGesture
                            if (change.isConsumed) return@awaitEachGesture
                            current = change
                            val point = coordinates?.takeIf { it.isAttached }?.localToWindow(change.position)
                                ?: return@awaitEachGesture
                            preHoldDistance = (point - start).getDistance()
                            when {
                                started -> {
                                    if (coordinator.activeSubjectKey != subjectKey) return@awaitEachGesture
                                    coordinator.moveTo(point)
                                    change.consume()
                                }
                                longPressActivated && dragEnabled && change.pressed && preHoldDistance > viewConfiguration.touchSlop -> {
                                    val drag = armed ?: return@awaitEachGesture
                                    if (coordinator.activePayload != null || drag != currentPayload()) return@awaitEachGesture
                                    coordinator.start(subjectKey, point, drag, canRemove, reorderSource)
                                    started = true
                                    change.consume()
                                }
                                // A non-held cross-axis movement belongs to a parent Pager, not
                                // to book selection or reordering. Once long press has won,
                                // movement still starts the owned drag in either direction.
                                !longPressActivated && preHoldDistance > viewConfiguration.touchSlop -> {
                                    scrollGestureWon = true
                                    longPressJob.cancel()
                                    if (!interactionFinished) {
                                        interactionSource.tryEmit(PressInteraction.Cancel(press))
                                        interactionFinished = true
                                    }
                                }
                            }
                        }
                        if (!scrollGestureWon) {
                            when {
                                started -> coordinator.finish()
                                !longPressActivated -> {
                                    longPressJob.cancel()
                                    if (!interactionFinished) {
                                        if (preHoldDistance <= viewConfiguration.touchSlop) {
                                            interactionSource.tryEmit(PressInteraction.Release(press))
                                        } else {
                                            interactionSource.tryEmit(PressInteraction.Cancel(press))
                                        }
                                        interactionFinished = true
                                    }
                                    if (preHoldDistance <= viewConfiguration.touchSlop) currentOnTap()
                                }
                            }
                        }
                    } finally {
                        longPressJob.cancel()
                        if (!interactionFinished) interactionSource.tryEmit(PressInteraction.Cancel(press))
                        if (started && coordinator.activeSubjectKey == subjectKey) coordinator.cancel()
                    }
                }
            }
        }
        .indication(interactionSource, indication)
}

internal fun Modifier.libraryShelfDropTarget(coordinator: LibraryDragCoordinator): Modifier = composed {
    DisposableEffect(coordinator) { onDispose { coordinator.registerRail(null) } }
    onGloballyPositioned { coordinator.registerRail(it.boundsInWindow()) }
}

internal fun Modifier.libraryDragOverlayHost(coordinator: LibraryDragCoordinator): Modifier = composed {
    onGloballyPositioned { coordinator.registerHost(it.localToWindow(Offset.Zero)) }
}

internal fun Modifier.libraryShortcutDropTarget(
    coordinator: LibraryDragCoordinator,
    id: String,
    index: Int,
    kind: LibraryShortcutDropKind,
    inRail: Boolean,
    mirror: LibraryMirrorShortcut?,
): Modifier = composed {
    DisposableEffect(coordinator, id, inRail) {
        onDispose { coordinator.unregisterShortcut(id, inRail) }
    }
    SideEffect { coordinator.updateShortcut(id, index, kind, inRail, mirror) }
    onGloballyPositioned {
        coordinator.registerShortcut(id, index, kind, inRail, it.boundsInWindow(), mirror, it.fullBoundsInWindow())
    }
}

internal fun Modifier.libraryBookDropTarget(
    coordinator: LibraryDragCoordinator,
    identity: BookIdentity,
    index: Int,
): Modifier = composed {
    DisposableEffect(coordinator, identity) {
        onDispose { coordinator.unregisterBook(identity) }
    }
    if (!coordinator.acceptsBookDrops) this else onGloballyPositioned {
        coordinator.registerBook(identity, index, it.boundsInWindow(), it.fullBoundsInWindow())
    }
}



internal fun Modifier.libraryContentDropTarget(
    coordinator: LibraryDragCoordinator,
    reorderEnabled: Boolean,
): Modifier = composed {
    DisposableEffect(coordinator) {
        onDispose { coordinator.registerLibrary(Rect.Zero, false) }
    }
    onGloballyPositioned { coordinator.registerLibrary(it.boundsInWindow(), reorderEnabled) }
}

internal fun Modifier.libraryDeleteDropTarget(coordinator: LibraryDragCoordinator): Modifier = composed {
    DisposableEffect(coordinator) {
        onDispose { coordinator.registerDeleteTarget(null) }
    }
    onGloballyPositioned { coordinator.registerDeleteTarget(it.boundsInWindow()) }
}

private fun BookIdentity.stableKey(): String = storageKey

private fun Rect.collectionDropBounds(): Rect {
    val horizontalInset = if (width > height * 1.5f) 0.20f else 0.28f
    val verticalInset = if (width > height * 1.5f) 0.28f else 0.26f
    return Rect(
        left = left + width * horizontalInset,
        top = top + height * verticalInset,
        right = right - width * horizontalInset,
        bottom = bottom - height * verticalInset,
    )
}

