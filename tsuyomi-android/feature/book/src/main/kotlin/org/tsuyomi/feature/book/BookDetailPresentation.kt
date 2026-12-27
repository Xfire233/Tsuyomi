/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.book

import android.os.Trace
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.distinctUntilChanged
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.ui.components.CoverImage
import org.tsuyomi.core.ui.components.PaginationBar
import org.tsuyomi.core.ui.components.StateView
import org.tsuyomi.core.ui.components.TsuyomiAdaptiveListFab
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiExtendedFab
import org.tsuyomi.core.ui.components.TsuyomiIconButton
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPagerState
import org.tsuyomi.core.ui.components.TsuyomiStateKind
import org.tsuyomi.core.ui.components.rememberTsuyomiMeasuredPagerState
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.ui.components.TsuyomiMenuItem
import org.tsuyomi.core.ui.components.TsuyomiTriStateCheckboxRow
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerMaxContentHeight
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiTextField
import androidx.compose.ui.semantics.selected
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

@Immutable
data class DetailLocalState(
    val inLibrary: Boolean = false,
    val rating: Int? = null,
    val localTags: List<String> = emptyList(),
    val localTagsEditable: Boolean = false,
    val readLater: Boolean? = null,
    val progressChapterId: String? = null,
    val progressChapterFraction: Double? = null,
    val completedChapterIds: Set<String> = emptySet(),
    val updatedChapterIds: Set<String> = emptySet(),
    val reconciliationOperation: String? = null,
    val reconciliation: String? = null,
    val remoteRemoveEnabled: Boolean = false,
    val remoteMoveEnabled: Boolean = false,
    val progressFragment: String? = null,
    val reconciliationReadOnly: Boolean = false,
    val progressKnown: Boolean = true,
    val completedChaptersKnown: Boolean = true,
)

enum class DetailMutationOperation {
    ADD_TO_LIBRARY,
    REMOVE_FROM_LIBRARY,
    REFRESH_DETAIL,
    SET_RATING,
    ADD_TAG,
    TOGGLE_READ_LATER,
    ADD_TO_REMOTE,
    REMOVE_FROM_REMOTE,
    MOVE_REMOTE,
    RECONCILE_RETRY,
}

enum class DetailMutationPhase { WORKING, SUCCESS, ERROR }

enum class DetailMutationReason {
    LOGIN_REQUIRED, VERIFICATION_REQUIRED, ACCESS_DENIED, NETWORK_OFFLINE, NETWORK_TIMEOUT,
    SOURCE_CHANGED, UNRESOLVED, CANCELLED, CURRENT_STATE_OBSERVED, SOURCE_DISABLED,
    FAVORITES_PULL_DISABLED, LOCAL_WRITE_FAILED, FAILED, ALREADY_PRESENT, ALREADY_ABSENT;

    companion object {
        fun fromSafeCode(code: String?): DetailMutationReason? = when (code) {
            null, "" -> null
            "login-required", "session-required", "session-expired", "account-unconfirmed", "favorite-account-identity-missing" -> LOGIN_REQUIRED
            "verification-required", "cookie-metadata-required", "cookie-metadata-provider-unsupported" -> VERIFICATION_REQUIRED
            "access-denied", "origin-not-granted", "remote-remove-not-authorized", "remote-move-not-authorized",
            "favorite-grant-unavailable", "favorite-signed-package-required", "favorite-add-policy-unverified",
            "favorite-remove-policy-unverified", "remote-read-not-granted", "remote-add-not-authorized" -> ACCESS_DENIED
            "offline", "offline_miss", "network-offline", "network:OFFLINE" -> NETWORK_OFFLINE
            "timeout", "network-timeout", "network:TIMEOUT" -> NETWORK_TIMEOUT
            "source-not-open", "source-changed", "source-unavailable", "source-identity-mismatch", "favorite-owner-retired",
            "remove-confirmation-retired", "book-not-selected", "captured-owner-retired" -> SOURCE_CHANGED
            "remote-result-unresolved", "remote-mutation-blocked-unresolved" -> UNRESOLVED
            "remote-operation-cancelled", "cancelled" -> CANCELLED
            "current-state-observed-prior-outcome-unknown" -> CURRENT_STATE_OBSERVED
            "source-disabled" -> SOURCE_DISABLED
            "favorites-pull-disabled" -> FAVORITES_PULL_DISABLED
            "local-write-failed" -> LOCAL_WRITE_FAILED
            else -> FAILED
        }
    }
}

@Immutable
data class DetailMutationStatus(
    val operation: DetailMutationOperation,
    val phase: DetailMutationPhase,
    val safeCode: String? = null,
    val reason: DetailMutationReason? = DetailMutationReason.fromSafeCode(safeCode),
)

@Immutable
data class DetailChapterItem(
    val chapter: ReaderNavigationTarget,
    val current: Boolean = false,
    val read: Boolean? = null,
    val updated: Boolean = false,
    val navigationOrdinal: Int = 0,
    val authoredOccurrence: Boolean = false,
)
@Immutable
enum class DetailChapterCachePhase {
    QUEUED,
    CACHING,
    CACHED,
    FAILED,
    CANCELLED,
}

enum class DetailCacheMode {
    MISSING, REDOWNLOAD;

    internal fun accepts(downloaded: Boolean): Boolean = downloaded == (this == REDOWNLOAD)
}

@Immutable
data class DetailCacheState(
    val selecting: Boolean = false,
    val selectedChapterIds: Set<String> = emptySet(),
    val chapters: Map<String, DetailChapterCachePhase> = emptyMap(),
    val cachedChapterIds: Set<String> = emptySet(),
    val mode: DetailCacheMode = DetailCacheMode.MISSING,
    private val otherSelection: Set<String> = emptySet(),
    val remaining: Int = 0,
) {
    val working: Boolean get() = remaining != 0

    fun eligible(id: String): Boolean = mode.accepts(id in cachedChapterIds)

    fun switchTo(target: DetailCacheMode): DetailCacheState = if (target == mode || working) this else copy(
        mode = target, selectedChapterIds = otherSelection, otherSelection = selectedChapterIds,
    )

    fun toggle(ids: Set<String>): DetailCacheState = if (working || ids.isEmpty()) this else copy(
        selectedChapterIds = if (selectedChapterIds.containsAll(ids)) selectedChapterIds - ids else selectedChapterIds + ids,
    )

    // A failed or cancelled replacement can coexist with a complete offline copy.
    fun reconcile(cached: Set<String>): DetailCacheState {
        if (cachedChapterIds == cached) return this
        fun retained(ids: Set<String>, active: Boolean) = if (ids.isEmpty()) ids else
            ids.filterTo(linkedSetOf()) { mode.accepts(it in cached) == active }
        return copy(
            cachedChapterIds = cached,
            selectedChapterIds = retained(selectedChapterIds, active = true),
            otherSelection = retained(otherSelection, active = false),
            chapters = buildMap {
                for (id in cached) put(id, DetailChapterCachePhase.CACHED)
                for ((id, phase) in chapters) if (phase != DetailChapterCachePhase.CACHED) put(id, phase)
            },
        )
    }
}

