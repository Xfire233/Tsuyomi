/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size

import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.components.TsuyomiCoverCardContent
import org.tsuyomi.core.ui.components.TsuyomiIconButton
import org.tsuyomi.core.ui.components.tsuyomiAnimateItem

import org.tsuyomi.core.ui.theme.tsuyomiAnimateFloatAsState

import org.tsuyomi.core.ui.theme.activeAccent
data class LibraryRootNodePlacement(
    val id: String,
    val bookOffset: Int,
)

sealed interface LibraryRootItem {
    val key: String

    data class Book(val entry: LibraryEntry) : LibraryRootItem {
        override val key: String = "book:${entryKey(entry)}"
    }

    data class Collection(
        val collection: LibraryCollection,
        val count: Int?,
    ) : LibraryRootItem {
        override val key: String = libraryCollectionRootId(collection.collectionId)
    }

    data class Mirror(val mirror: LibraryMirrorShortcut) : LibraryRootItem {
        override val key: String = libraryMirrorRootId(mirror.sourceId)
    }
}

fun libraryCollectionRootId(collectionId: String): String = "collection:$collectionId"

fun libraryMirrorRootId(sourceId: String): String = "mirror:${sourceId.length}:$sourceId"

fun buildLibraryRootItems(
    entries: List<LibraryEntry>,
    collections: List<LibraryCollection>,
    collectionCounts: Map<String, Int>,
    mirrors: List<LibraryMirrorShortcut>,
    placements: List<LibraryRootNodePlacement>,
    customOrder: Boolean,
): List<LibraryRootItem> {
    val structuralById = linkedMapOf<String, LibraryRootItem>()
    collections.asSequence()
        .filter { it.parentCollectionId == null }
        .sortedWith(compareBy<LibraryCollection> { it.displayOrder }.thenBy { it.collectionId })
        .forEach { collection ->
            structuralById[libraryCollectionRootId(collection.collectionId)] = LibraryRootItem.Collection(
                collection,
                collectionCounts[collection.collectionId],
            )
        }
    mirrors.asSequence()
        .filter { it.targetId == null }
        .sortedWith(compareBy<LibraryMirrorShortcut> { it.label }.thenBy { it.sourceId })
        .forEach { mirror -> structuralById[libraryMirrorRootId(mirror.sourceId)] = LibraryRootItem.Mirror(mirror) }

    val orderedPlacements = buildList {
        val seen = hashSetOf<String>()
        placements.forEach { placement ->
            if (placement.id in structuralById && seen.add(placement.id)) add(placement)
        }
        structuralById.keys.forEach { id -> if (seen.add(id)) add(LibraryRootNodePlacement(id, 0)) }
    }
    val books = entries.distinctBy { it.book.identity }.map { LibraryRootItem.Book(it) }

    val nodesByOffset = orderedPlacements.groupBy { it.bookOffset.coerceIn(0, books.size) }
    return buildList(books.size + orderedPlacements.size) {
        for (bookOffset in 0..books.size) {
            nodesByOffset[bookOffset].orEmpty().forEach { placement -> structuralById[placement.id]?.let(::add) }
            if (bookOffset < books.size) add(books[bookOffset])
        }
    }
}

@Composable
internal fun LibraryRootNodeGridCard(
    item: LibraryRootItem,
    index: Int,
    selected: Boolean,
    selectionActive: Boolean,
    reorderEnabled: Boolean,
    dragCoordinator: LibraryDragCoordinator,
    onOpenCollection: (LibraryCollection) -> Unit,
    onOpenMirror: (LibraryMirrorShortcut) -> Unit,
    onLongPressCollection: (String) -> Unit,
    onToggleCollectionSelection: (String) -> Unit,
) {
    val model = item.nodeModel() ?: return
    val targeted = dragCoordinator.targetsRootNode(item)
    val scale = if (selectionActive || selected || targeted || dragCoordinator.activePayload != null) {
        tsuyomiAnimateFloatAsState(
            target = if (targeted) 1.025f else 1f,
            instant = LocalDisplayEnvironment.current.instantMotion,
            label = "libraryRootNodeTargetScale",
        )
    } else 1f
    Card(
        modifier = Modifier.fillMaxWidth()
            .testTag("library-root-node-${item.key}")
            .rootNodeTargets(item, index, dragCoordinator)
            .rootNodeGestures(
                item = item,
                selected = selected,
                selectionActive = selectionActive,
                reorderEnabled = reorderEnabled,
                dragCoordinator = dragCoordinator,
                onOpenCollection = onOpenCollection,
                onOpenMirror = onOpenMirror,
                onLongPressCollection = onLongPressCollection,
                onToggleCollectionSelection = onToggleCollectionSelection,
            )
            .graphicsLayer { scaleX = scale; scaleY = scale },
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = if (selected || targeted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        ),
        border = if (selected || targeted) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        TsuyomiCoverCardContent(
            title = model.title,
            supportingText = model.supporting,
            cover = {
                Box(
                    modifier = Modifier.fillMaxSize().background(model.containerColor()),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        model.icon,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = model.contentColor(),
                    )
                }
            },
            metadataModifier = Modifier.testTag("library-root-node-metadata-${item.key}"),
        )
    }
}

