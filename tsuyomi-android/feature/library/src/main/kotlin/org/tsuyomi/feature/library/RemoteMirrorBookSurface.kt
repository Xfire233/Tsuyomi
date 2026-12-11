/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import java.time.Instant
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.tsuyomiAnimateColorAsState
import org.tsuyomi.core.ui.theme.tsuyomiAnimateFloatAsState
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

/**
 * Website-mirror adapter over the canonical Library grid/list/compact renderer and drag grammar.
 * Remote mutations remain delegated to the route owner; this surface only emits exact typed intents.
 */
@Composable
fun RemoteMirrorBookSurface(
    sourceId: String,
    sourceName: String,
    books: List<SourceBookSummary>,
    targets: List<RemoteTarget>,
    selectedTargetId: String?,
    groupingEnabled: Boolean,
    selectedBookIds: Set<BookIdentity>,
    unresolvedBookOperations: Map<String, String>,
    layout: LibraryLayout,
    onOpenTarget: (RemoteTarget) -> Unit,
    onOpenBook: (SourceBookSummary) -> Unit,
    onLongPressBook: (SourceBookSummary) -> Unit,
    onToggleBookSelection: (SourceBookSummary) -> Unit,
    onCopyToLocal: ((SourceBookSummary) -> Unit)?,
    onMoveToTarget: (SourceBookSummary, RemoteTarget) -> Unit,
    onRemoveFromWebsite: (SourceBookSummary) -> Unit,
    coverState: @Composable (SourceBookSummary) -> CoverUiState,
    onCoverVisibility: (SourceBookSummary, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    websiteRemovalAvailable: Boolean = true,
    metadataChangedBooks: Set<BookIdentity> = emptySet(),
) {
    val eink = LocalDisplayEnvironment.current.effectiveProfile == org.tsuyomi.core.display.DisplayProfile.EINK
    val summariesByIdentity = remember(books) { books.associateBy { it.identity } }
    val entries = remember(books, unresolvedBookOperations, metadataChangedBooks) {
        books.map { summary ->
            LibraryEntry(
                book = LibraryBook(
                    identity = summary.identity,
                    title = summary.title,
                    addedAt = Instant.EPOCH,
                    metadataUpdatedAt = Instant.EPOCH,
                    author = summary.author,
                    coverUrl = summary.coverUrl,
                    coverPurpose = summary.coverPurpose,
                    canonicalUrl = summary.canonicalUrl,
                ),
                libraryAddedAt = Instant.EPOCH,
                rating = null,
                localTags = emptySet(),
                sourceAvailable = true,
                reconciliation = if (summary.identity.remoteBookId in unresolvedBookOperations) {
                    RemoteReconciliationState.UNRESOLVED
                } else {
                    null
                },
                reconciliationOperation = unresolvedBookOperations[summary.identity.remoteBookId],
                sourceMetadataChanged = summary.identity in metadataChangedBooks,
            )
        }
    }
    val coordinator = remember { LibraryDragCoordinator() }
    coordinator.onLongPress = { identity -> summariesByIdentity[identity]?.let(onLongPressBook) }
    coordinator.onDrop = { payload, destination ->
        val dragged = (payload as? LibraryDragPayload.Books)
            ?.identities
            ?.singleOrNull()
            ?.let(summariesByIdentity::get)
        if (dragged != null) {
            when (destination) {
                is LibraryDropDestination.RemoteMirror -> targets
                    .firstOrNull { it.targetId == destination.targetId }
                    ?.let { onMoveToTarget(dragged, it) }
                LibraryDropDestination.LocalCopy -> onCopyToLocal?.invoke(dragged)
                LibraryDropDestination.RemoteRemove,
                LibraryDropDestination.Remove,
                -> if (websiteRemovalAvailable) onRemoveFromWebsite(dragged)
                LibraryDropDestination.CreateCollection,
                is LibraryDropDestination.Book,
                is LibraryDropDestination.Collection,
                is LibraryDropDestination.Library,
                is LibraryDropDestination.Root,
                -> Unit
            }
        }
    }
    val pageTargets = remember(targets, groupingEnabled, selectedTargetId) {
        if (!groupingEnabled) emptyList()
        else if (selectedTargetId == null) targets
        else targets.filterNot { it.targetId == selectedTargetId }
    }
    val viewportScopeKey = "remote:$sourceId:${selectedTargetId ?: "root"}"
    val state = LibraryUiState(
        entries = entries,
        loading = false,
        layout = layout,
        selectionKind = LibrarySelectionKind.BOOK.takeIf { selectedBookIds.isNotEmpty() },
        selectedBookIds = selectedBookIds,
    )
    val stateHolder = rememberSaveableStateHolder()
    val standardFirstVisibleIndex = rememberSaveable(viewportScopeKey, layout) { androidx.compose.runtime.mutableIntStateOf(0) }
    val standardFirstVisibleOffset = rememberSaveable(viewportScopeKey, layout) { androidx.compose.runtime.mutableIntStateOf(0) }
    val standardState = state.copy(
        firstVisibleIndex = standardFirstVisibleIndex.intValue,
        firstVisibleOffset = standardFirstVisibleOffset.intValue,
    )
    val surfaceState = if (eink) {
        standardState.copy(firstVisibleIndex = (standardFirstVisibleIndex.intValue - 1).coerceAtLeast(0))
    } else {
        standardState
    }
    Box(modifier.fillMaxSize().libraryDragOverlayHost(coordinator)) {
        stateHolder.SaveableStateProvider("$viewportScopeKey:$layout:${if (eink) "EINK" else "STANDARD"}") {
            LibraryBookSurface(
                entries = entries,
                state = surfaceState,
                onOpenBook = { entry -> summariesByIdentity[entry.book.identity]?.let(onOpenBook) },
                onLongPressBook = { identity -> summariesByIdentity[identity]?.let(onLongPressBook) },
                onToggleBookSelection = { identity -> summariesByIdentity[identity]?.let(onToggleBookSelection) },
                dragCoordinator = coordinator,
                dragEnabled = !eink,
                canRemove = false,
                reorderEnabled = false,
                coverState = { entry ->
                    val summary = summariesByIdentity[entry.book.identity]
                    if (summary != null) coverState(summary)
                    else CoverUiState.Fallback(FallbackSpec(entry.book.title, (entry.book.identity as? BookIdentity.Remote)?.sourceId))
                },
                leadingItemCount = if (eink) pageTargets.size else 0,
                leadingItemKey = { index ->
                    val target = pageTargets[index]
                    "remote-target:${sourceId.length}:$sourceId:${target.targetId}"
                },
                leadingItemContent = { index ->
                    RemoteMirrorTargetPageItem(pageTargets[index], onOpenTarget)
                },
                onCoverVisibility = { entry, visible ->
                    summariesByIdentity[entry.book.identity]?.let { onCoverVisibility(it, visible) }
                },
                header = {
                    RemoteMirrorDestinationHeader(
                        sourceId = sourceId,
                        sourceName = sourceName,
                        targets = targets,
                        selectedTargetId = selectedTargetId,
                        groupingEnabled = groupingEnabled,
                        coordinator = coordinator,
                        onOpenTarget = onOpenTarget,
                        websiteRemovalAvailable = websiteRemovalAvailable,
                        copyAvailable = onCopyToLocal != null,
                    )
                },
                viewportScopeKey = viewportScopeKey,
                onViewportChanged = { viewport ->
                    if (!eink) {
                        standardFirstVisibleIndex.intValue = viewport.firstVisibleIndex
                        standardFirstVisibleOffset.intValue = viewport.firstVisibleOffset
                    }
                },
                onViewportSettled = { index, offset ->
                    if (!eink) {
                        standardFirstVisibleIndex.intValue = index
                        standardFirstVisibleOffset.intValue = offset
                    }
                },
                empty = { Text("网站书架暂无书籍", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (!eink) {
            LibraryDragVisualOverlay(
                coordinator = coordinator,
                entries = entries,
                layout = layout,
                showRemoveTarget = false,
                coverState = { entry ->
                    val summary = summariesByIdentity[entry.book.identity]
                    if (summary != null) coverState(summary)
                    else CoverUiState.Fallback(FallbackSpec(entry.book.title, (entry.book.identity as? BookIdentity.Remote)?.sourceId))
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun RemoteMirrorTargetPageItem(
    target: RemoteTarget,
    onOpenTarget: (RemoteTarget) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("remote-library-folder-${target.targetId}"),
        onClick = { onOpenTarget(target) },
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(TsuyomiIcons.Folder, contentDescription = null)
            Text(target.displayName, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Icon(TsuyomiIcons.Next, contentDescription = "打开${target.displayName}")
        }
    }
}
@Composable
private fun RemoteMirrorDestinationHeader(
    sourceName: String,
    targets: List<RemoteTarget>,
    sourceId: String,
    selectedTargetId: String?,
    groupingEnabled: Boolean,
    coordinator: LibraryDragCoordinator,
    onOpenTarget: (RemoteTarget) -> Unit,
    websiteRemovalAvailable: Boolean,
    copyAvailable: Boolean,
) {
    val draggingBooks = coordinator.activeBookIds.isNotEmpty()
    if (!groupingEnabled && (!draggingBooks || !copyAvailable && !websiteRemovalAvailable)) return
    Column(
        Modifier.fillMaxWidth().libraryShelfDropTarget(coordinator).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (websiteRemovalAvailable && coordinator.activeBookIds.size > 1) {
            Text(
                "网站操作仅支持单本",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (draggingBooks && (copyAvailable || websiteRemovalAvailable)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (copyAvailable) RemoteDropAction(
                    label = "复制到本地书架",
                    supporting = "网站收藏保持不变",
                    icon = TsuyomiIcons.Copy,
                    kind = LibraryShortcutDropKind.LOCAL_COPY,
                    id = "remote-local-copy",
                    index = 0,
                    coordinator = coordinator,
                    modifier = Modifier.weight(1f),
                )
                if (websiteRemovalAvailable) RemoteDropAction(
                    label = stringResource(R.string.remote_library_unfavorite_site, sourceName.ifBlank { sourceId }),
                    supporting = "本地书籍与数据保留",
                    icon = TsuyomiIcons.Delete,
                    kind = LibraryShortcutDropKind.REMOTE_REMOVE,
                    id = "remote-remove",
                    index = 1,
                    coordinator = coordinator,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        val visibleTargets = if (!groupingEnabled || selectedTargetId != null && !draggingBooks) {
            emptyList()
        } else if (selectedTargetId == null) {
            targets
        } else {
            targets.filterNot { it.targetId == selectedTargetId }
        }
        if (visibleTargets.isNotEmpty()) {
            Text(
                if (selectedTargetId == null) "$sourceName 分类" else "移至其他网站分类",
                style = MaterialTheme.typography.titleSmall,
            )
            visibleTargets.forEachIndexed { index, target ->
                val mirror = LibraryMirrorShortcut(
                    sourceId = sourceId,
                    targetId = target.targetId,
                    label = target.displayName,
                    count = 0,
                    frozen = false,
                )
                Surface(
                    modifier = Modifier.fillMaxWidth()
                        .libraryShortcutDropTarget(
                            coordinator = coordinator,
                            id = "remote-folder:${target.targetId}",
                            index = index + 2,
                            kind = LibraryShortcutDropKind.REMOTE_FOLDER,
                            bookIdentity = null,
                            mirror = mirror,
                        )
                        .testTag("remote-library-folder-${target.targetId}"),
                    onClick = { onOpenTarget(target) },
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(TsuyomiIcons.Folder, contentDescription = null)
                        Text(target.displayName, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Icon(TsuyomiIcons.Next, contentDescription = "打开${target.displayName}")
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteDropAction(
    label: String,
    supporting: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    kind: LibraryShortcutDropKind,
    id: String,
    index: Int,
    coordinator: LibraryDragCoordinator,
    modifier: Modifier,
) {
    val targetActive = when (kind) {
        LibraryShortcutDropKind.LOCAL_COPY -> coordinator.externalDestination == LibraryDropDestination.LocalCopy
        LibraryShortcutDropKind.REMOTE_REMOVE -> coordinator.externalDestination == LibraryDropDestination.RemoteRemove
        else -> false
    }
    val destructive = kind == LibraryShortcutDropKind.REMOTE_REMOVE
    val instant = LocalDisplayEnvironment.current.instantMotion
    val scale = tsuyomiAnimateFloatAsState(
        target = if (targetActive) 1.025f else 1f,
        instant = instant,
        label = "remoteDropTargetScale",
    )
    val container = tsuyomiAnimateColorAsState(
        target = when {
            destructive -> MaterialTheme.colorScheme.errorContainer
            targetActive -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        instant = instant,
        label = "remoteDropTargetContainer",
    )
    val content = if (destructive) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
    val outline = when {
        destructive -> MaterialTheme.colorScheme.error
        targetActive -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    Surface(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .libraryShortcutDropTarget(coordinator, id, index, kind, null, null)
            .testTag(id)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "$label，$supporting"
                stateDescription = if (targetActive) "当前拖放目标" else "拖放目标"
            },
        shape = MaterialTheme.shapes.medium,
        color = container,
        contentColor = content,
        border = BorderStroke(if (targetActive) 2.dp else 1.dp, outline),
        shadowElevation = if (targetActive) 8.dp else 0.dp,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelLarge)
                Text(
                    supporting,
                    style = MaterialTheme.typography.labelSmall,
                    color = content.copy(alpha = 0.78f),
                )
            }
        }
    }
}