sealed interface DetailCacheAction {
    data class SetMode(val mode: DetailCacheMode) : DetailCacheAction
    data class Toggle(val chapterId: String) : DetailCacheAction
    data class ToggleAll(val chapterIds: Set<String>) : DetailCacheAction
    data object Start : DetailCacheAction
    data object Cancel : DetailCacheAction
    data object Close : DetailCacheAction
}


internal data class DetailVolumeGroup(
    val key: String,
    val title: String,
    val items: List<DetailChapterItem>,
    val totalChapterCount: Int = items.size,
)


@Composable
internal fun StandardBookDetailScreen(
    state: BookScreenState<BookDetailContent>,
    directoryState: BookScreenState<BookDirectory>,
    localState: DetailLocalState,
    mutation: DetailMutationStatus?,
    coverState: CoverUiState,
    unreadOnly: Boolean,
    descending: Boolean,
    selectedChapterId: String?,
    cacheState: DetailCacheState,
    onCacheAction: (DetailCacheAction) -> Unit,
    onSetRating: (Int?) -> Unit,
    onSearchAuthor: ((String) -> Unit)?,
    onToggleUnreadOnly: () -> Unit,
    onToggleOrder: () -> Unit,
    onSelectChapter: (ReaderNavigationTarget) -> Unit,
    onContinueReading: (ReaderNavigationTarget) -> Unit,
    onAddToLibrary: () -> Unit,
    onRequestRemoveFromLibrary: () -> Unit,
    onRetry: () -> Unit,
    onUseOfflineCache: () -> Unit,
    onOpenVerification: () -> Unit,
    modifier: Modifier = Modifier,
    onVisibleChapters: ((Set<String>) -> Unit)? = null,
    tagEditorOpen: Boolean = false,
    tagDraft: String = "",
    onOpenTagEditor: () -> Unit = {},
    onTagDraftChange: (String) -> Unit = {},
    onDismissTagEditor: () -> Unit = {},
    onConfirmTag: () -> Unit = {},
    onOpenDestinations: () -> Unit = {},
    destinationMenuExpanded: Boolean = false,
    onDestinationMenuExpandedChange: (Boolean) -> Unit = {},
    destinationMenuItemCount: Int = 0,
    destinationMenuItemKey: (Int) -> String = { it.toString() },
    destinationMenuItemContent: @Composable ColumnScope.(Int, dismissMenu: () -> Unit) -> Unit = { _, _ -> },
    destinationMessage: String? = null,
    partialMoveTargetName: String? = null,
    onRetryMoveOnly: () -> Unit = {},
    onKeepDefaultLibrary: () -> Unit,
    onRetryRemoteReconciliation: () -> Unit = {},
    onResyncRemoteLibrary: () -> Unit = {},
    resyncMessage: String? = null,
    focusChapterId: String? = null,
    onFocusHandled: () -> Unit = {},
    einkPagination: Boolean = false,
    onSearchTag: ((String) -> Unit)? = null,
    onReadSource: (() -> Unit)? = null,
    selectedSummary: SourceBookSummary? = null,
    directoryRefreshFailure: BookScreenState.Failure? = null,
    onRetryDirectory: () -> Unit = onRetry,
    onOpenDirectoryVerification: () -> Unit = onOpenVerification,
    remoteResyncEnabled: Boolean = true,
    headerBanners: @Composable () -> Unit = {},
) {
    val detailStateHolder = rememberSaveableStateHolder()
    val loadedDetail = (state as? BookScreenState.Content)?.value
    val readyDirectory = (directoryState as? BookScreenState.Content)?.value
    val summaryReady = selectedSummary != null && (state == BookScreenState.Loading || readyDirectory?.identity == selectedSummary.identity)
    val detailIdentity = (loadedDetail?.identity ?: selectedSummary?.identity)?.storageKey ?: "status"
    val unresolvedMutation = mutation?.operation == DetailMutationOperation.ADD_TO_REMOTE ||
        mutation?.operation == DetailMutationOperation.REMOVE_FROM_REMOTE ||
        mutation?.operation == DetailMutationOperation.MOVE_REMOTE ||
        mutation?.operation == DetailMutationOperation.RECONCILE_RETRY
    val mutationBanner = @Composable {
        if (localState.reconciliation != "UNRESOLVED" || !unresolvedMutation) {
            mutation?.let { DetailMutationBanner(it) }
        }
    }
    val destinationBanner = @Composable {
        if (localState.reconciliation != "UNRESOLVED") {
            destinationMessage?.let {
                DestinationFeedbackBanner(it, partialMoveTargetName, onRetryMoveOnly, onKeepDefaultLibrary)
            }
        } else {
            UnresolvedReconciliationBanner(
                operation = localState.reconciliationOperation,
                onRetry = onRetryRemoteReconciliation,
                resyncMessage = resyncMessage,
                onResync = onResyncRemoteLibrary,
                readOnly = localState.reconciliationReadOnly,
                resyncEnabled = remoteResyncEnabled,
            )
        }
    }
    val detailContent = @Composable { contentModifier: Modifier ->
        // Each profile has a different composition tree; neither may replace the other's saved page/volume state.
        detailStateHolder.SaveableStateProvider("detail:$detailIdentity:${if (einkPagination) "EINK" else "STANDARD"}") {
        when {
            loadedDetail != null || summaryReady -> DetailContent(
                detail = loadedDetail,
                selectedSummary = selectedSummary,
                metadataState = state,
                directoryRefreshFailure = directoryRefreshFailure,
                onRetryMetadata = onRetry,
                onOpenMetadataVerification = onOpenVerification,
                directoryState = directoryState,
                localState = localState,
                coverState = coverState,
                unreadOnly = unreadOnly,
                descending = descending,
                selectedChapterId = selectedChapterId,
                cacheState = cacheState,
                onVisibleChapters = onVisibleChapters,
                onCacheAction = onCacheAction,
                onSetRating = onSetRating,
                onSearchAuthor = onSearchAuthor.takeUnless { cacheState.working },
                onSearchTag = onSearchTag.takeUnless { cacheState.working },
                tagEditorOpen = tagEditorOpen,
                tagDraft = tagDraft,
                onOpenTagEditor = onOpenTagEditor,
                onTagDraftChange = onTagDraftChange,
                onDismissTagEditor = onDismissTagEditor,
                onConfirmTag = onConfirmTag,
                tagMutation = mutation,
                onToggleUnreadOnly = onToggleUnreadOnly,
                onToggleOrder = onToggleOrder,
                onSelectChapter = onSelectChapter,
                onContinueReading = onContinueReading,
                onReadSource = onReadSource,
                onAddToLibrary = onAddToLibrary,
                onRequestRemoveFromLibrary = onRequestRemoveFromLibrary,
                primaryActionEnabled = mutation?.phase != DetailMutationPhase.WORKING,
                onOpenDestinations = onOpenDestinations,
                destinationMenuExpanded = destinationMenuExpanded,
                onDestinationMenuExpandedChange = onDestinationMenuExpandedChange,
                destinationMenuItemCount = destinationMenuItemCount,
                destinationMenuItemKey = destinationMenuItemKey,
                destinationMenuItemContent = destinationMenuItemContent,
                onRetryDirectory = onRetryDirectory,
                onUseOfflineCache = onUseOfflineCache,
                onOpenVerification = onOpenDirectoryVerification,
                focusChapterId = focusChapterId,
                onFocusHandled = onFocusHandled,
                einkPagination = einkPagination,
                inlineBanners = {
                    headerBanners()
                    mutationBanner()
                    destinationBanner()
                },
                modifier = contentModifier,
            )
            state is BookScreenState.Failure -> DetailFailure(
                state = state,
                onRetry = onRetry,
                onUseOfflineCache = onUseOfflineCache,
                onOpenVerification = onOpenVerification,
                modifier = contentModifier,
                fullScreen = true,
            )
            else -> StateView(
                kind = TsuyomiStateKind.LOADING,
                title = stringResource(R.string.book_loading_detail),
                modifier = contentModifier,
            )
        }
        }
    }
    val inlineInList = !einkPagination && (loadedDetail != null || summaryReady)
    Column(modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
        if (!inlineInList) {
            headerBanners()
            mutationBanner()
            destinationBanner()
        }
        detailContent(Modifier.weight(1f))
    }
}
@Composable
private fun DetailSummaryIdentity(summary: SourceBookSummary, coverState: CoverUiState) {
    Row(Modifier.fillMaxWidth().padding(TsuyomiSpacing.Md), horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Md)) {
        CoverImage(coverState, Modifier.width(135.dp).height(189.dp).testTag("detail-cover"))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm)) {
            Text(summary.title, style = MaterialTheme.typography.titleLarge)
            summary.author?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun DetailMetadataStatus(
    state: BookScreenState<BookDetailContent>,
    onRetry: () -> Unit,
    onUseOfflineCache: () -> Unit,
    onOpenVerification: () -> Unit,
    modifier: Modifier,
) {
    when (state) {
        is BookScreenState.Failure -> DetailFailure(state, onRetry, onUseOfflineCache, onOpenVerification, modifier)
        BookScreenState.Loading -> Text(stringResource(R.string.book_loading_detail),
            modifier = modifier.padding(TsuyomiSpacing.Md), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        is BookScreenState.Content -> Unit
    }
}

@Composable
private fun DestinationFeedbackBanner(
    message: String,
    partialMoveTargetName: String?,
    onRetryMoveOnly: () -> Unit,
    onKeepDefaultLibrary: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm)
            .semantics { liveRegion = LiveRegionMode.Polite },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(message, style = MaterialTheme.typography.bodyMedium)
            partialMoveTargetName?.let { targetName ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TsuyomiButton(
                        text = stringResource(R.string.book_keep_default_library),
                        onClick = onKeepDefaultLibrary,
                        style = TsuyomiButtonStyle.TEXT,
                    )
                    TsuyomiButton(
                        text = stringResource(R.string.book_retry_move_only, targetName),
                        onClick = onRetryMoveOnly,
                        style = TsuyomiButtonStyle.TEXT,
                    )
                }
            }
        }
    }
}


