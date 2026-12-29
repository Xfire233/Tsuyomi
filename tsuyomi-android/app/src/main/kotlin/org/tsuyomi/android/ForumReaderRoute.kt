/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import kotlinx.coroutines.launch
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.feature.reader.ForumReaderBinding
import org.tsuyomi.core.preferences.RequestedReaderFlow
import org.tsuyomi.feature.reader.ReaderScreen
import org.tsuyomi.feature.reader.select
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.sourcecontract.ReaderLinkTarget
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

/** Navigation composes the same shared Reader; source transport and catalogue verification stay outside UI. */
@Composable
internal fun ForumReaderRoute(
    entry: NavBackStackEntry,
    owner: SourceRouteOwner,
    navController: NavHostController,
    preferences: PortableReaderPreferences,
    onPreferencesChanged: (PortableReaderPreferences) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val reader = remember(entry, owner.flow) { forumReaderRouteOwner(entry, owner.flow) }
    val summary = reader.summary
    LaunchedEffect(reader, reader.entryAborted) {
        if (reader.entryAborted && navController.currentBackStackEntry === entry) navController.navigateUp()
    }
    val installation = owner.installer.trustedInstalledPackage(summary.identity.sourceId)
    val initialResolved = installation?.takeIf { it.packageSha256 == reader.packageSha }
    val requestedPackageState = produceState<Pair<Boolean, VerifiedHxpPackage?>>(
        (initialResolved != null) to initialResolved, reader, reader.packageSha, installation,
    ) {
        value = (initialResolved != null) to initialResolved
        value = true to owner.installer.resolveInstalledSource(summary.identity.sourceId)
            ?.takeIf { it.packageSha256 == reader.packageSha }
    }
    val requestedPackage = requestedPackageState.value
    val packageInfo = requestedPackage.second
    val renewalPending = entry.savedStateHandle.get<Long>(NativeReadRenewalRetryKey)?.let { it > 0L } == true
    val readVerification = reader.readVerification
    LaunchedEffect(packageInfo, readVerification) {
        if (packageInfo != null && readVerification != null && owner.autoRenewNativeRead(packageInfo, readVerification,
                { reader.readVerification === readVerification && !reader.isRetired }, reader::clearReadVerification, entry.id)) reader.beginRenewal()
    }
    NativeReadRenewalRetry(owner, entry, packageInfo) {
        owner.beginExplicitNativeRead()
        reader.retryAfterRenewal(scope, packageInfo) { partition -> owner.coverCacheState(packageInfo, partition) }
    }
    // An unresolved package is not evidence that the activity's media authority disappeared.
    val mediaOwner = packageInfo?.let(owner.flow::sourceMediaSession)
    val cache = remember(owner, reader, requestedPackage.first, packageInfo, installation,
        reader.credentialPartition, owner.credentialGeneration, mediaOwner, owner.flow.mediaOwnerGeneration,
        owner.flow.mediaRetirement, owner.flow.modern.authorityGeneration) {
        if (requestedPackage.first) owner.coverCacheState(packageInfo, reader.credentialPartition)
        else SourceCoverCacheState.Empty
    }
    reader.bindMedia(cache)
    DisposableEffect(reader) {
        onDispose {
            reader.cancelPreload()
            if (!owner.hasNativeReadVerificationFrom(entry.id)) reader.release()
        }
    }
    LaunchedEffect(reader, requestedPackage.first, packageInfo?.packageSha256) {
        if (requestedPackage.first && !renewalPending && !reader.awaitingRenewal && reader.readVerification == null &&
            (packageInfo == null || entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) != packageInfo.packageSha256)) reader.start(packageInfo)
    }
    LaunchedEffect(reader, requestedPackage.first, packageInfo?.packageSha256,
        owner.credentialGeneration, owner.flow.modern.authorityGeneration) {
        if (requestedPackage.first && !renewalPending) reader.invalidateIfRetired(packageInfo)
    }
    val state = reader.state
    val bookmarks by remember(summary.identity, owner.flow) { owner.flow.observeBookmarks(summary.identity) }
        .collectAsStateWithLifecycle(initialValue = null)
    val preferenceContext = LocalContext.current
    val preferencesRepository = (LocalContext.current.applicationContext as TsuyomiApplication).readerPreferencesRepository
    val requestedFlow by remember(summary.identity, preferencesRepository, preferences.flow) {
        preferencesRepository.requestedFlow(summary.identity, preferences)
    }.collectAsStateWithLifecycle(initialValue = null)
    // Only hydrated presentation may open the entry. Keep admitted values during later refreshes.
    var admittedFlow by remember(reader) { mutableStateOf<RequestedReaderFlow?>(null) }
    var admittedBookmarks by remember(reader) { mutableStateOf<List<ReaderLocator>?>(null) }
    val presentationFlow = requestedFlow ?: admittedFlow
    val presentationBookmarks = bookmarks ?: admittedBookmarks
    val presentationReady = admittedFlow != null && admittedBookmarks != null ||
        requestedPackage.first && !reader.initialLoading && requestedFlow != null && bookmarks != null
    SideEffect {
        if (presentationReady && state?.document != null) {
            requestedFlow?.let { admittedFlow = it }
            bookmarks?.let { admittedBookmarks = it }
        }
    }
    val uriHandler = LocalUriHandler.current
    var externalLinkFailed by rememberSaveable { mutableStateOf(false) }
    val documentGeneration = state?.documentGeneration ?: 0L
    val imageGeneration = reader.imageGeneration
    val adjacentPreloadEnabled = org.tsuyomi.core.display.LocalDisplayEnvironment.current.effectiveProfile !=
        org.tsuyomi.core.display.DisplayProfile.EINK
    val routeLifecycle by entry.lifecycle.currentStateFlow.collectAsState()
    fun activeReader() = entry.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && navController.currentBackStackEntry === entry
    ReaderStorageFeedback(owner.flow, reader, documentGeneration) {
        activeReader() && reader.state?.documentGeneration == documentGeneration
    }
    suspend fun notifyIfMounted() {
        if (activeReader() && reader.state?.documentGeneration == documentGeneration) owner.notifyLibraryChanged()
    }
    LaunchedEffect(reader, routeLifecycle) {
        if (!activeReader()) reader.cancelPreload()
    }
    val admittedCover = state?.cover as? org.tsuyomi.shared.sourcecontract.ForumCoverEvidence.Present
    LaunchedEffect(reader, routeLifecycle, renewalPending, documentGeneration, reader.mountedDocumentGeneration, reader.initialLoading, state?.loading,
        state?.failure, reader.mountedFailure, bookmarks != null, requestedFlow != null, adjacentPreloadEnabled,
        cache.packageRevision, cache.credentialRevision, admittedCover?.url, admittedCover?.purpose) {
        val settled = !reader.initialLoading && state?.loading == false && state.failure == null &&
            reader.mountedFailure == null && bookmarks != null && requestedFlow != null
        if (settled && admittedCover != null && summary.coverUrl.isNullOrBlank()) {
            owner.flow.modern.adoptCover(summary.copy(coverUrl = admittedCover.url, coverPurpose = admittedCover.purpose))
        }
        if (settled && activeReader()) owner.flow.commitForumObservation(reader::flushMountedObservation, ::notifyIfMounted)
        reader.preloadAdjacent(scope, enabled = settled && adjacentPreloadEnabled && !renewalPending,
            cache = cache, isActive = ::activeReader)
    }
    ReaderScreen(
        bookIdentity = summary.identity,
        document = state?.document,
        presentationReady = presentationReady,
        loading = !requestedPackage.first || reader.initialLoading || state?.loading == true ||
            (state?.document != null && (bookmarks == null || requestedFlow == null)),
        failure = reader.mountedFailure,
        restoredLocator = state?.locator,
        restorationGeneration = documentGeneration,
        navigationTargets = emptyList(), // The typed forum binding is the sole navigation projection.
        currentContentId = state?.document?.identity?.contentId.orEmpty(),
        bookmarks = presentationBookmarks.orEmpty(),
        onToggleBookmark = { locator -> scope.launch { preferenceContext.withImportMutationFeedback { owner.flow.toggleBookmark(locator) } } },
        onSelectBookmark = { locator -> reader.selectLocator(scope, locator) },
        onReturnToOrigin = { locator -> reader.selectLocator(scope, locator) },
        onRemoveBookmark = { locator -> scope.launch { preferenceContext.withImportMutationFeedback { owner.flow.removeBookmark(locator) } } },
        requestedFlow = presentationFlow?.flow ?: preferences.flow ?: "scroll",
        hasFlowOverride = presentationFlow?.overridden == true,
        onFlowOverrideChanged = { requested -> scope.launch { preferenceContext.withImportMutationFeedback { preferencesRepository.setFlowOverride(summary.identity, requested) } } },
        onSelectContent = { target -> state?.let { snapshot ->
            ForumReaderBinding(snapshot) { action -> reader.dispatch(scope, action) }.select(target)
        } },
        onNavigateLink = { target -> when (target) {
            is ReaderLinkTarget.Internal -> reader.navigateLink(scope, target)
            is ReaderLinkTarget.ExternalHttps -> try { uriHandler.openUri(target.url) }
                catch (_: Exception) { externalLinkFailed = true }
        } },
        onNavigateUp = { navController.navigateUp() },
        imageStore = reader.imageStore,
        imageVisibilityGeneration = imageGeneration,
        onImageVisible = { block -> if (presentationReady && reader.imageGeneration == imageGeneration) reader.loadImage(block, cache, scope) },
        onRetryImage = { block -> if (presentationReady && reader.imageGeneration == imageGeneration) reader.loadImage(block, cache, scope, retry = true) },
        onImageHidden = { reader.hideImage(it, imageGeneration) },
        onLocatorChanged = { locator, precision ->
            if (bookmarks != null && requestedFlow != null) scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                owner.flow.commitForumObservation({ reader.commitObservation(locator, precision, documentGeneration) }, ::notifyIfMounted)
            }
        },
        onChapterCompleted = { chapterId ->
            reader.submitCompletion(chapterId, documentGeneration) {
                owner.flow.withReaderStorageFeedback(committed = true, write = ::notifyIfMounted)
            }
        },
        preferences = preferences,
        onPreferencesChanged = onPreferencesChanged,
        onDismissFailure = { reader.dismissFailure() },
        onRetry = {
            owner.beginExplicitNativeRead()
            if (reader.awaitingRenewal) reader.retryAfterRenewal(scope, packageInfo) { partition -> owner.coverCacheState(packageInfo, partition) }
            else reader.retry(scope, packageInfo, offline = false)
        },
        onRefresh = if (packageInfo != null) ({
            owner.beginExplicitNativeRead()
            reader.retry(scope, packageInfo, offline = false)
        }) else null,
        onUseOfflineCache = {
            owner.beginExplicitNativeRead()
            if (reader.awaitingRenewal) reader.retryAfterRenewal(scope, packageInfo, offline = true) { partition -> owner.coverCacheState(packageInfo, partition) }
            else reader.retry(scope, packageInfo, offline = true)
        },
        onOpenVerification = {
            val capability = reader.readVerification
            if (packageInfo != null && capability != null) {
                reader.beginRenewal()
                owner.navigateToNativeReadVerification(packageInfo, capability,
                    { reader.readVerification === capability && !reader.isRetired }, reader::clearReadVerification)
            } else {
                reader.release()
                // Login returns to source-qualified Detail, never to a closed Reader with stale credential arguments.
                navController.popBackStack()
                owner.navigateToVerification()
            }
        },
        forum = state?.let { ForumReaderBinding(it) { action -> reader.dispatch(scope, action) } },
        retryEnabled = !reader.isRetired,
        offlineCacheEnabled = !reader.isRetired,
    )
    if (externalLinkFailed) TsuyomiDialog(
        title = stringResource(R.string.publication_external_link_title), text = stringResource(R.string.publication_external_unavailable),
        onDismissRequest = { externalLinkFailed = false }, confirmLabel = stringResource(R.string.publication_close),
        onConfirm = { externalLinkFailed = false },
    )
}
