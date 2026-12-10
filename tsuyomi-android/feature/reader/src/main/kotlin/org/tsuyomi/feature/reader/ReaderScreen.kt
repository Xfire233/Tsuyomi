/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.components.StateView
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiInlineLoadingIndicator
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.ui.components.TsuyomiStateKind
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.reader.ui.ReaderSurface
import org.tsuyomi.shared.sourcecontract.ReaderNavigationCountUnit
import org.tsuyomi.reader.engine.ReaderAdjacentNavigation
import org.tsuyomi.reader.ui.rememberReaderAuxiliarySheetState
import org.tsuyomi.reader.ui.rememberReaderReturnAnchorState
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException

suspend fun precomputeReaderLayoutItems(
    context: android.content.Context,
    document: ReaderDocument,
    showPostHeaders: Boolean = true,
    postPresentation: List<org.tsuyomi.shared.sourcecontract.ForumPostPresentation> = emptyList(),
) = org.tsuyomi.reader.ui.precomputeReaderLayoutItems(context, document, showPostHeaders, postPresentation)

@Composable
fun ReaderScreen(
    document: ReaderDocument?,
    bookIdentity: BookIdentity?,
    loading: Boolean,
    failure: SourceException?,
    restoredLocator: ReaderLocator?,
    restorationGeneration: Long,
    navigationTargets: List<ReaderNavigationTarget>,
    currentContentId: String,
    bookmarks: List<ReaderLocator>,
    onToggleBookmark: (ReaderLocator) -> Unit,
    onSelectBookmark: (ReaderLocator) -> Unit,
    onReturnToOrigin: (ReaderLocator) -> Unit,
    onRemoveBookmark: (ReaderLocator) -> Unit,
    requestedFlow: String,
    hasFlowOverride: Boolean,
    onFlowOverrideChanged: (String?) -> Unit,
    onSelectContent: (ReaderNavigationTarget) -> Unit,
    onNavigateLink: (org.tsuyomi.shared.sourcecontract.ReaderLinkTarget) -> Unit,
    onNavigateUp: () -> Unit,
    imageStates: Map<String, CoverUiState>,
    onImageVisible: (ReaderBlock.Image) -> Unit,
    onRetryImage: (ReaderBlock.Image) -> Unit,
    onLocatorChanged: (ReaderLocator, LocatorPrecision) -> Unit,
    modifier: Modifier = Modifier,
    navigationCountUnit: ReaderNavigationCountUnit = ReaderNavigationCountUnit.CHAPTER,
    onChapterCompleted: (String) -> Unit = {},
    preferences: PortableReaderPreferences = PortableReaderPreferences(
        flow = "scroll",
        fontScale = 1.0,
        lineHeight = 1.5,
        theme = "paper",
    ),
    onPreferencesChanged: (PortableReaderPreferences) -> Unit = {},
    onRetry: () -> Unit,
    onUseOfflineCache: () -> Unit,
    onOpenVerification: () -> Unit,
    onImageHidden: (ReaderBlock.Image) -> Unit = {},
    imageVisibilityGeneration: Long = 0L,
    onSelectAdjacentContent: ((ReaderNavigationTarget, Boolean) -> Unit)? = null,
    onDismissFailure: () -> Unit = {},
    forum: ForumReaderBinding? = null,
    retryEnabled: Boolean = true,
    offlineCacheEnabled: Boolean = true,
    /** Required entry restoration is an admission barrier, unlike a mounted-document refresh. */
    presentationReady: Boolean = true,
    verificationAvailable: Boolean = true,
    adjacentNavigation: ReaderAdjacentNavigation? = null,
    chapterContentComplete: Boolean = true,
    chapterCompletionEnabled: Boolean = chapterContentComplete,
    segmentedContent: Boolean = false,
    dualPageLeadingSkip: Int = 0,
    onMountedLocator: ((ReaderLocator, LocatorPrecision) -> Unit)? = null,
    contentPositionLabel: ((ReaderLocator) -> String?)? = null,
    onRefresh: (() -> Unit)? = null,
) {
    val auxiliarySheetState = rememberReaderAuxiliarySheetState(bookIdentity)
    val returnAnchorState = rememberReaderReturnAnchorState(bookIdentity)
    require(forum == null || forum.state.lease.book == bookIdentity && forum.state.document == document) {
        "Forum binding must name the mounted Reader book/document"
    }
    LaunchedEffect(failure) {
        if (failure != null) returnAnchorState.navigationFailed()
    }
    val physicalSectionTitle = stringResource(R.string.reader_forum_physical_directory)
    val ownerSectionTitle = stringResource(R.string.reader_forum_owner_directory)
    val forumNavigationTargets = remember(forum?.state?.retired, forum?.state?.catalogueEnabled,
        forum?.state?.navigation?.catalogueEntries, forum?.state?.acceptedCatalogue?.entries,
        forum?.state?.storyBoundary?.lease?.threadId, forum?.state?.capabilities?.repliesMode,
        physicalSectionTitle, ownerSectionTitle) {
        forum?.navigationTargets(physicalSectionTitle, ownerSectionTitle)
    }
    val chapterLoading = loading || forum?.state?.loading == true
    when {
        !presentationReady && document != null || loading && document == null -> ReaderRouteState(onNavigateUp, modifier) {
            StateView(
                kind = TsuyomiStateKind.LOADING,
                title = stringResource(R.string.reader_loading_chapter),
                modifier = Modifier.fillMaxSize(),
            )
        }
        document != null -> Box(modifier) {
            ReaderSurface(
                document = document,
            auxiliarySheetState = auxiliarySheetState,
            restoredLocator = restoredLocator,
            restorationGeneration = restorationGeneration,
            onLocatorChanged = { locator, precision ->
                forum?.let { binding -> binding.onAction(ForumReaderAction.ObservedLocator(binding.state.documentGeneration, document, locator, precision)) }
                onLocatorChanged(locator, precision)
            },
            onMountedLocator = forum?.let { binding -> { locator, precision ->
                binding.onAction(ForumReaderAction.ObservedLocator(binding.state.documentGeneration, document, locator, precision))
            } } ?: onMountedLocator,
            navigationTargets = forumNavigationTargets ?: navigationTargets,
            navigationCountUnit = forum?.navigationCountUnit ?: navigationCountUnit,
            currentContentId = forum?.currentNavigationId() ?: currentContentId,
            bookmarks = bookmarks,
            onToggleBookmark = onToggleBookmark,
            onSelectBookmark = onSelectBookmark,
            onRemoveBookmark = onRemoveBookmark,
            requestedFlow = requestedFlow,
            hasFlowOverride = hasFlowOverride,
            onFlowOverrideChanged = onFlowOverrideChanged,
            onNavigateLink = onNavigateLink,
            onSelectContent = { target -> if (forum != null) forum.select(target) else onSelectContent(target) },
            onSelectAdjacentContent = onSelectAdjacentContent,
            chapterNavigationEnabled = !chapterLoading && failure == null && forum?.state?.retired != true,
            directoryControls = if (forum != null) ({ dismissDirectory -> ForumReaderDirectoryControls(forum, dismissDirectory) }) else null,
            showPostHeaders = forum?.state?.let { it.repliesEnabled || it.ownerHeaderVisible } ?: true,
            postPresentation = forum?.state?.postPresentation.orEmpty(),
            adjacentNavigation = forum?.adjacentNavigation() ?: adjacentNavigation,
            chapterContentComplete = forum?.chapterContentComplete() ?: chapterContentComplete,
            chapterCompletionEnabled = forum?.chapterContentComplete() ?: chapterCompletionEnabled,
            segmentedContent = segmentedContent,
            dualPageLeadingSkip = dualPageLeadingSkip,
            contentPositionLabel = contentPositionLabel,
            storyEndLabel = when {
                forum != null && !forum.state.rootOnly && !forum.chapterContentComplete() -> stringResource(R.string.reader_forum_chapter_boundary_unresolved)
                forum?.state?.storyEnded == true -> stringResource(R.string.reader_forum_story_completed)
                forum?.state?.rootOnly == true && forum.state.storyBoundary == null -> stringResource(R.string.reader_forum_boundary_unresolved)
                else -> null
            },
            onSelectPost = forum?.let { binding -> { pid: String -> binding.onAction(ForumReaderAction.SelectPost(pid)) } },
            onNavigateUp = onNavigateUp,
            onRefresh = onRefresh,
            onChapterCompleted = onChapterCompleted,
            imageStates = imageStates,
            onImageVisible = onImageVisible,
            onImageHidden = onImageHidden,
            imageVisibilityGeneration = imageVisibilityGeneration,
            onRetryImage = onRetryImage,
            modifier = Modifier.fillMaxSize(),
            preferences = preferences,
            onPreferencesChanged = onPreferencesChanged,
            returnAnchorState = returnAnchorState,
            onReturnToOrigin = onReturnToOrigin,
            )
            if (chapterLoading) {
                TsuyomiInlineLoadingIndicator(
                    text = stringResource(R.string.reader_loading_chapter),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = TsuyomiSpacing.Md)
                        .testTag("reader-chapter-loading-indicator"),
                )
            }
        }
        failure != null -> ReaderRouteState(onNavigateUp, modifier) {
            val message = stringResource(readerFailureMessage(failure.code))
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(R.string.reader_chapter_failure))
                Text(message)
                TsuyomiButton(
                    text = stringResource(R.string.reader_retry),
                    onClick = onRetry,
                    enabled = retryEnabled,
                    modifier = Modifier.padding(top = 16.dp),
                )
                TsuyomiButton(
                    text = stringResource(R.string.reader_offline),
                    onClick = onUseOfflineCache,
                    enabled = offlineCacheEnabled,
                    modifier = Modifier.padding(top = 8.dp),
                    style = TsuyomiButtonStyle.SECONDARY,
                )
                if (verificationAvailable && (failure.code == SourceErrorCode.SESSION_REQUIRED || failure.code == SourceErrorCode.VERIFICATION_REQUIRED)) {
                    TsuyomiButton(
                        text = stringResource(R.string.reader_open_verification),
                        onClick = onOpenVerification,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        else -> ReaderRouteState(onNavigateUp, modifier) {
            StateView(
                kind = TsuyomiStateKind.EMPTY,
                title = stringResource(R.string.reader_no_document),
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
    forum?.let { ForumReaderDialogs(it, sourceFailureOwnedExternally = failure != null) }
    if (presentationReady && document != null && failure != null && !loading) {
        TsuyomiDialog(
            title = stringResource(R.string.reader_chapter_failure),
            text = stringResource(readerFailureMessage(failure.code)),
            body = {
                val needsVerification = verificationAvailable && (failure.code == SourceErrorCode.SESSION_REQUIRED || failure.code == SourceErrorCode.VERIFICATION_REQUIRED)
                if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
                    TsuyomiMeasuredPager(
                        itemCount = if (needsVerification) 2 else 1,
                        itemKey = { index -> "reader-failure:${failure.diagnostic.correlationId}:$index" },
                        itemContent = { index ->
                            when (index) {
                                0 -> TsuyomiButton(
                                    text = stringResource(R.string.reader_offline),
                                    onClick = onUseOfflineCache,
                                    enabled = offlineCacheEnabled,
                                    style = TsuyomiButtonStyle.SECONDARY,
                                )
                                else -> TsuyomiButton(
                                    text = stringResource(R.string.reader_open_verification),
                                    onClick = onOpenVerification,
                                )
                            }
                        },
                        modifier = Modifier.weight(1f, fill = false),
                        fillViewport = false,
                    )
                } else {
                    TsuyomiButton(
                        text = stringResource(R.string.reader_offline),
                        onClick = onUseOfflineCache,
                        enabled = offlineCacheEnabled,
                        style = TsuyomiButtonStyle.SECONDARY,
                    )
                    if (needsVerification) {
                        TsuyomiButton(
                            text = stringResource(R.string.reader_open_verification),
                            onClick = onOpenVerification,
                        )
                    }
                }
            },
            onDismissRequest = onDismissFailure,
            confirmLabel = stringResource(R.string.reader_retry),
            onConfirm = onRetry,
            confirmEnabled = retryEnabled,
            dismissLabel = stringResource(android.R.string.cancel),
        )
    }
}

private fun readerFailureMessage(code: SourceErrorCode): Int = when (code) {
    SourceErrorCode.NETWORK_TIMEOUT,
    SourceErrorCode.NETWORK_OFFLINE,
    SourceErrorCode.NETWORK_REDIRECT_DISALLOWED,
    SourceErrorCode.NETWORK_RESPONSE_TOO_LARGE,
    SourceErrorCode.RATE_LIMITED -> R.string.reader_failure_network
    SourceErrorCode.ORIGIN_NOT_GRANTED -> R.string.reader_failure_permission
    SourceErrorCode.ACCESS_DENIED -> R.string.reader_failure_access_denied
    SourceErrorCode.SESSION_REQUIRED -> R.string.reader_failure_login
    SourceErrorCode.VERIFICATION_REQUIRED -> R.string.reader_failure_verification
    SourceErrorCode.EMPTY_SOURCE_RESPONSE -> R.string.reader_failure_content_missing
    SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
    SourceErrorCode.INVALID_SEARCH_INPUT,
    SourceErrorCode.SEARCH_CURSOR_EXPIRED,
    SourceErrorCode.SEARCH_UPGRADE_REQUIRED,
    SourceErrorCode.SEARCH_RECOVERY_EXPIRED -> R.string.reader_failure_source
    SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
    SourceErrorCode.EXTENSION_TIMEOUT,
    SourceErrorCode.EXTENSION_CANCELLED -> R.string.reader_failure_runtime
}

@Composable
private fun ReaderRouteState(
    onNavigateUp: () -> Unit,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    Column(modifier.fillMaxSize()) {
        if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.STANDARD) {
            TsuyomiTopBar(
                title = stringResource(R.string.reader_title),
                onNavigateUp = onNavigateUp,
            )
        }
        Column(Modifier.weight(1f), content = { content() })
    }
}