@Composable
internal fun LibraryRootNodeListRow(
    item: LibraryRootItem,
    index: Int,
    compact: Boolean,
    selected: Boolean,
    selectionActive: Boolean,
    reorderEnabled: Boolean,
    dragCoordinator: LibraryDragCoordinator,
    onOpenCollection: (LibraryCollection) -> Unit,
    onOpenMirror: (LibraryMirrorShortcut) -> Unit,
    onLongPressCollection: (String) -> Unit,
    onToggleCollectionSelection: (String) -> Unit,
) {
    val model = item.nodeModel() ?: return
    val targeted = dragCoordinator.targetsRootNode(item)
    ListItem(
        headlineContent = { Text(model.title, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(model.supporting, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingContent = { Icon(model.icon, contentDescription = null, modifier = Modifier.size(32.dp)) },
        trailingContent = if (selected) ({
            Icon(
                TsuyomiIcons.Selected,
                contentDescription = "已选择",
                tint = MaterialTheme.colorScheme.activeAccent,
            )
        }) else null,
        modifier = Modifier.fillMaxWidth().heightIn(min = if (compact) 52.dp else 72.dp)
            .testTag("library-root-node-${item.key}")
            .rootNodeTargets(item, index, dragCoordinator)
            .rootNodeGestures(
                item = item,
                selected = selected,
                selectionActive = selectionActive,
                reorderEnabled = reorderEnabled,
                dragCoordinator = dragCoordinator,
                onOpenCollection = onOpenCollection,
                onOpenMirror = onOpenMirror,
                onLongPressCollection = onLongPressCollection,
                onToggleCollectionSelection = onToggleCollectionSelection,
            ),
        colors = ListItemDefaults.colors(
            containerColor = if (selected || targeted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        ),
    )
}

private fun LibraryDragCoordinator.targetsRootNode(item: LibraryRootItem): Boolean =
    activeRailId == null && when (item) {
        is LibraryRootItem.Collection -> collectionTargetId == item.collection.collectionId
        is LibraryRootItem.Mirror -> (destination as? LibraryDropDestination.RemoteMirror)?.sourceId == item.mirror.sourceId
        is LibraryRootItem.Book -> false
    }

@Composable
private fun Modifier.rootNodeTargets(
    item: LibraryRootItem,
    index: Int,
    coordinator: LibraryDragCoordinator,
): Modifier = when (item) {
    is LibraryRootItem.Collection -> libraryShortcutDropTarget(
        coordinator, item.key, index,
        if (item.collection.kind == CollectionKind.MANUAL) LibraryShortcutDropKind.COLLECTION else LibraryShortcutDropKind.ITEM,
        inRail = false, mirror = null,
    )
    is LibraryRootItem.Mirror -> libraryShortcutDropTarget(
        coordinator, item.key, index, LibraryShortcutDropKind.REMOTE_MIRROR, inRail = false, mirror = item.mirror,
    )
    is LibraryRootItem.Book -> this
}

@Composable
private fun Modifier.rootNodeGestures(
    item: LibraryRootItem,
    selected: Boolean,
    selectionActive: Boolean,
    reorderEnabled: Boolean,
    dragCoordinator: LibraryDragCoordinator,
    onOpenCollection: (LibraryCollection) -> Unit,
    onOpenMirror: (LibraryMirrorShortcut) -> Unit,
    onLongPressCollection: (String) -> Unit,
    onToggleCollectionSelection: (String) -> Unit,
): Modifier {
    val onTap = {
        when (item) {
            is LibraryRootItem.Collection -> {
                if (selectionActive && item.collection.kind == CollectionKind.MANUAL) {
                    onToggleCollectionSelection(item.collection.collectionId)
                } else {
                    onOpenCollection(item.collection)
                }
            }
            is LibraryRootItem.Mirror -> onOpenMirror(item.mirror)
            is LibraryRootItem.Book -> Unit
        }
    }
    val onLongPress = {
        if (item is LibraryRootItem.Collection && item.collection.kind == CollectionKind.MANUAL) {
            onLongPressCollection(item.collection.collectionId)
        }
    }
    val nodeDescription = item.nodeModel()?.let { "${it.title}，${it.supporting}" }.orEmpty()
    return semantics {
        this.selected = selected
        role = Role.Button
        contentDescription = nodeDescription
        onClick { onTap(); true }
    }.libraryShortcutGestures(
        subjectKey = item.key,
        coordinator = dragCoordinator,
        payload = { LibraryDragPayload.Shortcut(item.key) },
        selected = selected,
        selectionActive = selectionActive,
        dragEnabled = reorderEnabled,
        canRemove = false,
        reorderSource = true,
        scrollOrientation = Orientation.Vertical,
        onTap = onTap,
        onLongPress = onLongPress,
    )
}

@Composable
internal fun LibraryFilterSummary(
    count: Int,
    onEdit: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier.fillMaxWidth().testTag("library-filter-summary"), color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = TsuyomiSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .clickable(onClick = onEdit)
                    .testTag("library-filter-summary-edit")
                    .padding(vertical = TsuyomiSpacing.Sm),
            ) {
                Text("有更新", style = MaterialTheme.typography.labelLarge)
                Text("$count 本", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TsuyomiIconButton(
                imageVector = TsuyomiIcons.Close,
                contentDescription = "清除筛选",
                onClick = onClear,
                modifier = Modifier.size(48.dp),
            )
        }
    }
}

// The drag source owns the held pointer, so neither destination row can be swiped independently.
@Composable
internal fun LibraryDragTargetRow(
    coordinator: LibraryDragCoordinator,
    spacing: Dp,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: LazyListScope.() -> Unit,
) {
    val row = rememberLazyListState()
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val edge = with(LocalDensity.current) { 32.dp.toPx() }
    val start = if (LocalLayoutDirection.current == LayoutDirection.Ltr) -1 else 1
    val direction by remember(coordinator, edge, start) {
        derivedStateOf {
            val point = coordinator.pointerInWindow
            when {
                point == null || !bounds.contains(point) -> 0
                point.x < bounds.left + edge -> start
                point.x > bounds.right - edge -> -start
                else -> 0
            }
        }
    }
    LaunchedEffect(row, direction) {
        while (if (direction > 0) row.canScrollForward else direction < 0 && row.canScrollBackward) {
            delay(350)
            row.scrollToItem((row.firstVisibleItemIndex + direction).coerceAtLeast(0))
        }
    }
    LazyRow(
        state = row,
        modifier = modifier.onGloballyPositioned { bounds = it.boundsInWindow() },
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(spacing),
        content = content,
    )
}

@Composable
internal fun LibraryDragDestinationRail(
    collections: List<LibraryCollection>,
    mirrors: List<LibraryMirrorShortcut>,
    coordinator: LibraryDragCoordinator,
    modifier: Modifier = Modifier,
) {
    val sourceId = (coordinator.activeBookIds.singleOrNull() as? org.tsuyomi.shared.model.BookIdentity.Remote)?.sourceId
    val eligibleMirrors = mirrors.filter { it.targetId == null && sourceId != null && it.sourceId == sourceId && !it.frozen && it.dropUnavailableReason == null }
    Surface(
        modifier = modifier.fillMaxWidth().libraryShelfDropTarget(coordinator)
            .testTag("library-drag-destination-rail"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
    ) {
        LibraryDragTargetRow(
            coordinator = coordinator,
            spacing = TsuyomiSpacing.Xs,
            contentPadding = PaddingValues(horizontal = TsuyomiSpacing.Sm, vertical = TsuyomiSpacing.Xs),
        ) {
            item(key = "create-collection") {
                DestinationChip(
                    label = "新建收藏夹",
                    icon = TsuyomiIcons.CreateFolder,
                    targeted = coordinator.activeRailId == "create-collection",
                    modifier = Modifier.libraryShortcutDropTarget(
                        coordinator,
                        "create-collection",
                        0,
                        LibraryShortcutDropKind.CREATE_COLLECTION,
                        true,
                        null,
                    ),
                )
            }
            collections.filter { it.kind == CollectionKind.MANUAL && it.parentCollectionId == null }.forEachIndexed { index, collection ->
                val id = libraryCollectionRootId(collection.collectionId)
                item(key = id) {
                    DestinationChip(
                        label = collection.title,
                        icon = TsuyomiIcons.Folder,
                        targeted = coordinator.activeRailId == id,
                        modifier = Modifier.libraryShortcutDropTarget(
                            coordinator,
                            id,
                            index + 1,
                            LibraryShortcutDropKind.COLLECTION,
                            true,
                            null,
                        ),
                    )
                }
            }
            eligibleMirrors.forEachIndexed { index, mirror ->
                val id = libraryMirrorRootId(mirror.sourceId)
                item(key = id) {
                    DestinationChip(
                        label = mirror.label,
                        icon = TsuyomiIcons.Mirror,
                        targeted = coordinator.activeRailId == id,
                        modifier = Modifier.libraryShortcutDropTarget(
                            coordinator,
                            id,
                            collections.size + index + 1,
                            LibraryShortcutDropKind.REMOTE_MIRROR,
                            true,
                            mirror,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun DestinationChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    targeted: Boolean,
    modifier: Modifier,
) {
    Surface(
        modifier = modifier.heightIn(min = 48.dp).semantics(mergeDescendants = true) {
            stateDescription = if (targeted) "当前拖放目标" else "拖放目标"
        },
        shape = MaterialTheme.shapes.large,
        color = if (targeted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
        border = if (targeted) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm),
            horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private data class RootNodeModel(
    val title: String,
    val supporting: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val mirror: Boolean,
)

@Composable
private fun LibraryRootItem.nodeModel(): RootNodeModel? = when (this) {
    is LibraryRootItem.Collection -> RootNodeModel(
        title = collection.title,
        supporting = when (collection.kind) {
            CollectionKind.MANUAL -> "收藏夹"
            CollectionKind.SMART -> "智能收藏夹"
            CollectionKind.SUBSCRIPTION -> "订阅收藏夹"
        } + if (count == null) " · 数量未确认" else " · $count 本",
        icon = when (collection.kind) {
            CollectionKind.MANUAL -> TsuyomiIcons.Folder
            CollectionKind.SMART -> TsuyomiIcons.SmartCollection
            CollectionKind.SUBSCRIPTION -> TsuyomiIcons.Compass
        },
        mirror = false,
    )
    is LibraryRootItem.Mirror -> RootNodeModel(
        title = mirror.label,
        supporting = when {
            mirror.frozen -> "网站收藏 · 来源不可用"
            mirror.count == null -> "网站收藏 · 状态未确认"
            else -> "网站收藏 · ${mirror.count} 本"
        },
        icon = mirror.icon ?: TsuyomiIcons.Mirror,
        mirror = true,
    )
    is LibraryRootItem.Book -> null
}

@Composable
private fun RootNodeModel.containerColor(): Color = if (mirror) {
    MaterialTheme.colorScheme.tertiaryContainer
} else {
    MaterialTheme.colorScheme.secondaryContainer
}

@Composable
private fun RootNodeModel.contentColor(): Color = if (mirror) {
    MaterialTheme.colorScheme.onTertiaryContainer
} else {
    MaterialTheme.colorScheme.onSecondaryContainer
}

@Composable
internal fun Modifier.optionalAnimateItem(scope: LazyItemScope): Modifier =
    this.tsuyomiAnimateItem(scope)

@Composable
internal fun Modifier.optionalAnimateItem(scope: LazyGridItemScope): Modifier =
    this.tsuyomiAnimateItem(scope)