@Composable
private fun DetailContent(
    detail: BookDetailContent?,
    selectedSummary: SourceBookSummary?,
    metadataState: BookScreenState<BookDetailContent>,
    directoryRefreshFailure: BookScreenState.Failure?,
    onRetryMetadata: () -> Unit,
    onOpenMetadataVerification: () -> Unit,
    directoryState: BookScreenState<BookDirectory>,
    localState: DetailLocalState,
    coverState: CoverUiState,
    unreadOnly: Boolean,
    descending: Boolean,
    selectedChapterId: String?,
    cacheState: DetailCacheState,
    onVisibleChapters: ((Set<String>) -> Unit)?,
    onCacheAction: (DetailCacheAction) -> Unit,
    onSetRating: (Int?) -> Unit,
    onSearchAuthor: ((String) -> Unit)?,
    onSearchTag: ((String) -> Unit)?,
    tagEditorOpen: Boolean,
    tagDraft: String,
    onOpenTagEditor: () -> Unit,
    onTagDraftChange: (String) -> Unit,
    onDismissTagEditor: () -> Unit,
    onConfirmTag: () -> Unit,
    onToggleUnreadOnly: () -> Unit,
    onToggleOrder: () -> Unit,
    onSelectChapter: (ReaderNavigationTarget) -> Unit,
    onContinueReading: (ReaderNavigationTarget) -> Unit,
    onReadSource: (() -> Unit)?,
    onAddToLibrary: () -> Unit,
    onRequestRemoveFromLibrary: () -> Unit,
    primaryActionEnabled: Boolean,
    onOpenDestinations: () -> Unit,
    destinationMenuExpanded: Boolean,
    onDestinationMenuExpandedChange: (Boolean) -> Unit,
    destinationMenuItemCount: Int,
    destinationMenuItemKey: (Int) -> String,
    destinationMenuItemContent: @Composable ColumnScope.(Int, dismissMenu: () -> Unit) -> Unit,
    onRetryDirectory: () -> Unit,
    onUseOfflineCache: () -> Unit,
    onOpenVerification: () -> Unit,
    focusChapterId: String?,
    onFocusHandled: () -> Unit,
    tagMutation: DetailMutationStatus?,
    einkPagination: Boolean,
    inlineBanners: @Composable () -> Unit = {},
    modifier: Modifier,
) {
    val identity = detail?.identity ?: requireNotNull(selectedSummary).identity
    val directoryAvailable = detail?.directoryAvailable ?: (directoryState is BookScreenState.Content)
    val measuredPagerState = key(identity.storageKey) {
        rememberTsuyomiMeasuredPagerState(
            initialAnchorKey = detailPagerItemKey(identity, "identity"),
        )
    }
    if (einkPagination) {
        EinkBookDetailContent(
            detail = detail,
            selectedSummary = selectedSummary,
            metadataState = metadataState,
            directoryRefreshFailure = directoryRefreshFailure,
            onRetryMetadata = onRetryMetadata,
            onOpenMetadataVerification = onOpenMetadataVerification,
            directoryState = directoryState,
            localState = localState,
            coverState = coverState,
            unreadOnly = unreadOnly,
            descending = descending,
            selectedChapterId = selectedChapterId,
            cacheState = cacheState,
            onCacheAction = onCacheAction,
            onSetRating = onSetRating,
            onSearchAuthor = onSearchAuthor,
            onSearchTag = onSearchTag,
            tagEditorOpen = tagEditorOpen,
            tagDraft = tagDraft,
            onOpenTagEditor = onOpenTagEditor,
            onTagDraftChange = onTagDraftChange,
            onDismissTagEditor = onDismissTagEditor,
            onConfirmTag = onConfirmTag,
            onToggleUnreadOnly = onToggleUnreadOnly,
            onToggleOrder = onToggleOrder,
            onSelectChapter = onSelectChapter,
            onContinueReading = onContinueReading,
            onReadSource = onReadSource,
            onAddToLibrary = onAddToLibrary,
            onRequestRemoveFromLibrary = onRequestRemoveFromLibrary,
            primaryActionEnabled = primaryActionEnabled,
            onOpenDestinations = onOpenDestinations,
            destinationMenuExpanded = destinationMenuExpanded,
            onDestinationMenuExpandedChange = onDestinationMenuExpandedChange,
            destinationMenuItemCount = destinationMenuItemCount,
            destinationMenuItemKey = destinationMenuItemKey,
            destinationMenuItemContent = destinationMenuItemContent,
            onRetryDirectory = onRetryDirectory,
            onUseOfflineCache = onUseOfflineCache,
            onOpenVerification = onOpenVerification,
            focusChapterId = focusChapterId,
            onFocusHandled = onFocusHandled,
            tagMutation = tagMutation,
            pagerState = measuredPagerState,
            modifier = modifier,
        )
        return
    }
    val listState = rememberLazyListState()
    val cacheSelectionFocusRequester = remember { FocusRequester() }
    val metadataItemCount = 2 // banners and the single, naturally sized metadata block
    val atDirectory by remember(listState, metadataItemCount) {
        derivedStateOf { listState.firstVisibleItemIndex >= metadataItemCount }
    }
    val resolvedDirectoryState: BookScreenState<BookDirectory> = remember(directoryState, identity) {
        val loaded = (directoryState as? BookScreenState.Content)?.value
        if (loaded != null && loaded.identity != identity) {
            BookScreenState.Failure(offlineCacheAvailable = false)
        } else {
            directoryState
        }
    }
    // Both independently delivered statuses belong above the anchored directory header.
    // Take one snapshot of the old layout per transition, never following subsequent scrolls.
    val recovery = directoryRefreshFailure?.takeIf { directoryAvailable && resolvedDirectoryState is BookScreenState.Content }
    val headerState = remember(metadataState, recovery) { metadataState to recovery }
    // Mode changes own positioning and focus. Once settled, checkbox rows need the
    // same protection against independent header updates as ordinary chapter rows.
    val previousHeader = remember(listState, identity, cacheState.selecting) { mutableStateOf(headerState) }
    val startedWithReadyDirectory = remember(listState, identity, cacheState.selecting) {
        directoryAvailable && resolvedDirectoryState is BookScreenState.Content
    }
    val density = LocalDensity.current
    val anchor = remember(previousHeader, headerState, density) {
        Snapshot.withoutReadObservation {
            val shouldAnchor = startedWithReadyDirectory ||
                previousHeader.value.first !is BookScreenState.Loading ||
                previousHeader.value.second != headerState.second ||
                listState.firstVisibleItemIndex > 0 ||
                listState.firstVisibleItemScrollOffset > 0
            if (!shouldAnchor || previousHeader.value == headerState || !directoryAvailable ||
                resolvedDirectoryState !is BookScreenState.Content ||
                focusChapterId != null || listState.isScrollInProgress
            ) return@withoutReadObservation null
            val layout = listState.layoutInfo
            val header = layout.visibleItemsInfo.firstOrNull { it.key == "directory-header" && it.offset > 0 }
                ?: return@withoutReadObservation null
            // If the whole tail fits, preserve exactly its existing unused space as scroll
            // range. Otherwise the list clamps a short directory back down to the new end.
            val last = layout.visibleItemsInfo.last()
            val slack = if (last.index == layout.totalItemsCount - 1) layout.viewportEndOffset - last.offset - last.size else 0
            header.offset to with(density) { maxOf(96.dp, slack.toDp()) }
        }
    }
    SideEffect {
        if (previousHeader.value != headerState) {
            previousHeader.value = headerState
            if (anchor != null) listState.requestScrollToItem(metadataItemCount, -anchor.first)
        }
    }
    val allChapters = if (directoryAvailable) {
        (resolvedDirectoryState as? BookScreenState.Content)?.value?.navigationTargets.orEmpty()
    } else emptyList()
    val authoredNavigation = directoryAvailable && (resolvedDirectoryState as? BookScreenState.Content)?.value?.authoredNavigation == true
    val currentChapterId = selectedChapterId ?: localState.progressChapterId
    val visibleChapters = rememberDetailChapterItems(allChapters, authoredNavigation, currentChapterId,
        localState, unreadOnly, descending)
    val cacheSelectableChapterIds = rememberDetailCacheSelectableIds(visibleChapters, cacheState)
    if (onVisibleChapters != null) {
        LaunchedEffect(listState, visibleChapters, authoredNavigation, onVisibleChapters) {
            // Physical directories already use the content ID as their lazy key. Only
            // authored/fragment occurrences need a reverse lookup to prioritize cache reads.
            val occurrences = if (authoredNavigation || visibleChapters.any { it.chapter.fragment != null }) {
                visibleChapters.associate { detailChapterOccurrenceKey(it) to it.chapter.contentId }
            } else null
            // Pixel offsets change on every scroll frame. Rebuild the priority set only
            // when the chapter keys change, including replacements at the same indices.
            var previous: List<String>? = null
            snapshotFlow {
                Triple(
                    listState.firstVisibleItemIndex,
                    listState.firstVisibleItemScrollOffset ushr 4,
                    listState.layoutInfo.visibleItemsInfo.size,
                )
            }.distinctUntilChanged().collect {
                val rows = listState.layoutInfo.visibleItemsInfo
                val old = previous
                var matched = 0
                if (old != null) {
                    for (index in rows.indices) {
                        val row = rows[index]
                        if (row.contentType != ChapterContentType || row.key !is String) continue
                        if (matched == old.size || old[matched] != row.key) {
                            matched = -1
                            break
                        }
                        matched++
                    }
                    if (matched == old.size) return@collect
                }
                val keys = rows.mapNotNull { if (it.contentType == ChapterContentType) it.key as? String else null }
                previous = keys
                onVisibleChapters(if (occurrences == null) keys.toSet() else keys.mapNotNullTo(linkedSetOf(), occurrences::get))
            }
        }
    }
    val unnamedVolume = stringResource(R.string.book_ungrouped_volume)
    val volumeGroups = remember(visibleChapters, unnamedVolume) {
        detailVolumeGroups(visibleChapters, unnamedVolume)
    }
    var expandedVolumeKeys by rememberSaveable(identity.storageKey) {
        val initialVolumeKey = volumeGroups.firstOrNull { volume -> volume.items.any { it.current } }?.key
            ?: volumeGroups.firstOrNull()?.key
        mutableStateOf(listOfNotNull(initialVolumeKey))
    }
    val volumeKeys = remember(volumeGroups) { volumeGroups.map { it.key } }
    var awaitingProgress by rememberSaveable(identity.storageKey) { mutableStateOf(!localState.progressKnown) }
    LaunchedEffect(volumeKeys, localState.progressKnown) {
        if (volumeGroups.isNotEmpty() && expandedVolumeKeys.none { key -> volumeGroups.any { it.key == key } }) {
            expandedVolumeKeys = listOf((volumeGroups.firstOrNull { volume -> volume.items.any { it.current } } ?: volumeGroups.first()).key)
        }
        if (awaitingProgress && localState.progressKnown && volumeGroups.isNotEmpty()) {
            awaitingProgress = false
            val current = volumeGroups.firstOrNull { volume -> volume.items.any { it.current } }
            if (current != null && current.key !in expandedVolumeKeys) expandedVolumeKeys = expandedVolumeKeys + current.key
        }
    }
    LaunchedEffect(cacheState.selecting, resolvedDirectoryState, directoryAvailable, metadataItemCount) {
        if (directoryAvailable && cacheState.selecting && resolvedDirectoryState is BookScreenState.Content) {
            listState.scrollToItem(metadataItemCount)
            cacheSelectionFocusRequester.requestFocus()
        }
    }
    val pageVolumeGroups = volumeGroups
    val focusVolumeKey = remember(focusChapterId, volumeGroups) {
        focusChapterId?.let { chapterId ->
            volumeGroups.firstOrNull { volume -> volume.items.any { it.chapter.contentId == chapterId } }?.key
        }
    }
    LaunchedEffect(focusChapterId, focusVolumeKey) {
        if (focusVolumeKey != null && focusVolumeKey !in expandedVolumeKeys) {
            expandedVolumeKeys = expandedVolumeKeys + focusVolumeKey
        }
    }
    val focusItemIndex = remember(focusChapterId, pageVolumeGroups, expandedVolumeKeys, cacheState.selecting, metadataItemCount) {
        focusChapterId?.let { chapterId ->
            val volumeIndex = pageVolumeGroups.indexOfFirst { volume ->
                volume.items.any { item -> item.chapter.contentId == chapterId }
            }
            if (volumeIndex < 0 || pageVolumeGroups[volumeIndex].key !in expandedVolumeKeys) {
                null
            } else {
                val chapterIndex = pageVolumeGroups[volumeIndex].items.indexOfFirst { item ->
                    item.chapter.contentId == chapterId
                }
                metadataItemCount + 1 + (if (cacheState.selecting) 1 else 0) + pageVolumeGroups.take(volumeIndex).sumOf { volume ->
                    1 + if (volume.key in expandedVolumeKeys) volume.items.size else 0
                } + 1 + chapterIndex
            }
        }
    }
    LaunchedEffect(focusChapterId, focusItemIndex) {
        if (focusChapterId != null && focusItemIndex != null) {
            listState.scrollToItem(focusItemIndex)
            onFocusHandled()
        }
    }
    val savedProgressChapter = remember(localState.progressChapterId, allChapters) {
        localState.progressChapterId?.let { progressChapterId ->
            allChapters.firstOrNull { it.contentId == progressChapterId }
        }
    }
    val readingChapter = savedProgressChapter ?: allChapters.firstOrNull()
    val chapterStatusLabels = rememberDetailChapterStatusLabels()
    val chapterTextStyles = rememberDetailChapterTextStyles()
    Column(modifier) {
        Box(Modifier.weight(1f)) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("book-detail-scroll"),
            contentPadding = PaddingValues(bottom = anchor?.second ?: 96.dp),
        ) {
            item(key = "banners") {
                Column(Modifier.fillMaxWidth()) {
                    inlineBanners()
                }
            }
            item(key = "identity") {
                // The inverse transition (e.g. failure to retry) can shrink the block.
                // Keep the measured top boundary without constraining longer information.
                val minimum = with(density) { (anchor?.first ?: 0).toDp() }
                Column(Modifier.fillMaxWidth().heightIn(min = minimum)) {
                    if (detail != null) {
                        DetailIdentityModule(
                            detail = detail,
                            coverState = coverState,
                            localState = localState,
                            onSetRating = onSetRating,
                            onSearchAuthor = onSearchAuthor,
                            onAddToLibrary = onAddToLibrary,
                            onRequestRemoveFromLibrary = onRequestRemoveFromLibrary,
                            primaryActionEnabled = primaryActionEnabled,
                            onOpenDestinations = onOpenDestinations,
                            destinationMenuExpanded = destinationMenuExpanded,
                            onDestinationMenuExpandedChange = onDestinationMenuExpandedChange,
                            destinationMenuItemCount = destinationMenuItemCount,
                            destinationMenuItemKey = destinationMenuItemKey,
                            destinationMenuItemContent = destinationMenuItemContent,
                        )
                        DetailTagActionsModule(
                            tags = (localState.localTags + detail.tags).distinct(),
                            enabled = localState.localTagsEditable,
                            mutation = tagMutation,
                            tagEditorOpen = tagEditorOpen,
                            tagDraft = tagDraft,
                            onOpenTagEditor = onOpenTagEditor,
                            onTagDraftChange = onTagDraftChange,
                            onDismissTagEditor = onDismissTagEditor,
                            onConfirmTag = onConfirmTag,
                            sourceSearchTags = detail.tags.toSet(),
                            onSearchTag = onSearchTag,
                        )
                        DetailIntroductionModule(description = detail.description.orEmpty())
                    } else {
                        DetailSummaryIdentity(requireNotNull(selectedSummary), coverState)
                        DetailMetadataStatus(metadataState, onRetryMetadata, onUseOfflineCache,
                            onOpenMetadataVerification, Modifier.fillMaxWidth())
                    }
                    if (recovery != null) {
                        DetailFailure(recovery, onRetryDirectory, onUseOfflineCache,
                            onOpenVerification, Modifier.fillMaxWidth())
                    }
                }
            }
            if (directoryAvailable) when (resolvedDirectoryState) {
                BookScreenState.Loading -> item(key = "directory-loading") {
                    StateView(
                        kind = TsuyomiStateKind.LOADING,
                        title = stringResource(R.string.book_loading_directory),
                        modifier = Modifier.fillMaxWidth().height(240.dp),
                    )
                }
                is BookScreenState.Failure -> item(key = "directory-failure") {
                    DetailFailure(
                        state = resolvedDirectoryState,
                        onRetry = onRetryDirectory,
                        onUseOfflineCache = onUseOfflineCache,
                        onOpenVerification = onOpenVerification,
                        modifier = Modifier.fillMaxWidth().height(280.dp),
                    )
                }
                is BookScreenState.Content -> {
                    item(key = "directory-header") {
                        DetailDirectoryHeader(
                            totalChapters = resolvedDirectoryState.value.navigationTargets.size,
                            unreadOnly = unreadOnly,
                            unreadFilterAvailable = allChapters.isNotEmpty() && localState.completedChaptersKnown,
                            descending = descending,
                            onToggleUnreadOnly = onToggleUnreadOnly,
                            onToggleOrder = onToggleOrder,
                            unit = resolvedDirectoryState.value.unit,
                        )
                        DetailDirectoryCompletenessNote(resolvedDirectoryState.value.complete)
                        DetailUnavailableChapters(resolvedDirectoryState.value)
                    }
                    if (cacheState.selecting) {
                        item(key = "cache-selection") {
                            DetailCacheSelectionToolbar(
                                cacheState = cacheState,
                                selectableChapterIds = cacheSelectableChapterIds,
                                onCacheAction = onCacheAction,
                                focusRequester = cacheSelectionFocusRequester,
                                hasReadableChapters = allChapters.isNotEmpty(),
                            )
                        }
                    }
                    pageVolumeGroups.forEach { volume ->
                        val expanded = volume.key in expandedVolumeKeys
                        item(key = "volume:${volume.key}") {
                            DetailVolumeHeader(
                                title = volume.title,
                                chapterCount = volume.totalChapterCount,
                                expanded = expanded,
                                onToggle = {
                                    awaitingProgress = false
                                    expandedVolumeKeys = if (expanded) {
                                        expandedVolumeKeys - volume.key
                                    } else {
                                        expandedVolumeKeys + volume.key
                                    }
                                },
                                unit = resolvedDirectoryState.value.unit,
                            )
                        }
                        if (expanded) {
                            items(volume.items, key = ::detailChapterOccurrenceKey, contentType = { ChapterContentType }) { chapter ->
                                if (cacheState.selecting) {
                                    DetailCacheChapterRow(
                                        item = chapter,
                                        cacheState = cacheState,
                                        onCacheAction = onCacheAction,
                                    )
                                } else {
                                    DetailChapterRow(
                                        item = chapter,
                                        onSelectChapter = onSelectChapter,
                                        downloaded = chapter.chapter.contentId in cacheState.cachedChapterIds,
                                        statusLabels = chapterStatusLabels,
                                        textStyles = chapterTextStyles,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        Column(
            modifier = Modifier.align(Alignment.BottomEnd).padding(TsuyomiSpacing.Md),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
        ) {
            if (!directoryAvailable && onReadSource != null && localState.progressKnown) {
                val readingLabel = stringResource(if (localState.progressChapterId == null)
                    R.string.book_start_reading else R.string.book_continue_reading)
                TsuyomiExtendedFab(text = readingLabel, imageVector = TsuyomiIcons.ContinueReading,
                    contentDescription = readingLabel, onClick = onReadSource,
                    modifier = Modifier.testTag("detail-reading-fab"), emphasized = true)
            }
            if (directoryAvailable && !cacheState.selecting && readingChapter != null) {
                if (atDirectory && !einkPagination) {
                    TsuyomiAdaptiveListFab(
                        state = listState,
                        topLabel = stringResource(R.string.book_quick_to_top),
                        endLabel = stringResource(R.string.book_quick_to_bottom),
                        hideWhileScrolling = true,
                    )
                } else if (localState.progressKnown) {
                    val readingLabel = stringResource(
                        if (savedProgressChapter == null) R.string.book_start_reading else R.string.book_continue_reading,
                    )
                    TsuyomiExtendedFab(
                        text = readingLabel,
                        imageVector = TsuyomiIcons.ContinueReading,
                        contentDescription = readingLabel,
                        onClick = { onContinueReading(readingChapter) },
                        modifier = Modifier.testTag("detail-reading-fab"),
                        emphasized = true,
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun UnresolvedReconciliationBanner(
    operation: String?,
    onRetry: () -> Unit,
    resyncMessage: String?,
    onResync: () -> Unit,
    modifier: Modifier = Modifier,
    readOnly: Boolean = false,
    resyncEnabled: Boolean = true,
) {
    val operationKey = operation?.uppercase()
    val operationLabel = when (operationKey) {
        "ADD" -> "加入网站收藏"
        "MOVE" -> "移动网站收藏"
        "REMOVE" -> "从网站取消收藏"
        else -> "网站收藏操作"
    }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("book-detail-unresolved-banner")
            .semantics { liveRegion = LiveRegionMode.Polite },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "${operationLabel}结果待确认",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text = stringResource(if (readOnly) R.string.book_reconciliation_read_only_note else R.string.book_reconciliation_resync_note),
                style = MaterialTheme.typography.bodySmall,
            )
            resyncMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TsuyomiButton(
                    text = stringResource(if (readOnly) R.string.book_reconciliation_read_only else R.string.book_reconciliation_resync),
                    onClick = onResync,
                    style = TsuyomiButtonStyle.TEXT,
                    enabled = resyncEnabled,
                )
                if (!readOnly) {
                    Spacer(Modifier.width(8.dp))
                    TsuyomiButton(
                        text = "重试${operationLabel}",
                        onClick = onRetry,
                        style = TsuyomiButtonStyle.SECONDARY,
                    )
                }
            }
        }
    }
}

private fun detailPagerItemKey(identity: BookIdentity, part: String) = "${identity.storageKey}:$part"
private fun detailChapterPagerItemKey(identity: BookIdentity, chapterId: String) = detailPagerItemKey(identity, "chapter:$chapterId")
private const val ChapterContentType = "detail-chapter"
private fun detailChapterOccurrenceKey(item: DetailChapterItem): String =
    if (!item.authoredOccurrence && item.chapter.fragment == null) item.chapter.contentId
    else "${item.navigationOrdinal}:${item.chapter.contentId}:${item.chapter.fragment}"

@Composable
private fun rememberDetailChapterItems(
    chapters: List<ReaderNavigationTarget>,
    authoredNavigation: Boolean,
    currentChapterId: String?,
    localState: DetailLocalState,
    unreadOnly: Boolean,
    descending: Boolean,
): List<DetailChapterItem> {
    val rows = remember(chapters, authoredNavigation, currentChapterId, localState.progressFragment,
        localState.completedChaptersKnown, localState.completedChapterIds, localState.updatedChapterIds) {
        Trace.beginSection("Tsuyomi.Detail.chapterRows")
        try {
            chapters.mapIndexed { ordinal, chapter ->
                DetailChapterItem(
                    chapter = chapter,
                    current = chapter.contentId == currentChapterId && chapter.fragment == localState.progressFragment,
                    read = if (localState.completedChaptersKnown) chapter.contentId in localState.completedChapterIds else null,
                    updated = chapter.contentId in localState.updatedChapterIds,
                    navigationOrdinal = ordinal,
                    authoredOccurrence = authoredNavigation,
                )
            }
        } finally {
            Trace.endSection()
        }
    }
    val visible = remember(rows, unreadOnly) {
        if (unreadOnly && localState.completedChaptersKnown) rows.filter { it.read == false } else rows
    }
    return if (descending) remember(visible) { visible.asReversed() } else visible
}

@Composable
private fun rememberDetailCacheSelectableIds(
    visible: List<DetailChapterItem>,
    cacheState: DetailCacheState,
): Set<String> {
    if (!cacheState.selecting) return emptySet()
    if (cacheState.working) return emptySet()
    return remember(visible, cacheState.cachedChapterIds, cacheState.mode) {
        Trace.beginSection("Tsuyomi.Detail.cacheSelectable")
        try {
            buildSet {
                for (item in visible) {
                    val contentId = item.chapter.contentId
                    if (cacheState.eligible(contentId)) add(contentId)
                }
            }
        } finally {
            Trace.endSection()
        }
    }
}

private fun detailVolumeGroups(items: List<DetailChapterItem>, unnamedVolume: String): List<DetailVolumeGroup> {
    if (items.any { it.authoredOccurrence || it.chapter.fragment != null }) return buildList {
        var start = 0
        while (start < items.size) {
            val title = items[start].chapter.sectionTitle.orEmpty()
            var end = start + 1
            while (end < items.size && items[end].chapter.sectionTitle.orEmpty() == title) end++
            add(DetailVolumeGroup("toc-volume:${items[start].navigationOrdinal}", title.ifBlank { unnamedVolume }, items.subList(start, end)))
            start = end
        }
    }
    val grouped = linkedMapOf<String, MutableList<DetailChapterItem>>()
    items.forEach { item -> grouped.getOrPut(item.chapter.sectionTitle.orEmpty()) { mutableListOf() } += item }
    return grouped.map { (key, rows) -> DetailVolumeGroup(key, key.ifBlank { unnamedVolume }, rows) }
}

@Composable
private fun EinkBookDetailContent(
    detail: BookDetailContent?, directoryState: BookScreenState<BookDirectory>, localState: DetailLocalState,
    selectedSummary: SourceBookSummary?, metadataState: BookScreenState<BookDetailContent>,
    directoryRefreshFailure: BookScreenState.Failure?, onRetryMetadata: () -> Unit, onOpenMetadataVerification: () -> Unit,
    coverState: CoverUiState, unreadOnly: Boolean, descending: Boolean, selectedChapterId: String?,
    cacheState: DetailCacheState, onCacheAction: (DetailCacheAction) -> Unit, onSetRating: (Int?) -> Unit,
    onSearchAuthor: ((String) -> Unit)?, tagEditorOpen: Boolean, tagDraft: String,
    onSearchTag: ((String) -> Unit)?,
    onOpenTagEditor: () -> Unit, onTagDraftChange: (String) -> Unit, onDismissTagEditor: () -> Unit, onConfirmTag: () -> Unit,
    onToggleUnreadOnly: () -> Unit, onToggleOrder: () -> Unit, onSelectChapter: (ReaderNavigationTarget) -> Unit,
    onContinueReading: (ReaderNavigationTarget) -> Unit, onAddToLibrary: () -> Unit, onRequestRemoveFromLibrary: () -> Unit,
    primaryActionEnabled: Boolean, onOpenDestinations: () -> Unit, destinationMenuExpanded: Boolean,
    onDestinationMenuExpandedChange: (Boolean) -> Unit, destinationMenuItemCount: Int, destinationMenuItemKey: (Int) -> String,
    destinationMenuItemContent: @Composable ColumnScope.(Int, dismissMenu: () -> Unit) -> Unit,
    onRetryDirectory: () -> Unit, onUseOfflineCache: () -> Unit, onOpenVerification: () -> Unit,
    focusChapterId: String?, onFocusHandled: () -> Unit, tagMutation: DetailMutationStatus?,
    pagerState: TsuyomiMeasuredPagerState, modifier: Modifier,
    onReadSource: (() -> Unit)?,
) {
    val identity = detail?.identity ?: requireNotNull(selectedSummary).identity
    val directoryAvailable = detail?.directoryAvailable ?: (directoryState is BookScreenState.Content)
    val directory = (directoryState as? BookScreenState.Content)?.value?.takeIf { directoryAvailable && it.identity == identity }
    val chapters = directory?.navigationTargets.orEmpty()
    val visible = rememberDetailChapterItems(chapters, directory?.authoredNavigation == true,
        selectedChapterId ?: localState.progressChapterId, localState, unreadOnly, descending)
    val cacheSelectableChapterIds = rememberDetailCacheSelectableIds(visible, cacheState)
    val unnamedVolume = stringResource(R.string.book_ungrouped_volume)
    val volumes = remember(visible, unnamedVolume) { detailVolumeGroups(visible, unnamedVolume) }
    var expandedVolumes by rememberSaveable(identity.storageKey) {
        mutableStateOf(listOfNotNull(volumes.firstOrNull { it.items.any { row -> row.current } }?.key ?: volumes.firstOrNull()?.key))
    }
    var directoryInitialized by rememberSaveable(identity.storageKey) { mutableStateOf(chapters.isNotEmpty()) }
    LaunchedEffect(volumes) {
        if (!directoryInitialized && volumes.isNotEmpty()) {
            expandedVolumes = listOf((volumes.firstOrNull { it.items.any { row -> row.current } } ?: volumes.first()).key)
            directoryInitialized = true
        }
    }
    val metadataKeys = remember(directory != null, cacheState.selecting, directoryAvailable, detail != null, directoryRefreshFailure != null) {
        buildList {
            add("identity")
            if (detail != null) {
                add("tags")
                add("introduction")
            } else add("metadata-status")
            if (directory != null) {
                add("directory")
                if (directoryRefreshFailure != null) add("directory-refresh-failure")
            }
            if (directoryAvailable && cacheState.selecting) add("cache-selection")
        }
    }
    val metadataCount = metadataKeys.size
    val directoryCount = if (!directoryAvailable) 0 else if (directory == null) 1 else volumes.sumOf { 1 + if (it.key in expandedVolumes) it.items.size else 0 }
    fun directoryEntry(index: Int): Pair<DetailVolumeGroup, DetailChapterItem?> {
        var remaining = index
        for (volume in volumes) {
            if (remaining == 0) return volume to null
            remaining--
            if (volume.key in expandedVolumes) {
                if (remaining < volume.items.size) return volume to volume.items[remaining]
                remaining -= volume.items.size
            }
        }
        error("Directory index outside visible projection")
    }
    fun itemKey(index: Int): String = when {
        index < metadataCount -> detailPagerItemKey(identity, metadataKeys[index])
        directory == null -> detailPagerItemKey(identity, "directory-status:${index - metadataCount}")
        else -> directoryEntry(index - metadataCount).let { (volume, chapter) ->
            chapter?.let { detailChapterPagerItemKey(identity, detailChapterOccurrenceKey(it)) } ?: detailPagerItemKey(identity, "volume:${volume.key}")
        }
    }
    LaunchedEffect(focusChapterId, visible) {
        if (focusChapterId != null) {
            visible.firstOrNull { it.chapter.contentId == focusChapterId }?.let { item ->
                val volume = volumes.first { group -> group.items.any { it.navigationOrdinal == item.navigationOrdinal } }
                if (volume.key !in expandedVolumes) expandedVolumes += volume.key
                pagerState.moveToAnchor(detailChapterPagerItemKey(identity, detailChapterOccurrenceKey(item)))
                onFocusHandled()
            }
        }
    }
    LaunchedEffect(cacheState.selecting, directoryAvailable) {
        if (directoryAvailable && cacheState.selecting) pagerState.moveToAnchor(detailPagerItemKey(identity, "cache-selection"))
    }
    val boundedModifier = LocalTsuyomiPagerMaxContentHeight.current?.let { modifier.heightIn(max = it) } ?: modifier
    Column(boundedModifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        TsuyomiMeasuredPager(
            itemCount = metadataCount + directoryCount, itemKey = { itemKey(it) }, state = pagerState,
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("book-detail-pages"),
            itemContent = { index ->
                when {
                metadataKeys.getOrNull(index) == "identity" -> if (detail == null) DetailSummaryIdentity(requireNotNull(selectedSummary), coverState)
                    else DetailIdentityModule(detail, coverState, localState, onSetRating, onSearchAuthor,
                    onAddToLibrary, onRequestRemoveFromLibrary, primaryActionEnabled, onOpenDestinations,
                    destinationMenuExpanded, onDestinationMenuExpandedChange, destinationMenuItemCount,
                    destinationMenuItemKey, destinationMenuItemContent)
                detail != null && metadataKeys.getOrNull(index) == "tags" -> DetailTagActionsModule(tags = (localState.localTags + detail.tags).distinct(),
                    enabled = localState.localTagsEditable, mutation = tagMutation, tagEditorOpen = tagEditorOpen,
                    tagDraft = tagDraft, onOpenTagEditor = onOpenTagEditor, onTagDraftChange = onTagDraftChange,
                    onDismissTagEditor = onDismissTagEditor, onConfirmTag = onConfirmTag,
                    sourceSearchTags = detail.tags.toSet(), onSearchTag = onSearchTag)
                detail != null && metadataKeys.getOrNull(index) == "introduction" -> DetailIntroductionModule(detail.description.orEmpty())
                metadataKeys.getOrNull(index) == "metadata-status" -> DetailMetadataStatus(metadataState, onRetryMetadata, onUseOfflineCache,
                    onOpenMetadataVerification, Modifier.fillMaxWidth())
                metadataKeys.getOrNull(index) == "directory-refresh-failure" -> DetailFailure(requireNotNull(directoryRefreshFailure), onRetryDirectory,
                    onUseOfflineCache, onOpenVerification, Modifier.fillMaxWidth())
                metadataKeys.getOrNull(index) == "directory" -> Column {
                    DetailDirectoryHeader(chapters.size, unreadOnly, chapters.isNotEmpty() && localState.completedChaptersKnown, descending,
                        onToggleUnreadOnly, onToggleOrder, unit = requireNotNull(directory).unit)
                    DetailDirectoryCompletenessNote(requireNotNull(directory).complete)
                    DetailUnavailableChapters(requireNotNull(directory))
                }
                metadataKeys.getOrNull(index) == "cache-selection" -> {
                    DetailCacheSelectionToolbar(cacheState, cacheSelectableChapterIds, onCacheAction, remember { FocusRequester() },
                        hasReadableChapters = chapters.isNotEmpty())
                }
                directory == null -> when (directoryState) {
                    is BookScreenState.Failure -> DetailFailure(directoryState, onRetryDirectory, onUseOfflineCache,
                        onOpenVerification, Modifier.fillMaxWidth().height(minOf(280.dp, requireNotNull(LocalTsuyomiPagerMaxContentHeight.current))))
                    else -> StateView(TsuyomiStateKind.LOADING, stringResource(R.string.book_loading_directory),
                        Modifier.fillMaxWidth().height(minOf(240.dp, requireNotNull(LocalTsuyomiPagerMaxContentHeight.current))))
                }
                else -> {
                    val (volume, chapterItem) = directoryEntry(index - metadataCount)
                    if (chapterItem == null) DetailVolumeHeader(volume.title,
                        volume.items.size, volume.key in expandedVolumes, {
                            expandedVolumes = if (volume.key in expandedVolumes) expandedVolumes - volume.key else expandedVolumes + volume.key
                        }, unit = requireNotNull(directory).unit)
                    else {
                        if (cacheState.selecting) DetailCacheChapterRow(chapterItem, cacheState, onCacheAction)
                        else DetailChapterRow(chapterItem, onSelectChapter, chapterItem.chapter.contentId in cacheState.cachedChapterIds)
                    }
                }
            } },
        )
        if (!directoryAvailable && onReadSource != null && localState.progressKnown) {
            TsuyomiButton(stringResource(if (localState.progressChapterId == null)
                R.string.book_start_reading else R.string.book_continue_reading), onReadSource,
                modifier = Modifier.padding(vertical = TsuyomiSpacing.Sm).testTag("detail-reading-fab"))
        }
        if (directoryAvailable && !cacheState.selecting && localState.progressKnown) {
            val savedChapter = chapters.firstOrNull { it.contentId == localState.progressChapterId }
            val readingChapter = savedChapter ?: chapters.firstOrNull()
            if (readingChapter != null) TsuyomiButton(stringResource(if (savedChapter == null) R.string.book_start_reading else R.string.book_continue_reading),
                { onContinueReading(readingChapter) }, modifier = Modifier.padding(vertical = TsuyomiSpacing.Sm).testTag("detail-reading-fab"))
        }
    }
}

@Composable
private fun DetailPagedText(text: String, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium) {
    TsuyomiMeasuredTextPager(text, Modifier.fillMaxWidth(), style = style, fillViewport = false, alwaysShowPageControls = false)
}
