/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import androidx.activity.compose.BackHandler
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.runtime.DisposableEffect
import org.tsuyomi.core.ui.components.TsuyomiDialog
import androidx.compose.material3.Text
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import org.tsuyomi.shared.sourcecontract.ReaderLinkTarget
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.tsuyomi.core.preferences.RequestedReaderFlow
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.source.extensionmanager.RemoteOperation
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.feature.book.BookDetailScreen
import org.tsuyomi.feature.book.BookDestinationMenu
import org.tsuyomi.feature.book.bookDestinationMenuItemCount
import org.tsuyomi.feature.book.bookDestinationMenuItemKey
import org.tsuyomi.feature.book.DetailCollectionDestination
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.book.BookDetailContent
import org.tsuyomi.feature.book.BookDirectory
import org.tsuyomi.feature.book.BookScreenState
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.feature.browse.BrowsePublisherIdentity
import org.tsuyomi.feature.browse.BrowseInstalledSource
import org.tsuyomi.feature.browse.BrowseCatalogAction
import org.tsuyomi.feature.browse.BrowseSourceAction
import org.tsuyomi.feature.browse.BrowseScreen
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.feature.browse.SourceHomeScreen
import org.tsuyomi.feature.library.RemoteLibraryScreen
import org.tsuyomi.feature.reader.ReaderScreen
import org.tsuyomi.feature.library.RemoteLibraryViewState
import org.tsuyomi.feature.search.SearchScreen
import org.tsuyomi.feature.search.SearchAction
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.backup.PortableReaderPreferences

internal fun NavGraphBuilder.sourceRoutes(
    navController: NavHostController,
    owner: SourceRouteOwner,
    libraryFlow: LibraryFlowController,
    readerPreferences: PortableReaderPreferences,
    onReaderPreferencesChanged: (PortableReaderPreferences) -> Unit,
    detailChrome: @Composable (SourceDetailRouteOwner, VerifiedHxpPackage?, NavBackStackEntry) -> Unit,
    onExactChapterCompleted: suspend (BookIdentity.Remote) -> Unit,
    onRequestRemoveFromLibrary: () -> Unit,
    localBook: LocalBookFlow,
    publicationImports: PublicationImportCoordinator,
    sourceHomeList: Boolean,
) {
    browseRoute(navController, owner)
    sourceHomeRoute(navController, owner, sourceHomeList)
    modernAccountRoutes(owner, navController)
    remoteLibraryRoute(navController, owner, libraryFlow)
    searchRoute(owner)
    detailRoute(
        navController = navController,
        owner = owner,
        detailChrome = detailChrome,
        libraryFlow = libraryFlow,
        onRequestRemoveFromLibrary = onRequestRemoveFromLibrary,
        localBook = localBook,
        publicationImports = publicationImports,
    )
    readerRoute(
        navController,
        owner,
        readerPreferences,
        onReaderPreferencesChanged,
        onExactChapterCompleted,
        localBook,
        publicationImports,
    )
    verificationRoutes(navController, owner)
}

/** Reattach after each foreground return: removing a SavedStateHandle key detaches its old flow. */
@Composable
internal fun NativeReadRenewalRetry(owner: SourceRouteOwner, entry: NavBackStackEntry, packageInfo: VerifiedHxpPackage?, retry: suspend () -> Unit) {
    val retryCurrent by rememberUpdatedState(retry)
    LaunchedEffect(owner, entry, packageInfo?.packageSha256, packageInfo?.effectiveGrantFingerprint) {
        entry.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            entry.savedStateHandle.getStateFlow(NativeReadRenewalRetryKey, 0L).collect { token ->
                if (token > 0L && packageInfo != null &&
                    entry.savedStateHandle.remove<Long>(NativeReadRenewalRetryKey) == token)
                    owner.consumeNativeReadRenewalRetry(entry.id, token, packageInfo, retryCurrent)?.invoke()
            }
        }
    }
}

private fun NavGraphBuilder.browseRoute(navController: NavHostController, owner: SourceRouteOwner) {
    appDestination(Routes.Browse) {
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val uriHandler = LocalUriHandler.current
        var sourceOpening by remember { mutableStateOf(false) }
        val packageInfo = owner.installer.activePackage
        val displayedApprovalDigest = (owner.installer.state as? BrowseUiState.Approval)?.packageSha256
        BrowseScreen(
            state = owner.installer.state,
            managementRevision = owner.installer.managementRevision,
            unavailableSourceIds = owner.installer.unavailableSourceIds,
            installedSources = owner.installer.installedPackages.map { verified ->
                BrowseInstalledSource(
                    sourceId = verified.manifest.sourceId.value,
                    name = verified.manifest.displayName,
                    version = verified.manifest.version.original,
                    summary = verified.manifest.summary,
                    homeAvailable = verified.hasSourceHome,
                    remoteLibraryAvailable = verified.hasWebsiteFavorites,
                    verificationAvailable = verified.manifest.capabilities.webLogin.enabled,
                    effectiveCapabilities = verified.effectiveCapabilities,
                    sourceEnabled = owner.installer.sourcePolicies[verified.manifest.sourceId.value]?.sourceEnabled == true,
                    favoritesPullEnabled = owner.installer.sourcePolicies[verified.manifest.sourceId.value]?.favoritesPullEnabled == true,
                    optionsLoaded = verified.manifest.sourceId.value in owner.installer.sourcePolicies,
                    optionsWorking = verified.manifest.sourceId.value in owner.installer.sourceOptionsWorking,
                    optionsError = verified.manifest.sourceId.value in owner.installer.sourceOptionsErrors,
                    publisherIdentity = if (verified.publisherTrust == org.tsuyomi.source.extensionmanager.PublisherTrust.LOCAL_UNSIGNED) {
                        BrowsePublisherIdentity.LOCAL_UNSIGNED
                    } else {
                        BrowsePublisherIdentity.SIGNED
                    },
                )
            },
            onRequestImport = owner::requestImport,
            onSourceOptionChange = { sourceId, enabled, favoritesPull ->
                scope.launch(Dispatchers.Main.immediate) { owner.setSourceOption(sourceId, enabled, favoritesPull) }
            },
            catalog = owner.installer.catalog.state,
            onCatalogAction = { action ->
                when (action) {
                    BrowseCatalogAction.Refresh -> scope.launch { owner.installer.catalog.refresh() }
                    is BrowseCatalogAction.Install -> scope.launch {
                        owner.installer.catalog.install(action.sourceId, action.repositoryId)
                    }
                    is BrowseCatalogAction.InspectSubscription -> scope.launch {
                        owner.installer.catalog.inspectSubscription(action.link)
                    }
                    BrowseCatalogAction.ConfirmSubscription -> scope.launch { owner.installer.catalog.confirmSubscription() }
                    BrowseCatalogAction.CancelSubscription -> owner.installer.catalog.cancelSubscription()
                    is BrowseCatalogAction.RemoveSubscription -> scope.launch {
                        owner.installer.catalog.removeSubscription(action.repositoryId)
                    }
                    is BrowseCatalogAction.SetSubscriptionEnabled -> scope.launch {
                        owner.installer.catalog.setSubscriptionEnabled(action.repositoryId, action.enabled)
                    }
                    is BrowseCatalogAction.OpenSourceCode -> try {
                        uriHandler.openUri(action.url)
                    } catch (_: IllegalArgumentException) {
                        Toast.makeText(context, R.string.source_repository_no_browser, Toast.LENGTH_LONG).show()
                    }
                }
            },
            onSourceAction = { action ->
                if (!sourceOpening) {
                    sourceOpening = true
                scope.launch(Dispatchers.Main.immediate) {
                    try {
                    if (action is BrowseSourceAction.Uninstall) {
                        owner.uninstallSource(action.sourceId, action.managementRevision)
                        return@launch
                    }
                    val sourceId = when (action) {
                        is BrowseSourceAction.OpenHome -> action.sourceId
                        is BrowseSourceAction.Search -> action.sourceId
                        is BrowseSourceAction.OpenRemoteLibrary -> action.sourceId
                        is BrowseSourceAction.Uninstall -> action.sourceId
                    }
                    if (action is BrowseSourceAction.Search) {
                        owner.openSourceSearch(sourceId)
                        return@launch
                    }
                    val selected = owner.installer.activateInstalledSource(sourceId)
                    if (selected != null) when (action) {
                        is BrowseSourceAction.OpenHome -> if (selected.hasSourceHome) {
                            owner.navigateToSourceHome()
                        } else {
                            owner.openInstalledSource()
                        }
                        is BrowseSourceAction.Search -> owner.openInstalledSource()
                        is BrowseSourceAction.OpenRemoteLibrary -> owner.openRemoteLibrary()
                        is BrowseSourceAction.Uninstall -> Unit
                    }
                    } finally {
                        sourceOpening = false
                    }
                }
                }
            },
            onApproveInstall = { allowDowngrade, allowLegacyMigration, allowNonOfficial ->
                scope.launch {
                    if (displayedApprovalDigest != null) owner.installer.approve(
                        allowDowngrade, allowLegacyMigration, allowNonOfficial, displayedApprovalDigest,
                    )
                }
            },
            onApproveUnsigned = { allowDowngrade, allowRisk, allowTransition ->
                scope.launch {
                    if (displayedApprovalDigest != null) owner.installer.approve(
                        allowDowngrade = allowDowngrade,
                        allowUnsignedRisk = allowRisk,
                        allowUnsignedIdentityTransition = allowTransition,
                        expectedPackageSha256 = displayedApprovalDigest,
                    )
                }
            },
            onDismissApproval = owner.installer::dismissApproval,
            onDismissFailure = owner.installer::dismissFailure,
            onProvidePublisherKey = { publicKey -> scope.launch { owner.installer.providePublisherKey(publicKey) } },
            onDismissPublisherKey = owner.installer::dismissApproval,
        )
    }
}

private const val SourceHomeFiltersExpandedKey = "source.home.filters.expanded"

private fun NavGraphBuilder.sourceHomeRoute(
    navController: NavHostController,
    owner: SourceRouteOwner,
    list: Boolean,
) {
    appDestination(Routes.SourceHome) { entry ->
        val scope = rememberCoroutineScope()
        val flow = owner.flow
        val packageInfo = owner.installer.activePackage
        if (packageInfo != null && !owner.installer.isSourceEnabled(packageInfo.manifest.sourceId.value)) {
            SourceDisabledState(navController)
            return@appDestination
        }
        if (packageInfo?.sourcePolicy?.home != null) {
            ModernSourceHome(owner, navController, packageInfo, entry, list && packageInfo.hasSourceHomeLayouts)
            return@appDestination
        }
        val activeRevision = packageInfo?.packageSha256
        val filtersExpanded by entry.savedStateHandle
            .getStateFlow(SourceHomeFiltersExpandedKey, false)
            .collectAsStateWithLifecycle()
        fun loader(
            offlineOnly: Boolean,
            useNormalizedCache: Boolean = true,
        ): suspend (Map<String, String>, String?) -> Result<org.tsuyomi.shared.sourcecontract.SourceHomePage> =
            { filters, cursor ->
                if (packageInfo == null) {
                    Result.failure(IllegalStateException("source-not-installed"))
                } else {
                    flow.loadHome(
                        selectedFilters = filters,
                        cursor = cursor,
                        offlineOnly = offlineOnly,
                        useNormalizedCache = useNormalizedCache,
                    )
                }
            }
        val load = loader(offlineOnly = false)
        val refreshLoad = loader(offlineOnly = false, useNormalizedCache = false)
        val loadOffline = loader(offlineOnly = true)

        LaunchedEffect(packageInfo?.manifest?.sourceId?.value, activeRevision, owner.credentialGeneration) {
            packageInfo?.let { selected ->
                val opened = flow.openHome(selected)
                if (opened != SourceSessionOpenResult.SUPERSEDED && opened != SourceSessionOpenResult.UNAVAILABLE) {
                    flow.home.ensureInitial(selected.manifest.sourceId.value, activeRevision, load)
                }
            }
        }
        BackHandler(
            enabled = (flow.homeState as? org.tsuyomi.feature.browse.SourceHomeViewState.Content)
                ?.featureOpen == true,
        ) {
            owner.navigateBackFromHomeFeature()
        }


        SourceHomeScreen(
            sourceName = packageInfo?.manifest?.displayName.orEmpty(),
            state = flow.homeState,
            filtersExpanded = filtersExpanded,
            onFiltersExpandedChange = { entry.savedStateHandle[SourceHomeFiltersExpandedKey] = it },
            onSelectPrimary = { value -> flow.home.selectPrimary(value, load) },
            onSelectFilters = { filters -> flow.home.selectFilters(filters, load) },
            onRefresh = { flow.home.refresh(refreshLoad) },
            onLoadMore = { flow.home.append(load) },
            onPreviousPage = flow.home::previousCursorPage,
            onNextPage = { flow.home.nextCursorPage(load) },
            onRetryReplacement = { flow.home.retryReplacement(refreshLoad) },
            onUseOfflineCache = { flow.home.useOfflineCache(loadOffline) },
            onOpenBook = { book ->
                scope.launch(Dispatchers.Main.immediate) {
                    owner.flow.prepareBook(book)
                    navController.navigateToBookRoute(Routes.Detail)
                }
            },
            onOpenFeature = { feature -> flow.home.openFeature(feature, load) },
            onOpenVerification = { navController.navigate(Routes.VerifiedHomePage) },
            onScrollPositionChanged = flow.home::updateScrollPosition,
            coverState = { book -> flow.coverState(book) },
            onCoverVisibility = flow::setCoverVisible,
        )
    }
}


private fun NavGraphBuilder.remoteLibraryRoute(
    navController: NavHostController,
    owner: SourceRouteOwner,
    libraryFlow: LibraryFlowController,
) {
    listOf(Routes.RemoteLibrary, Routes.LibraryMirror, Routes.LibraryMirrorFolder).forEach { routePattern ->
        appDestination(routePattern) { entry ->
        val scope = rememberCoroutineScope()
        val mirrorBindingId = entry.arguments?.getString("bindingId")
        val mirrorTargetId = entry.arguments?.getString("targetId")
        val modernPackage = owner.installer.trustedInstalledPackages.firstOrNull {
            it.manifest.sourceId.value == (mirrorBindingId ?: owner.installer.activePackage?.manifest?.sourceId?.value)
        }
        if (modernPackage?.sourcePolicy?.favorites != null) {
            ModernSourceMirror(owner, navController, modernPackage, entry)
            return@appDestination
        }
        val remote = rememberSourceRemoteLibraryRouteOwner(
            entry = entry,
            flow = owner.flow,
            packageProvider = {
                owner.installer.activePackage
                    ?.takeIf { mirrorBindingId == null || it.manifest.sourceId.value == mirrorBindingId }
            },
        )
        val groupingEnabled = mirrorBindingId?.let(libraryFlow::isWebsiteGroupingEnabled) == true
        val visibleTargetId = mirrorTargetId.takeIf { groupingEnabled }
        val activePackage = owner.installer.activePackage
        LaunchedEffect(remote, mirrorBindingId, visibleTargetId, activePackage) {
            activePackage
                ?.takeIf { mirrorBindingId == null || it.manifest.sourceId.value == mirrorBindingId }
                ?.let { owner.flow.open(it) }
            mirrorBindingId?.let {
                remote.restore(it)
                remote.selectTarget(visibleTargetId)
            }
        }
        val visibleBooks = if (visibleTargetId == null) remote.books else remote.visibleBooks
        val viewState = when (remote.status) {
            RemoteLibraryRouteStatus.Idle -> RemoteLibraryViewState.IDLE
            RemoteLibraryRouteStatus.Loading -> if (visibleBooks.isEmpty()) RemoteLibraryViewState.LOADING else RemoteLibraryViewState.CONTENT
            RemoteLibraryRouteStatus.Content -> RemoteLibraryViewState.CONTENT
            RemoteLibraryRouteStatus.Empty -> RemoteLibraryViewState.EMPTY
            RemoteLibraryRouteStatus.LoginRequired -> RemoteLibraryViewState.LOGIN_REQUIRED
            RemoteLibraryRouteStatus.VerificationRequired -> RemoteLibraryViewState.VERIFICATION_REQUIRED
            RemoteLibraryRouteStatus.Cancelled -> RemoteLibraryViewState.CANCELLED
            is RemoteLibraryRouteStatus.Failure -> if (visibleBooks.isEmpty()) RemoteLibraryViewState.ERROR else RemoteLibraryViewState.CONTENT
            is RemoteLibraryRouteStatus.Copied -> RemoteLibraryViewState.COPIED
            is RemoteLibraryRouteStatus.Mutation ->
                if (remote.books.isEmpty()) RemoteLibraryViewState.EMPTY else RemoteLibraryViewState.CONTENT
        }
        val message = when (val status = remote.status) {
            is RemoteLibraryRouteStatus.Failure -> stringResource(
                when (status.safeCode) {
                    "source-disabled" -> R.string.source_disabled_reason
                    "favorites-pull-disabled" -> R.string.source_favorites_pull_disabled_reason
                    "offline", "offline_miss", "network-offline" -> R.string.remote_mirror_network_cause
                    "timeout", "network-timeout" -> R.string.remote_mirror_timeout_cause
                    "source-not-open", "source-changed", "source-unavailable", "remote-read-not-granted" ->
                        R.string.remote_mirror_source_cause
                    else -> R.string.remote_mirror_read_cause
                },
            )
            is RemoteLibraryRouteStatus.Copied -> stringResource(
                R.string.remote_library_copy_result,
                status.total,
                status.added,
            )
            is RemoteLibraryRouteStatus.Mutation -> {
                val operation = if (status.operation == "remove") "从网站收藏移除" else "移动网站收藏"
                when (val result = status.result) {
                    RemoteMutationUiResult.Confirmed -> status.targetName?.let { "已${operation}至「$it」" } ?: "已完成${operation}"
                    RemoteMutationUiResult.Unresolved -> "${operation}结果待确认"
                    RemoteMutationUiResult.Cancelled -> "${operation}已取消"
                    is RemoteMutationUiResult.Failure -> if (result.safeCode == "source-disabled" || result.safeCode == "favorites-pull-disabled")
                        modernFailureMessage(result.safeCode) else "${operation}失败：${result.safeCode}"
                }
            }
            else -> null
        }
        val pinFailureMessage = stringResource(R.string.library_read_failure_safe)
        RemoteLibraryScreen(
            sourceId = mirrorBindingId ?: owner.installer.activePackage?.manifest?.sourceId?.value.orEmpty(),
            sourceName = owner.installer.activePackage?.manifest?.displayName.orEmpty(),
            books = visibleBooks,
            selectedIds = remote.selectedIds,
            state = viewState,
            message = mirrorDisabledReason(owner, mirrorBindingId ?: activePackage?.manifest?.sourceId?.value)?.let { modernFailureMessage(it) } ?: message,
            refreshFailure = remote.status is RemoteLibraryRouteStatus.Failure && visibleBooks.isNotEmpty(),
            copyConfirmationVisible = remote.copyConfirmationVisible,
            onNavigateUp = { navController.navigateUp() },
            onRefresh = {
                scope.launch {
                    remote.refresh()
                    libraryFlow.reload(pinFailureMessage)
                }
            },
            onToggleSelection = remote::toggleSelection,
            onClearSelection = remote::clearSelection,
            onRequestCopy = {
                scope.launch {
                    if (remote.requestCopy() != null) owner.notifyLibraryChanged()
                }
            },
            onDismissCopy = remote::dismissCopy,
            onConfirmCopy = {
                scope.launch {
                    if (remote.confirmCopy() != null) owner.notifyLibraryChanged()
                }
            },
            onOpenVerification = owner::navigateToVerification,
            onOpenBook = { book ->
                scope.launch(Dispatchers.Main.immediate) {
                    owner.flow.prepareBook(book)
                    navController.navigateToBookRoute(Routes.Detail)
                }
            },
            onOpenTarget = { targetId ->
                if (groupingEnabled) navController.navigate(Routes.libraryMirrorFolder(mirrorBindingId.orEmpty(), targetId))
            },
            groupingEnabled = groupingEnabled,
            onGroupingEnabledChange = { enabled ->
                mirrorBindingId?.let { sourceId ->
                    scope.launch {
                        libraryFlow.setWebsiteGroupingEnabled(sourceId, enabled, pinFailureMessage)
                        if (!enabled) remote.selectTarget(null)
                    }
                }
            },
            targets = remote.targets,
            selectedTargetId = remote.selectedTargetId,
            onSelectTarget = remote::selectTarget,
            unresolvedBookOperations = remote.unresolvedBookOperations,
            removeConfirmationBook = remote.removeConfirmationBook,
            onDismissRemoveConfirmation = remote::dismissRemove,
            onConfirmRemove = { book ->
                scope.launch {
                    remote.confirmRemove(book)
                    owner.notifyLibraryChanged()
                }
            },
            onRequestRemoveBook = { book -> scope.launch { remote.requestRemove(book) } },
            onRequestMoveBook = { book ->
                if (groupingEnabled) scope.launch { remote.requestMove(book) }
            },
            moveTargetSelectionBook = remote.moveTargetSelectionBook,
            onDismissMoveSelection = remote::dismissMove,
            onConfirmMove = { book, targetId, targetName ->
                scope.launch {
                    remote.confirmMove(book, targetId, targetName)
                    owner.notifyLibraryChanged()
                }
            },
            jitPrompt = remote.jitPrompt,
            onConfirmJitPrompt = { scope.launch { remote.confirmJitPrompt() } },
            onDismissJitPrompt = remote::dismissJitPrompt,
            coverState = { book -> owner.flow.coverState(book) },
            onCoverVisibility = owner.flow::setCoverVisible,
        )
        }
    }
}

private fun NavGraphBuilder.searchRoute(
    owner: SourceRouteOwner,
) {
    appDestination(Routes.Search) { entry ->
        val scope = rememberCoroutineScope()
        val search = rememberSourceSearchRouteOwner(entry, owner)
        val layout by search.layout.collectAsStateWithLifecycle()
        val state = search.uiState
        val displayedState = remember(state, layout) {
            if (state.layout == layout) state else state.copy(layout = layout)
        }
        LaunchedEffect(search, owner.installer.trustedInstalledPackages, owner.installer.sourcePolicies, owner.credentialGeneration) {
            search.revalidateLeases()
        }
        LaunchedEffect(search) { search.initialize() }
        SearchScreen(
            state = displayedState,
            onAction = { action ->
                when (action) {
                    is SearchAction.Verify -> owner.openSearchVerification(search, action.sourceId)
                    is SearchAction.OpenBook -> scope.launch(Dispatchers.Main.immediate) { owner.openSearchBook(search, action.book) }
                    else -> entry.lifecycleScope.launch(Dispatchers.Main.immediate) { search.handle(action) }
                }
            },
            coverState = { book -> search.coverState(book) },
            onCoverVisibility = search::setCoverVisible,
        )
    }
}


internal fun NavGraphBuilder.detailRoute(
    navController: NavHostController,
    owner: SourceRouteOwner,
    libraryFlow: LibraryFlowController,
    detailChrome: @Composable (SourceDetailRouteOwner, VerifiedHxpPackage?, NavBackStackEntry) -> Unit,
    onRequestRemoveFromLibrary: () -> Unit,
    localBook: LocalBookFlow,
    publicationImports: PublicationImportCoordinator,
) {
    appDestination(Routes.Detail) { entry ->
        val publicationId by remember(entry) {
            entry.savedStateHandle.getStateFlow<String?>(LocalPublicationKey, null)
        }.collectAsStateWithLifecycle()
        if (publicationId != null) {
            if (localBook.admittedRouteEntryId == entry.id && localBook.identity?.publicationId == publicationId) {
                LocalBookDetailRoute(localBook, navController, publicationImports, libraryFlow)
            }
            return@appDestination
        }
        val scope = rememberCoroutineScope()
        val detail = rememberSourceDetailRouteOwner(entry, owner.flow, owner)
        val unreadOnly by detail.unreadOnly.collectAsStateWithLifecycle()
        val descending by detail.descending.collectAsStateWithLifecycle()
        val tagEditorOpen by detail.tagEditorOpen.collectAsStateWithLifecycle()
        val tagDraft by detail.tagDraft.collectAsStateWithLifecycle()
        val commandSequenceFlow = remember(entry) {
            entry.savedStateHandle.getStateFlow(SourceDetailRouteOwner.CommandSequenceKey, 0L)
        }
        val commandSequence by commandSequenceFlow.collectAsStateWithLifecycle()
        val requestedSourceId = entry.savedStateHandle.get<String>(DetailSourceIdKey)
            ?: owner.flow.selectedBook?.identity?.sourceId
            ?: owner.installer.activePackage?.manifest?.sourceId?.value
        val requestedPackageSha = entry.savedStateHandle.get<String>(DetailPackageShaKey)
        val requestedPackageState = produceState<Pair<Boolean, org.tsuyomi.source.extensionmanager.VerifiedHxpPackage?>>(
            false to null, requestedSourceId, requestedPackageSha, owner.installer.trustedInstalledPackages,
        ) {
            value = false to null
            val resolved = requestedSourceId?.let { owner.installer.resolveInstalledSource(it) }
                ?.takeIf { requestedPackageSha == null || it.packageSha256 == requestedPackageSha }
            value = true to resolved
        }
        val requestedPackage = requestedPackageState.value
        val packageInfo = requestedPackage.second
        val modern = owner.flow.modern
        ModernReadRecoveryLifetime(owner, entry)
        DisposableEffect(detail, entry) {
            onDispose {
                if (!owner.hasCurrentNativeReadRecoveryFrom(entry.id, owner.flow.operationPackage)) detail.clearFavoriteReadRecovery()
            }
        }
        suspend fun refreshDetailFavorites() {
            val book = (detail.state as? SourceBookState.Content)?.value?.summary ?: return
            val expectedPackage = packageInfo ?: return
            if (navController.currentBackStackEntry !== entry || modern.working || detail.selectedBook?.identity != book.identity ||
                book.identity.sourceId != expectedPackage.manifest.sourceId.value) return
            owner.beginExplicitNativeRead()
            detail.clearReadVerification()
            detail.refreshFavoriteMembership(expectedPackage, entry.id)
        }
        val favoriteReadVerification = modern.readVerification("favorites", entry.id)
        LaunchedEffect(packageInfo, favoriteReadVerification) {
            if (packageInfo != null && favoriteReadVerification != null && !modern.verificationNavigationBlocked)
                owner.autoRenewNativeRead(packageInfo, favoriteReadVerification,
                    { modern.readVerification("favorites", entry.id) === favoriteReadVerification }, modern::clearReadVerification, entry.id)
        }
        val renewalPending = packageInfo?.let { owner.hasNativeReadRenewalRetry(entry.id, it) } == true
        val favoriteReadPending = detail.favoriteReadRecoveryIsCurrent(packageInfo, entry.id,
            owner.hasCurrentNativeReadRecoveryFrom(entry.id, packageInfo))
        val detailFailed = detail.state is SourceBookState.Failure
        val readVerification = if (detailFailed) detail.detailReadVerification else detail.directoryReadVerification
        LaunchedEffect(packageInfo, readVerification) {
            if (packageInfo?.sourcePolicy != null && readVerification != null) owner.autoRenewNativeRead(packageInfo, readVerification,
                { (if (detailFailed) detail.detailReadVerification else detail.directoryReadVerification) === readVerification },
                detail::clearReadVerification, entry.id, if (detailFailed) Routes.VerifiedDetailPage else Routes.VerifiedDirectoryPage)
        }
        NativeReadRenewalRetry(owner, entry, packageInfo) {
            owner.beginExplicitNativeRead()
            if (detail.favoriteReadRecoveryMatches(packageInfo, entry.id)) refreshDetailFavorites()
            else packageInfo?.let { detail.restore(it) } ?: detail.sourceUnavailable()
        }
        LaunchedEffect(detail, owner.flow.mediaOwnerGeneration, owner.flow.mediaRetirement,
            detail.detailReadVerification, detail.directoryReadVerification) { detail.revalidateReadVerification() }
        LaunchedEffect(requestedSourceId) { requestedSourceId?.let { entry.savedStateHandle[DetailSourceIdKey] = it } }
        val verifiedDetailSequence by entry.savedStateHandle
            .getStateFlow(VerifiedDetailResultSequenceKey, 0L)
            .collectAsStateWithLifecycle()
        val verifiedDirectorySequence by entry.savedStateHandle
            .getStateFlow(VerifiedDirectoryResultSequenceKey, 0L)
            .collectAsStateWithLifecycle()
        LaunchedEffect(detail, requestedPackage.first, packageInfo?.packageSha256, verifiedDetailSequence, verifiedDirectorySequence,
            favoriteReadPending, renewalPending, owner.credentialGeneration, modern.readRetirement) {
            if (!requestedPackage.first) return@LaunchedEffect
            if (!favoriteReadPending) detail.clearFavoriteReadRecovery()
            if (renewalPending) return@LaunchedEffect
            if (packageInfo != null && entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256) {
                detail.requireExplicitRead()
                return@LaunchedEffect
            }
            if (packageInfo == null) { detail.sourceUnavailable(); return@LaunchedEffect }
            // A favorites verification return must not replay public metadata and retire the recovered custody again.
            if (favoriteReadPending) return@LaunchedEffect
            if (verifiedDetailSequence > 0L) {
                detail.acceptVerifiedDetailResult()
                detail.resumeDirectoryAfterVerifiedDetail()
                entry.savedStateHandle[VerifiedDetailResultSequenceKey] = 0L
            }
            if (verifiedDirectorySequence > 0L) {
                detail.acceptVerifiedDirectoryResult()
                entry.savedStateHandle[VerifiedDirectoryResultSequenceKey] = 0L
            }
            if (verifiedDetailSequence == 0L && verifiedDirectorySequence == 0L) {
                val loadedIdentity = (detail.state as? SourceBookState.Content)?.value?.summary?.identity
                val staleBook = loadedIdentity != null && loadedIdentity != detail.selectedBook?.identity
                val needsLoad = staleBook || (
                    detail.state !is SourceBookState.Content &&
                        detail.state !is SourceBookState.Failure
                    )
                if (needsLoad) {
                    detail.restore(requireNotNull(packageInfo))
                } else {
                    detail.resumeDirectoryIfNeeded()
                }
            }
            // Favorites settlement owns its terminal failure; it is not an implicit account-refresh intent.
            // A retained Detail/Directory pause must not be retired by an incidental account read.
            if (detail.detailReadVerification == null && detail.directoryReadVerification == null &&
                packageInfo.sourcePolicy?.favorites != null && !modern.working && !modern.ownsReadFailure("favorites", entry.id) &&
                !modern.canPublishSourceResult(packageInfo.manifest.sourceId.value)) modern.checkAccount()
        }
        LaunchedEffect(detail, commandSequence) {
            if (commandSequence == 0L) return@LaunchedEffect
            val command = entry.savedStateHandle.remove<String>(SourceDetailRouteOwner.CommandKey)
                ?: return@LaunchedEffect
            detail.execute(command)
        }
        val remoteDestinationRequest by remember(entry) {
            entry.savedStateHandle.getStateFlow(RemoteDestinationRequestKey, 0L)
        }.collectAsStateWithLifecycle()
        val remoteRemoveRequest by remember(entry) {
            entry.savedStateHandle.getStateFlow(RemoteRemoveRequestKey, 0L)
        }.collectAsStateWithLifecycle()
        val remoteMoveRequest by remember(entry) {
            entry.savedStateHandle.getStateFlow(RemoteMoveRequestKey, 0L)
        }.collectAsStateWithLifecycle()
        val updateFocusChapterId by remember(entry) {
            entry.savedStateHandle.getStateFlow<String?>(UpdateFocusChapterIdKey, null)
        }.collectAsStateWithLifecycle()
        val summary = (detail.state as? SourceBookState.Content)?.value?.summary ?: detail.selectedBook
        val modernFavorites = packageInfo?.sourcePolicy?.favorites != null
        val savedRemoteMembership by remember(entry) {
            entry.savedStateHandle.getStateFlow<Boolean?>(RemoteBookMembershipKey, null)
        }.collectAsStateWithLifecycle()
        val remoteMembership = if (modernFavorites) {
            if (packageInfo != null && summary != null) modern.favoritePresence(packageInfo, summary.identity) else null
        } else savedRemoteMembership
        val modernAddUnavailable = packageInfo?.takeIf { modernFavorites }?.let { modern.favoriteWriteUnavailableReason(it, true) }
        val modernAddUnavailableText = modernAddUnavailable?.let { favoriteWriteUnavailableMessage(it) }
        var modernActionLease by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) {
            mutableStateOf<org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease?>(null)
        }
        var resyncResult by remember(summary?.identity) { mutableStateOf<Boolean?>(null) }
        val unresolvedUpdate = summary?.identity?.let(libraryFlow.state.updates::get)
        val updatedChapterIds = remember(unresolvedUpdate) { unresolvedUpdate?.newChapterIds?.toSet().orEmpty() }
        val websiteGroupingEnabled = !modernFavorites && summary?.identity?.sourceId?.let(libraryFlow::isWebsiteGroupingEnabled) == true
        DisposableEffect(summary?.identity, summary?.coverUrl, summary?.canonicalUrl) {
            summary?.let { owner.flow.setCoverVisible(it, true) }
            onDispose { summary?.let { owner.flow.setCoverVisible(it, false) } }
        }
        val coverState = summary?.let(owner.flow::coverState)
            ?: CoverUiState.Fallback(FallbackSpec("书籍详情", "source"))
        var forumEntering by remember(summary?.identity) { mutableStateOf(false) }
        var forumEntryFailed by remember(summary?.identity) { mutableStateOf(false) }
        if (forumEntryFailed) TsuyomiDialog(
            title = stringResource(R.string.title_reader), text = stringResource(R.string.forum_entry_unavailable),
            onDismissRequest = { forumEntryFailed = false }, confirmLabel = stringResource(R.string.publication_close),
            onConfirm = { forumEntryFailed = false },
        )
        val forumReadingAvailable = packageInfo?.sourcePolicy?.forum != null && summary != null &&
            summary.identity.sourceId == packageInfo.manifest.sourceId.value && detail.state is SourceBookState.Content
        fun openSourceReading(contentId: String? = null) {
            if (!forumReadingAvailable || forumEntering) return
            val capturedPackage = requireNotNull(packageInfo)
            val capturedSummary = requireNotNull(summary)
            forumEntering = true
            scope.launch(Dispatchers.Main.immediate) {
                try { openForumReader(navController, owner.flow, capturedPackage, capturedSummary, contentId) }
                catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive(); forumEntryFailed = true }
                catch (_: org.tsuyomi.shared.sourcecontract.SourceException) { forumEntryFailed = true }
                catch (_: IllegalArgumentException) { forumEntryFailed = true }
                finally { forumEntering = false }
            }
        }
        fun openChapter(target: ReaderNavigationTarget) {
            if (packageInfo?.sourcePolicy?.forum != null) {
                openSourceReading(target.contentId)
                return
            }
            val capturedPackage = packageInfo ?: return
            val capturedSummary = summary ?: return
            val chapter = (detail.directoryState as? SourceBookState.Content)?.value?.chapters
                ?.firstOrNull { it.chapterId == target.contentId } ?: return
            scope.launch(Dispatchers.Main.immediate) {
                val current = owner.flow.controlledBrowserOwner(capturedPackage)
                detail.selectChapter(chapter)
                if (!current() || navController.currentBackStackEntry !== entry) return@launch
                owner.openReader(capturedPackage, capturedSummary, chapter, offlineOnly = false)
            }
        }
        fun openAuthorSearch(reference: SourceAuthorReference) {
            navController.navigate(Routes.Search)
            val searchEntry = requireNotNull(navController.currentBackStackEntry)
            searchEntry.lifecycleScope.launch(Dispatchers.Main.immediate) {
                sourceSearchRouteOwner(searchEntry, owner).submitAuthor(reference)
            }
        }
        var destinationMenuExpanded by remember { mutableStateOf(false) }
        var destinationTargets by remember { mutableStateOf<List<org.tsuyomi.shared.sourcecontract.RemoteTarget>>(emptyList()) }
        var loadingDestinationTargets by remember { mutableStateOf(false) }
        var selectedDestinationCollections by remember { mutableStateOf<Set<String>>(emptySet()) }
        var remoteRemoveConfirmationVisible by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) { mutableStateOf(false) }
        var remoteMoveTargetSelectionVisible by remember { mutableStateOf(false) }
        var pendingRemoteMoveOnly by remember { mutableStateOf(false) }
        var selectedWebsiteTargetId by remember { mutableStateOf<String?>(null) }
        var destinationMessage by remember { mutableStateOf<String?>(null) }
        var pendingWebsiteAuthorizationOperation by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) { mutableStateOf<String?>(null) }
        var pendingWebsiteTargetId by remember { mutableStateOf<String?>(null) }
        var partialMoveTargetName by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(summary?.identity, packageInfo?.packageSha256, packageInfo?.effectiveGrantFingerprint, owner.credentialGeneration, modern.authorityGeneration, modern.favoritesObservedAt) {
            val identity = summary?.identity
            entry.savedStateHandle.set<Boolean?>(RemoteBookMembershipKey, null)
            if (identity == null) return@LaunchedEffect
            val requestedPackage = packageInfo?.takeIf { it.manifest.sourceId.value == identity.sourceId }
            if (owner.requiresExplicitNativeRead(requestedPackage)) return@LaunchedEffect
            val membership = if (requestedPackage?.sourcePolicy != null) {
                // Retained mirror content and saved UI bits do not establish live website membership.
                modern.favoritePresence(requestedPackage, identity) ?: return@LaunchedEffect
            } else {
                val snapshot = requestedPackage?.let { owner.flow.remoteMirrorSnapshot(it) }
                snapshot?.books?.any { it.book.identity == identity } == true
            }
            entry.savedStateHandle[RemoteBookMembershipKey] = membership
            val record = owner.flow.remoteReconciliation(identity) ?: return@LaunchedEffect
            val pendingTarget = record.targetName ?: record.targetId
            val continuationPending = pendingTarget != null && when (record.operation.uppercase()) {
                "ADD" -> record.state == RemoteReconciliationState.CONFIRMED
                "MOVE" -> record.state in setOf(
                    RemoteReconciliationState.CANCELLED,
                    RemoteReconciliationState.UNRESOLVED,
                )
                else -> false
            }
            if (continuationPending) {
                partialMoveTargetName = pendingTarget
                destinationMessage = if (record.state == RemoteReconciliationState.UNRESOLVED) {
                    "移动结果待确认，可安全重试目标移动"
                } else {
                    "已加入默认书架，目标移动尚未完成"
                }
            }
        }
        LaunchedEffect(remoteRemoveRequest) {
            if (remoteRemoveRequest <= 0L) return@LaunchedEffect
            modernActionLease = if (modernFavorites && summary != null) owner.flow.takeFavoriteAction(summary.identity, false) else null
            remoteRemoveConfirmationVisible = !modernFavorites || modernActionLease != null
            entry.savedStateHandle[RemoteRemoveRequestKey] = 0L
        }
        val localDestinationFailure = stringResource(R.string.library_read_failure_safe)
        suspend fun loadRemoteDestinationTargets(expectedSourceId: String): Boolean {
            val expectedPackage = packageInfo
                ?.takeIf { it.manifest.sourceId.value == expectedSourceId }
            if (expectedPackage == null) {
                destinationMessage = "source-changed"
                return false
            }
            val current = owner.flow.controlledBrowserOwner(expectedPackage)
            if (!current()) {
                destinationMessage = "source-changed"
                return false
            }
            if (expectedPackage.sourcePolicy != null) {
                destinationTargets = emptyList()
                return true
            }
            val result = owner.flow.listRemoteTargets()
            if (!current()) {
                destinationMessage = "source-changed"
                return false
            }
            when (result) {
                is RemoteTargetReadResult.Success -> {
                    if (result.sourceId != expectedSourceId) {
                        destinationMessage = "source-identity-mismatch"
                        return false
                    }
                    destinationTargets = result.targets
                    return true
                }
                RemoteTargetReadResult.Unsupported -> {
                    destinationTargets = emptyList()
                    return true
                }
                RemoteTargetReadResult.LoginRequired -> destinationMessage = "需要登录"
                RemoteTargetReadResult.VerificationRequired -> destinationMessage = "需要完成验证"
                RemoteTargetReadResult.Cancelled -> destinationMessage = "操作已取消"
                is RemoteTargetReadResult.Failure -> destinationMessage = result.safeCode
            }
            return false
        }
        LaunchedEffect(remoteMoveRequest) {
            if (remoteMoveRequest <= 0L) return@LaunchedEffect
            val sourceId = summary?.identity?.sourceId
            if (sourceId == null) {
                destinationMessage = "source-not-open"
            } else if (loadRemoteDestinationTargets(sourceId)) {
                if (destinationTargets.isEmpty()) {
                    destinationMessage = "网站目标不可用"
                } else {
                    remoteMoveTargetSelectionVisible = true
                }
            }
            entry.savedStateHandle[RemoteMoveRequestKey] = 0L
        }
        suspend fun selectedManualDestinations(identity: org.tsuyomi.shared.model.BookIdentity): Set<String> {
            val manualIds = libraryFlow.collections.asSequence()
                .filter { it.kind == org.tsuyomi.shared.librarydomain.CollectionKind.MANUAL }
                .mapTo(hashSetOf()) { it.collectionId }
            return libraryFlow.manualCollectionIds(identity).filterTo(linkedSetOf()) { it in manualIds }
        }
        suspend fun applyLocalDestinations(
            book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            collectionIds: Set<String>,
        ) {
            if (!detail.localState.inLibrary) {
                detail.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name)
                libraryFlow.reload(localDestinationFailure)
            }
            val applied = libraryFlow.applyBookDestinations(
                book.identity,
                collectionIds,
                localDestinationFailure,
            )
            destinationMessage = if (applied) "本地位置已更新" else localDestinationFailure
        }
        fun selectedWebsiteTarget(targetId: String?): org.tsuyomi.shared.sourcecontract.RemoteTarget? =
            if (websiteGroupingEnabled) {
                destinationTargets.firstOrNull { it.targetId == targetId }
            } else {
                defaultRemoteTarget(destinationTargets)
            }
        suspend fun applyWebsiteDestination(
            book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            targetId: String?,
        ) {
            partialMoveTargetName = null
            val target = selectedWebsiteTarget(targetId)
            val defaultTarget = defaultRemoteTarget(destinationTargets)
            if (target == null || defaultTarget == null) {
                destinationMessage = "网站目标不可用"
                return
            }
            when (val result = owner.flow.addBookToWebsiteTarget(
                book,
                target.targetId,
                target.displayName,
                defaultTarget.targetId,
            )) {
                RemoteTargetedAddResult.Confirmed -> {
                    destinationMessage = if (websiteGroupingEnabled) "已加入${target.displayName}" else "已加入网站收藏"
                    partialMoveTargetName = null
                    entry.savedStateHandle[RemoteBookMembershipKey] = true
                }
                is RemoteTargetedAddResult.Partial -> {
                    destinationMessage = "已加入默认书架，移动尚未完成"
                    partialMoveTargetName = result.requestedTargetName
                    entry.savedStateHandle[RemoteBookMembershipKey] = true
                }
                RemoteTargetedAddResult.Unresolved -> destinationMessage = "网站结果待确认"
                RemoteTargetedAddResult.Cancelled -> destinationMessage = "操作已取消"
                is RemoteTargetedAddResult.Failure -> destinationMessage = result.safeCode
            }
            owner.notifyLibraryChanged()
        }
        suspend fun missingWebsiteAuthorization(
            book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            targetId: String?,
        ): String? {
            if (!owner.flow.writebackAuthorized(book.identity.sourceId, "add")) return "add"
            val target = selectedWebsiteTarget(targetId)
            val defaultTarget = defaultRemoteTarget(destinationTargets)
            return if (
                websiteGroupingEnabled && target != null && defaultTarget != null && target.targetId != defaultTarget.targetId &&
                !owner.flow.writebackAuthorized(book.identity.sourceId, "move")
            ) "move" else null
        }
        suspend fun applyFlatFavorite(book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            lease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease) {
            detail.addBookToWebsite(book, lease)
            if (detail.selectedBook?.identity == book.identity && modern.canPublishFavoriteResult(book.identity) &&
                detail.mutation?.operation == org.tsuyomi.feature.book.DetailMutationOperation.ADD_TO_REMOTE &&
                detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.SUCCESS)
                entry.savedStateHandle[RemoteBookMembershipKey] = true
        }
        fun requestFlatFavorite(capturedLease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease? = null) {
            val book = summary ?: return
            val expectedPackage = packageInfo ?: return
            val options = owner.installer.sourcePolicies[book.identity.sourceId]
            val lease = capturedLease ?: options?.let { modern.captureFavoriteAction(expectedPackage, book, true, it) }
            if (lease == null) {
                detail.favoriteActionUnavailable(book, true, modernAddUnavailableText ?: "favorite-owner-retired")
                return
            }
            modernActionLease = lease
            if (modern.favoriteWritePermissions?.addWritebackEnabled != true) pendingWebsiteAuthorizationOperation = "add"
            else scope.launch { applyFlatFavorite(book, lease) }
        }
        LaunchedEffect(remoteDestinationRequest, requestedPackage.first, packageInfo?.packageSha256) {
            if (remoteDestinationRequest <= 0L || !requestedPackage.first) return@LaunchedEffect
            if (modernFavorites) {
                entry.savedStateHandle[RemoteDestinationRequestKey] = 0L
                val capturedLease = summary?.let { owner.flow.takeFavoriteAction(it.identity, true) }
                if (capturedLease != null) requestFlatFavorite(capturedLease)
                else summary?.let { detail.favoriteActionUnavailable(it, true,
                    modernAddUnavailableText ?: "插件或登录状态已更改，请重新请求加入网站收藏") }
                return@LaunchedEffect
            }
            destinationMenuExpanded = true
            loadingDestinationTargets = true
            val identity = summary?.identity
            val requestedTargetId = entry.savedStateHandle.remove<String>(RemoteDestinationTargetIdKey)
            try {
                if (identity == null) {
                    destinationMessage = "source-not-open"
                } else {
                    val selectedCollections = selectedManualDestinations(identity)
                    if (loadRemoteDestinationTargets(identity.sourceId) && summary?.identity == identity) {
                        selectedDestinationCollections = selectedCollections
                        selectedWebsiteTargetId = if (websiteGroupingEnabled) {
                            requestedTargetId?.takeIf { requested -> destinationTargets.any { it.targetId == requested } }
                                ?: defaultRemoteTarget(destinationTargets)?.targetId
                        } else {
                            defaultRemoteTarget(destinationTargets)?.targetId
                        }
                    }
                }
            } finally {
                loadingDestinationTargets = false
                entry.savedStateHandle[RemoteDestinationRequestKey] = 0L
            }
        }
        BackHandler(enabled = detail.cacheState.selecting) {
            scope.launch {
                detail.handleCacheAction(
                    if (detail.cacheState.working) org.tsuyomi.feature.book.DetailCacheAction.Cancel
                    else org.tsuyomi.feature.book.DetailCacheAction.Close,
                )
            }
        }
        val destinationCollections = remember(libraryFlow.collections, selectedDestinationCollections) {
            libraryFlow.collections
                .filter { it.kind == org.tsuyomi.shared.librarydomain.CollectionKind.MANUAL }
                .map { DetailCollectionDestination(it.collectionId, it.title, it.collectionId in selectedDestinationCollections) }
        }
        Column(Modifier.fillMaxSize()) {
            detailChrome(detail, packageInfo, entry)
            if (modernFavorites && remoteMembership == null && detail.state is SourceBookState.Content) {
                val sourceId = packageInfo?.manifest?.sourceId?.value
                val disabledReason = mirrorDisabledReason(owner, sourceId)
                val readFailure = modern.failure?.takeIf { modern.ownsReadFailure("favorites", entry.id) }
                val metadataReady = (detail.state as? SourceBookState.Content)?.value?.directoryAvailable == false ||
                    detail.directoryState != SourceBookState.Loading
                val recoveryReady = metadataReady && !modern.working &&
                    detail.mutation?.phase != org.tsuyomi.feature.book.DetailMutationPhase.WORKING && disabledReason == null
                val verificationNeeded = readFailure in setOf("login-required", "session-expired", "verification-required")
                val metadataNeeded = modern.cookieMetadataRequiredPackage != null
                val recoveryLabel = when {
                    !recoveryReady -> null
                    metadataNeeded -> stringResource(R.string.cookie_metadata_complete)
                    verificationNeeded && !modern.verificationNavigationBlocked -> stringResource(R.string.title_verification)
                    else -> stringResource(R.string.modern_source_detail_favorites_refresh)
                }
                org.tsuyomi.core.ui.components.InfoBanner(
                    title = stringResource(R.string.modern_source_detail_favorites_unknown),
                    message = when {
                        disabledReason != null -> modernFailureMessage(disabledReason)
                        modern.working -> stringResource(R.string.modern_source_loading)
                        readFailure != null -> modernFailureMessage(readFailure)
                        else -> stringResource(R.string.modern_source_detail_favorites_unknown_note)
                    },
                    primaryActionLabel = recoveryLabel,
                    onPrimaryAction = recoveryLabel?.let { {
                        if (metadataNeeded || verificationNeeded && !modern.verificationNavigationBlocked)
                            owner.navigateToModernReadVerification("favorites")
                        else scope.launch { refreshDetailFavorites() }
                    } },
                )
            }
        BookDetailScreen(
            modifier = Modifier.weight(1f),
            state = detail.state.toBookScreenState(readVerificationAvailable = packageInfo?.sourcePolicy == null || detail.detailReadVerification != null) { source ->
                BookDetailContent(source.summary.identity, source.summary.title, source.summary.author,
                    source.description, source.tags, source.status, source.lastUpdatedDate,
                    authorReference = source.summary.authorReference, directoryAvailable = source.directoryAvailable)
            },
            directoryState = detail.directoryState.toBookScreenState(readVerificationAvailable = packageInfo?.sourcePolicy == null || detail.directoryReadVerification != null) { source ->
                BookDirectory(source.bookIdentity, source.chapters.map {
                    ReaderNavigationTarget(it.chapterId, it.title, sectionTitle = it.volumeTitle)
                })
            },
            localState = detail.localState.copy(updatedChapterIds = updatedChapterIds),
            mutation = detail.mutation,
            coverState = coverState,
            unreadOnly = unreadOnly,
            descending = descending,
            focusChapterId = updateFocusChapterId,
            onFocusHandled = { entry.savedStateHandle[UpdateFocusChapterIdKey] = null },
            selectedChapterId = detail.selectedChapter?.chapterId,
            cacheState = detail.cacheState,
            onCacheAction = { action -> scope.launch { detail.handleCacheAction(action) } },
            onSetRating = { rating -> scope.launch { detail.setRating(rating) } },
            onSearchAuthor = { _ -> openAuthorSearch(requireNotNull(summary?.authorReference)) },
            onSearchSourceAuthor = ::openAuthorSearch,
            onSearchSourceTag = if (detail.tagSearchAvailable) { identity, tag ->
                navController.navigate(Routes.Search)
                val searchEntry = requireNotNull(navController.currentBackStackEntry)
                searchEntry.lifecycleScope.launch(Dispatchers.Main.immediate) {
                    sourceSearchRouteOwner(searchEntry, owner).submitTag(identity, tag)
                }
            } else null,
            tagEditorOpen = tagEditorOpen,
            tagDraft = tagDraft,
            onOpenTagEditor = detail::openTagEditor,
            onTagDraftChange = detail::updateTagDraft,
            onDismissTagEditor = detail::dismissTagEditor,
            onConfirmTag = { scope.launch { detail.confirmTagEditor() } },
            onToggleUnreadOnly = detail::toggleUnreadOnly,
            onToggleOrder = detail::toggleOrder,
            onSelectChapter = ::openChapter,
            onContinueReading = { target ->
                if (packageInfo?.sourcePolicy?.forum != null) openSourceReading() else openChapter(target)
            },
            onReadSource = if (forumReadingAvailable) ({ openSourceReading() }) else null,
            onAddToLibrary = {
                scope.launch { detail.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name) }
            },
            onOpenDestinations = {
                loadingDestinationTargets = true
                val identity = summary?.identity
                scope.launch {
                    try {
                        if (identity == null) {
                            destinationMessage = "source-not-open"
                        } else {
                            val selectedCollections = selectedManualDestinations(identity)
                            if (loadRemoteDestinationTargets(identity.sourceId) && summary?.identity == identity) {
                                selectedDestinationCollections = selectedCollections
                                selectedWebsiteTargetId = defaultRemoteTarget(destinationTargets)?.targetId
                            }
                        }
                    } finally {
                        loadingDestinationTargets = false
                    }
                }
            },
            destinationMenuExpanded = destinationMenuExpanded,
            onDestinationMenuExpandedChange = { destinationMenuExpanded = it },
            destinationMenuItemCount = bookDestinationMenuItemCount(
                destinationCollections, destinationTargets, loadingDestinationTargets, websiteGroupingEnabled, true,
            ),
            destinationMenuItemKey = { index ->
                bookDestinationMenuItemKey(index, destinationCollections, destinationTargets, loadingDestinationTargets, websiteGroupingEnabled, true)
            },
            destinationMenuItemContent = { index, dismissMenu ->
                BookDestinationMenu(
                    itemIndex = index,
                    readLater = detail.localState.readLater,
                    collections = destinationCollections,
                    remoteTargets = destinationTargets,
                    selectedRemoteTargetId = selectedWebsiteTargetId,
                    loadingRemoteTargets = loadingDestinationTargets,
                    websiteGroupingEnabled = websiteGroupingEnabled,
                    onToggleReadLater = { scope.launch { detail.toggleReadLater() } },
                    onToggleCollection = { id ->
                        val nextCollections = if (id in selectedDestinationCollections) {
                            selectedDestinationCollections - id
                        } else {
                            selectedDestinationCollections + id
                        }
                        selectedDestinationCollections = nextCollections
                        summary?.let { book ->
                            scope.launch {
                                applyLocalDestinations(book, nextCollections)
                            }
                        }
                    },
                    onApplyWebsite = if (modernFavorites) null else { targetId ->
                        selectedWebsiteTargetId = targetId
                        pendingWebsiteTargetId = targetId
                        summary?.let { book ->
                            scope.launch {
                                val missingOperation = missingWebsiteAuthorization(book, targetId)
                                if (missingOperation != null) {
                                    pendingWebsiteAuthorizationOperation = missingOperation
                                } else {
                                    applyWebsiteDestination(book, targetId)
                                }
                            }
                        }
                    },
                    onDismiss = dismissMenu,
                    onApplyFlatWebsite = if (modernFavorites) ({ requestFlatFavorite() }) else null,
                    flatWebsiteUnavailableReason = modernAddUnavailableText,
                )
            },
            destinationMessage = destinationMessage?.let { if (it == "source-disabled" || it == "favorites-pull-disabled") modernFailureMessage(it) else it },
            partialMoveTargetName = partialMoveTargetName.takeIf { websiteGroupingEnabled },
            onKeepDefaultLibrary = {
                destinationMessage = null
                partialMoveTargetName = null
            },
            onRetryMoveOnly = {
                summary?.let { book ->
                    scope.launch {
                        when (owner.flow.retryRemoteMutation(book, expectedOperation = RemoteOperation.MOVE, options = null)) {
                            RemoteMutationUiResult.Confirmed -> {
                                destinationMessage = "已完成移动"
                                partialMoveTargetName = null
                            }
                            RemoteMutationUiResult.Unresolved -> destinationMessage = "移动结果仍待确认"
                            RemoteMutationUiResult.Cancelled -> destinationMessage = "移动未执行，可再次重试"
                            is RemoteMutationUiResult.Failure -> destinationMessage = "移动重试失败"
                        }
                    }
                }
            },
            onRequestRemoveFromLibrary = onRequestRemoveFromLibrary,
            onRetry = { scope.launch { packageInfo?.let { detail.restore(it) } ?: detail.sourceUnavailable() } },
            onUseOfflineCache = { scope.launch { detail.loadAll(offlineOnly = true) } },
            onOpenVerification = {
                val detailFailed = detail.state is SourceBookState.Failure
                val target = if (detailFailed) Routes.VerifiedDetailPage else Routes.VerifiedDirectoryPage
                val capability = if (detailFailed) detail.detailReadVerification else detail.directoryReadVerification
                if (packageInfo?.sourcePolicy != null) {
                    if (capability != null) owner.navigateToNativeReadVerification(packageInfo, capability,
                        { (if (detailFailed) detail.detailReadVerification else detail.directoryReadVerification) === capability },
                        detail::clearReadVerification, target)
                    else if ((if (detailFailed) detail.state else detail.directoryState)
                            .let { it as? SourceBookState.Failure }?.code == SourceErrorCode.SESSION_REQUIRED) owner.navigateToVerification()
                } else navController.navigate(target)
            },

            resyncMessage = if (modernFavorites && resyncResult != null) modern.receipt ?: modern.failure?.let { modernFailureMessage(it) }
                ?: stringResource(R.string.modern_source_favorite_unresolved) else when (resyncResult) {
                true -> stringResource(org.tsuyomi.feature.book.R.string.book_reconciliation_resync_success)
                false -> stringResource(org.tsuyomi.feature.book.R.string.book_reconciliation_resync_failure)
                null -> null
            },
            onResyncRemoteLibrary = {
                val capturedPackage = packageInfo
                val options = capturedPackage?.let { owner.installer.sourcePolicies[it.manifest.sourceId.value] }
                scope.launch {
                    resyncResult = capturedPackage?.let { detail.resyncRemoteLibrary(it, options) } ?: false
                }
            },
            onRetryRemoteReconciliation = {
                val options = summary?.let { owner.installer.sourcePolicies[it.identity.sourceId] }
                resyncResult = null
                scope.launch {
                    detail.retryRemoteReconciliation(options)
                    owner.notifyLibraryChanged()
                }
            },
        )
        }
        val pendingOperation = pendingWebsiteAuthorizationOperation
        if (pendingOperation != null && summary != null) {
            val operationLabel = if (pendingOperation == "add") "加入网站收藏" else "移动网站收藏"
            TsuyomiDialog(
                onDismissRequest = {
                    pendingWebsiteAuthorizationOperation = null
                    pendingWebsiteTargetId = null
                    pendingRemoteMoveOnly = false
                },
                title = "允许${operationLabel}？",
                text = if (pendingOperation == "add") {
                    if (modernFavorites) "允许 Tsuyomi 将《${summary.title}》加入网站收藏吗？以后明确点击加入时使用此授权。本地书架、收藏夹和阅读进度不变。"
                    else "允许 Tsuyomi 将《${summary.title}》加入网站收藏吗？"
                } else {
                    "允许 Tsuyomi 在网站收藏中移动《${summary.title}》吗？"
                },
                confirmLabel = "允许",
                dismissLabel = "取消",
                onConfirm = {
                        if (modernFavorites) {
                            val lease = modernActionLease ?: return@TsuyomiDialog
                            val expectedPackage = packageInfo ?: return@TsuyomiDialog
                            val requestedBook = summary
                            modernActionLease = null
                            pendingWebsiteAuthorizationOperation = null
                            scope.launch {
                                if (modern.authorizeFavoriteWrite(expectedPackage, true, lease)) applyFlatFavorite(requestedBook, lease)
                                else detail.favoriteActionUnavailable(requestedBook, true, "加入网站收藏授权未能保存；请核对账号与插件")
                            }
                            return@TsuyomiDialog
                        }
                        pendingWebsiteAuthorizationOperation = null
                        scope.launch {
                            if (!owner.flow.authorizeWriteback(summary.identity.sourceId, pendingOperation, true)) {
                                destinationMessage = "$operationLabel 授权未能保存"
                                return@launch
                            }
                            if (pendingRemoteMoveOnly) {
                                val target = destinationTargets.firstOrNull { it.targetId == pendingWebsiteTargetId }
                                pendingRemoteMoveOnly = false
                                pendingWebsiteTargetId = null
                                if (target == null) {
                                    destinationMessage = "网站目标不可用"
                                } else {
                                    detail.moveSelectedBookOnWebsite(target.targetId, target.displayName)
                                    owner.notifyLibraryChanged()
                                }
                            } else {
                                val nextOperation = missingWebsiteAuthorization(summary, pendingWebsiteTargetId)
                                if (nextOperation != null) {
                                    pendingWebsiteAuthorizationOperation = nextOperation
                                } else {
                                    applyWebsiteDestination(summary, pendingWebsiteTargetId)
                                    pendingWebsiteTargetId = null
                                }
                            }
                        }
                },
            )
        }
        if (remoteMoveTargetSelectionVisible && summary != null) {
            TsuyomiDialog(
                onDismissRequest = { remoteMoveTargetSelectionVisible = false },
                title = "移动网站收藏",
                body = {
                    val targetButton: @Composable (Int) -> Unit = { index ->
                        val target = destinationTargets[index]
                        TsuyomiButton(text = target.displayName, style = TsuyomiButtonStyle.TEXT, onClick = {
                            remoteMoveTargetSelectionVisible = false
                            pendingWebsiteTargetId = target.targetId
                            pendingRemoteMoveOnly = true
                            scope.launch {
                                if (!owner.flow.writebackAuthorized(summary.identity.sourceId, "move")) {
                                    pendingWebsiteAuthorizationOperation = "move"
                                } else {
                                    pendingRemoteMoveOnly = false
                                    pendingWebsiteTargetId = null
                                    detail.moveSelectedBookOnWebsite(target.targetId, target.displayName)
                                    owner.notifyLibraryChanged()
                                }
                            }
                        })
                    }
                    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
                        TsuyomiMeasuredPager(
                            itemCount = destinationTargets.size,
                            itemKey = { destinationTargets[it].targetId },
                            itemContent = targetButton,
                            fillViewport = false,
                        )
                    } else {
                        Column { destinationTargets.indices.forEach { targetButton(it) } }
                    }
                },
                dismissLabel = "取消",
            )
        }
        if (remoteRemoveConfirmationVisible && summary != null) {
            TsuyomiDialog(
                onDismissRequest = { remoteRemoveConfirmationVisible = false },
                title = "从网站书架移除",
                text = "将从当前网站书架移除《${summary.title}》。本地书架与本地阅读数据不会被删除。",
                confirmLabel = "确认移除",
                dismissLabel = "取消",
                destructive = true,
                onConfirm = {
                        remoteRemoveConfirmationVisible = false
                        if (modernFavorites) {
                            val lease = modernActionLease ?: return@TsuyomiDialog
                            val expectedPackage = packageInfo ?: return@TsuyomiDialog
                            modernActionLease = null
                            scope.launch {
                                if (!modern.authorizeFavoriteWrite(expectedPackage, false, lease)) {
                                    detail.favoriteActionUnavailable(summary, false, "从网站收藏移除授权未能保存；请核对账号与插件")
                                    return@launch
                                }
                                detail.removeSelectedBookFromWebsite(lease)
                                if (detail.selectedBook?.identity == summary.identity && modern.canPublishFavoriteResult(summary.identity) &&
                                    detail.mutation?.operation == org.tsuyomi.feature.book.DetailMutationOperation.REMOVE_FROM_REMOTE &&
                                    detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.SUCCESS)
                                    entry.savedStateHandle[RemoteBookMembershipKey] = false
                            }
                            return@TsuyomiDialog
                        }
                        scope.launch {
                            val sourceId = summary.identity.sourceId
                            val admitted = owner.flow.writebackAuthorized(sourceId, "remove") ||
                                owner.flow.authorizeWriteback(sourceId, "remove", true)
                            if (admitted) {
                                detail.removeSelectedBookFromWebsite()
                                owner.notifyLibraryChanged()
                                if (detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.SUCCESS) {
                                    entry.savedStateHandle[RemoteBookMembershipKey] = false
                                }
                            }
                        }
                },
            )
        }
    }
}


private fun NavGraphBuilder.readerRoute(
    navController: NavHostController,
    owner: SourceRouteOwner,
    readerPreferences: PortableReaderPreferences,
    onReaderPreferencesChanged: (PortableReaderPreferences) -> Unit,
    onExactChapterCompleted: suspend (BookIdentity.Remote) -> Unit,
    localBook: LocalBookFlow,
    publicationImports: PublicationImportCoordinator,
) {
    appDestination(Routes.Reader) { entry ->
        val publicationId by remember(entry) {
            entry.savedStateHandle.getStateFlow<String?>(LocalPublicationKey, null)
        }.collectAsStateWithLifecycle()
        if (publicationId != null) {
            if (localBook.admittedRouteEntryId == entry.id && localBook.identity?.publicationId == publicationId) {
                LocalBookReaderRoute(entry, localBook, navController, publicationImports, readerPreferences, onReaderPreferencesChanged)
            }
            return@appDestination
        }
        val forumSummary by remember(entry) {
            entry.savedStateHandle.getStateFlow<String?>(ForumReaderSummaryKey, null)
        }.collectAsStateWithLifecycle()
        if (forumSummary != null) {
            ForumReaderRoute(entry, owner, navController, readerPreferences, onReaderPreferencesChanged)
            return@appDestination
        }
        val scope = rememberCoroutineScope()
        val resources = LocalResources.current
        val uriHandler = LocalUriHandler.current
        var externalLink by rememberSaveable { mutableStateOf<String?>(null) }
        var externalLinkFailure by rememberSaveable { mutableStateOf<String?>(null) }
        val reader = rememberSourceReaderRouteOwner(entry, owner.flow)
        DisposableEffect(reader) {
            onDispose {
                if (!owner.hasNativeReadVerificationFrom(entry.id)) reader.clearReadVerification()
                reader.dispose()
            }
        }
        val verifiedChapterSequenceState = entry.savedStateHandle
            .getStateFlow(VerifiedChapterResultSequenceKey, 0L)
            .collectAsStateWithLifecycle()
        val verifiedChapterSequence = verifiedChapterSequenceState.value
        val requestedSourceId = entry.savedStateHandle.get<String>(ReaderSourceIdKey)
        val requestedPackageSha = entry.savedStateHandle.get<String>(ReaderPackageShaKey)
        val requestedGrant = entry.savedStateHandle.get<String>(ReaderGrantKey)
        val requestedPackageState = produceState<Pair<Boolean, org.tsuyomi.source.extensionmanager.VerifiedHxpPackage?>>(
            false to null, requestedSourceId, requestedPackageSha, requestedGrant, owner.installer.trustedInstalledPackages,
        ) {
            value = false to null
            val resolved = if (requestedSourceId != null && requestedPackageSha != null && requestedGrant != null) {
                owner.installer.resolveInstalledSource(requestedSourceId)?.takeIf {
                    it.packageSha256 == requestedPackageSha && it.effectiveGrantFingerprint.orEmpty() == requestedGrant
                }
            } else null
            value = true to resolved
        }
        val requestedPackage = requestedPackageState.value
        val packageInfo = requestedPackage.second
        val renewalPending = entry.savedStateHandle.get<Long>(NativeReadRenewalRetryKey)?.let { it > 0L } == true
        val readVerification = reader.failure?.nativeReadVerification()
        LaunchedEffect(packageInfo, readVerification) {
            if (packageInfo?.sourcePolicy != null && readVerification != null) owner.autoRenewNativeRead(packageInfo, readVerification,
                { reader.failure?.nativeReadVerification() === readVerification }, reader::clearReadVerification,
                entry.id, Routes.VerifiedChapterPage)
        }
        NativeReadRenewalRetry(owner, entry, packageInfo) {
            owner.beginExplicitNativeRead()
            packageInfo?.let { reader.restore(it); reader.load(offlineOnly = false) }
        }
        LaunchedEffect(reader, owner.flow.mediaOwnerGeneration, owner.flow.mediaRetirement, reader.failure) {
            reader.revalidateReadVerification()
        }
        val coverCache = owner.coverCacheState(packageInfo)
        LaunchedEffect(coverCache.repository, coverCache.sourceId, coverCache.packageRevision, coverCache.credentialRevision) {
            owner.flow.configureCoverRepository(coverCache)
        }
        val adjacentPreloadEnabled =
            org.tsuyomi.core.display.LocalDisplayEnvironment.current.effectiveProfile !=
                org.tsuyomi.core.display.DisplayProfile.EINK
        LaunchedEffect(reader, requestedPackage.first, packageInfo?.packageSha256, verifiedChapterSequence) {
            if (!requestedPackage.first) return@LaunchedEffect
            if (renewalPending) return@LaunchedEffect
            if (packageInfo != null && entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256) {
                reader.requireExplicitRead()
                return@LaunchedEffect
            }
            if (packageInfo == null) { reader.sourceUnavailable(); return@LaunchedEffect }
            reader.restore(packageInfo)
            if (!reader.sourceReady || verifiedChapterSequence == 0L) return@LaunchedEffect
            val sequence = verifiedChapterSequence
            try {
                reader.acceptVerifiedChapterResult()
            } finally {
                // Acceptance consumes the one-shot result before it can suspend; settle only this signal.
                if (entry.savedStateHandle.get<Long>(VerifiedChapterResultSequenceKey) == sequence) {
                    entry.savedStateHandle[VerifiedChapterResultSequenceKey] = 0L
                }
            }
        }
        LaunchedEffect(reader.sourceReady, reader.currentChapter?.chapterId,
            requestedPackage.first, packageInfo?.packageSha256, verifiedChapterSequence) {
            if (!reader.sourceReady || !requestedPackage.first || packageInfo == null || reader.currentChapter == null) return@LaunchedEffect
            if (renewalPending) return@LaunchedEffect
            if (entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256) return@LaunchedEffect
            if (verifiedChapterSequence == 0L && reader.document == null && reader.failure == null && !reader.loading) {
                reader.load()
            }
        }
        val document = reader.document.takeIf { reader.sourceReady && requestedPackage.first && packageInfo != null }
        val documentGeneration = reader.documentGeneration
        val imageGeneration = reader.imageGeneration
        val identity = document?.identity?.book ?: owner.flow.selectedBook?.identity
            ?.takeIf { reader.sourceReady && requestedPackage.first && packageInfo != null }
        val preferencesRepository =
            (LocalContext.current.applicationContext as TsuyomiApplication).readerPreferencesRepository
        key(identity) {
            val bookmarksFlow = remember(identity, owner.flow) {
                identity?.let(owner.flow::observeBookmarks) ?: flowOf(emptyList<ReaderLocator>())
            }
            val bookmarks by bookmarksFlow.collectAsStateWithLifecycle(initialValue = null)
            val flowPreference = remember(identity, preferencesRepository, readerPreferences.flow) {
                identity?.let { preferencesRepository.requestedFlow(it, readerPreferences) }
                    ?: flowOf(RequestedReaderFlow(readerPreferences.flow ?: "scroll", false))
            }
            val requestedFlow by flowPreference.collectAsStateWithLifecycle(initialValue = null)
        ReaderScreen(
            bookIdentity = identity,
            document = document,
            loading = !requestedPackage.first || reader.loading ||
                (packageInfo != null && !reader.sourceReady && reader.failure == null) ||
                (identity != null && (bookmarks == null || requestedFlow == null)),
            failure = reader.failure,
            verificationAvailable = packageInfo?.sourcePolicy == null || reader.failure?.code == SourceErrorCode.SESSION_REQUIRED ||
                reader.failure?.nativeReadVerification() != null,
            restoredLocator = reader.restoredLocator.takeIf { document != null },
            restorationGeneration = reader.restorationGeneration,
            navigationTargets = if (reader.sourceReady && packageInfo != null) reader.chapters.map {
                ReaderNavigationTarget(it.chapterId, it.title, sectionTitle = it.volumeTitle)
            } else emptyList(),
            currentContentId = reader.currentChapter?.chapterId.orEmpty(),
            bookmarks = bookmarks.orEmpty(),
            onToggleBookmark = { locator -> scope.launch { owner.flow.toggleBookmark(locator) } },
            onSelectBookmark = { locator -> scope.launch { reader.selectBookmark(locator) } },
            onReturnToOrigin = { locator -> scope.launch { reader.selectLocator(locator) } },
            onRemoveBookmark = { locator -> scope.launch { owner.flow.removeBookmark(locator) } },
            requestedFlow = requestedFlow?.flow ?: readerPreferences.flow ?: "scroll",
            hasFlowOverride = requestedFlow?.overridden == true,
            onFlowOverrideChanged = { requested ->
                identity?.let { book -> scope.launch { preferencesRepository.setFlowOverride(book, requested) } }
            },
            onSelectContent = { target ->
                reader.chapters.firstOrNull { it.chapterId == target.contentId }?.let { chapter ->
                    scope.launch { reader.selectChapter(chapter) }
                }
            },
            onSelectAdjacentContent = { target, end ->
                reader.chapters.firstOrNull { it.chapterId == target.contentId }?.let { chapter ->
                    scope.launch { reader.selectAdjacentChapter(chapter, end) }
                }
            },
            onDismissFailure = reader::dismissFailure,
            onNavigateLink = { target -> when (target) {
                is ReaderLinkTarget.Internal -> scope.launch { reader.navigateLink(target) }
                is ReaderLinkTarget.ExternalHttps -> externalLink = target.url
            } },
            onNavigateUp = { navController.navigateUp() },
            imageStates = reader.imageStates,
            imageVisibilityGeneration = imageGeneration,
            onImageVisible = { block ->
                reader.loadImage(
                    block,
                    coverCache.repository,
                    coverCache.packageRevision,
                    coverCache.credentialRevision,
                    scope,
                )
            },
            onImageHidden = { reader.hideImage(it, imageGeneration) },
            onRetryImage = { block ->
                reader.loadImage(
                    block,
                    coverCache.repository,
                    coverCache.packageRevision,
                    coverCache.credentialRevision,
                    scope,
                    retry = true,
                )
            },
            onLocatorChanged = { locator, precision ->
                scope.launch { reader.saveProgress(locator, precision, documentGeneration) }
            },
            onChapterCompleted = { chapterId ->
                val activeDocument = reader.document ?: return@ReaderScreen
                val identity = activeDocument.identity.book as? BookIdentity.Remote ?: return@ReaderScreen
                scope.launch {
                    owner.flow.markChapterCompleted(identity, chapterId)
                    onExactChapterCompleted(identity)
                }
            },
            preferences = readerPreferences,
            onPreferencesChanged = onReaderPreferencesChanged,
            onRetry = { packageInfo?.let { captured -> scope.launch { reader.restore(captured); reader.load(offlineOnly = false) } } },
            onUseOfflineCache = { packageInfo?.let { captured -> scope.launch { reader.restore(captured); reader.load(offlineOnly = true) } } },
            onOpenVerification = {
                val capability = reader.failure?.nativeReadVerification()
                if (packageInfo?.sourcePolicy != null) {
                    if (capability != null) owner.navigateToNativeReadVerification(packageInfo, capability,
                        { reader.failure?.nativeReadVerification() === capability }, reader::clearReadVerification, Routes.VerifiedChapterPage)
                    else if (reader.failure?.code == SourceErrorCode.SESSION_REQUIRED) owner.navigateToVerification()
                } else navController.navigate(Routes.VerifiedChapterPage)
            },
        )
        LaunchedEffect(
            reader,
            document,
            documentGeneration,
            bookmarks != null,
            requestedFlow != null,
            reader.loading,
            reader.failure,
            adjacentPreloadEnabled,
            coverCache.packageRevision,
            coverCache.credentialRevision,
        ) {
            if (document != null && bookmarks != null && requestedFlow != null && !reader.loading && reader.failure == null) {
                if (reader.recordMountedDocument(document, documentGeneration)) owner.notifyLibraryChanged()
                reader.preloadAdjacent(
                    scope = scope,
                    enabled = adjacentPreloadEnabled,
                    repository = coverCache.repository,
                    packageRevision = coverCache.packageRevision,
                    credentialRevision = coverCache.credentialRevision,
                )
            }
        }
        externalLink?.let { url -> TsuyomiDialog(
            title = stringResource(R.string.publication_external_link_title),
            text = resources.getString(R.string.publication_external_link_scope) + "\n" + url,
            onDismissRequest = { externalLink = null }, dismissLabel = stringResource(R.string.publication_cancel),
            confirmLabel = stringResource(R.string.publication_open_browser), onConfirm = {
                try { uriHandler.openUri(url); externalLink = null }
                catch (_: Exception) { externalLinkFailure = resources.getString(R.string.publication_external_unavailable); externalLink = null }
            },
        ) }
        externalLinkFailure?.let { message -> TsuyomiDialog(
            title = stringResource(R.string.publication_external_link_title), text = message,
            onDismissRequest = { externalLinkFailure = null }, confirmLabel = stringResource(R.string.publication_close),
            onConfirm = { externalLinkFailure = null },
        ) }
    }
}
}

private enum class VerifiedPageOperation { NONE, HOME, SEARCH, DETAIL, DIRECTORY, CHAPTER }

private data class VerificationPageRequest(
    val resolved: Boolean,
    val url: String?,
)

private fun NavGraphBuilder.verificationRoutes(navController: NavHostController, owner: SourceRouteOwner) {
    verificationRoute(navController, owner, Routes.Verification, VerifiedPageOperation.NONE)
    verificationRoute(navController, owner, Routes.VerifiedHomePage, VerifiedPageOperation.HOME)
    verificationRoute(navController, owner, Routes.VerifiedPage, VerifiedPageOperation.SEARCH)
    verificationRoute(navController, owner, Routes.VerifiedDetailPage, VerifiedPageOperation.DETAIL)
    verificationRoute(navController, owner, Routes.VerifiedDirectoryPage, VerifiedPageOperation.DIRECTORY)
    verificationRoute(navController, owner, Routes.VerifiedChapterPage, VerifiedPageOperation.CHAPTER)
}

private fun NavGraphBuilder.verificationRoute(
    navController: NavHostController,
    owner: SourceRouteOwner,
    route: String,
    operation: VerifiedPageOperation,
) {
    appDestination(route) { entry ->
        val scope = rememberCoroutineScope()
        val nativeRequest = entry.savedStateHandle.get<Boolean>(NativeReadVerificationKey) == true
        val requireCookieMetadata = entry.savedStateHandle.get<Boolean>(CookieMetadataVerificationKey) == true
        val metadataCurrent = !requireCookieMetadata || owner.cookieMetadataVerificationIsCurrent(entry.id)
        DisposableEffect(entry, requireCookieMetadata) {
            onDispose { if (requireCookieMetadata) owner.clearCookieMetadataVerification(entry.id) }
        }
        val nativeBinding = owner.nativeReadVerification(entry.id)
        val nativeCurrent = nativeBinding != null && owner.nativeReadVerificationIsCurrent(entry.id)
        LaunchedEffect(entry, nativeBinding, nativeCurrent, owner.flow.mediaOwnerGeneration, owner.flow.mediaRetirement) {
            if (nativeBinding != null && !nativeCurrent) owner.clearNativeReadVerification(entry.id)
        }
        DisposableEffect(entry, nativeRequest, operation) {
            onDispose {
                if (nativeRequest || operation == VerifiedPageOperation.CHAPTER) owner.clearNativeReadVerification(entry.id)
            }
        }
        val readerEntry = navController.previousBackStackEntry?.takeIf {
            operation == VerifiedPageOperation.CHAPTER && it.destination.route == Routes.Reader
        }
        val chapterReader = if (readerEntry != null) rememberSourceReaderRouteOwner(readerEntry, owner.flow) else null
        val chapterVerificationTarget = chapterReader?.verificationChapter ?: owner.flow.selectedChapter
        (if (nativeRequest) nativeBinding?.packageInfo?.takeIf { captured ->
                owner.installer.trustedInstalledPackages.any { it.manifest.sourceId == captured.manifest.sourceId &&
                    it.packageSha256 == captured.packageSha256 && it.effectiveGrantFingerprint == captured.effectiveGrantFingerprint }
            }
            else if (operation == VerifiedPageOperation.SEARCH) owner.verificationSearchBinding?.packageInfo
            else if (operation in setOf(VerifiedPageOperation.DETAIL, VerifiedPageOperation.DIRECTORY, VerifiedPageOperation.CHAPTER))
                owner.installer.trustedInstalledPackages.firstOrNull { it.manifest.sourceId.value == owner.flow.selectedBook?.identity?.sourceId }
            else if (operation == VerifiedPageOperation.NONE && entry.savedStateHandle.get<String>(VerificationSourceIdKey) != null)
                owner.installer.trustedInstalledPackages.firstOrNull {
                    it.manifest.sourceId.value == entry.savedStateHandle.get<String>(VerificationSourceIdKey) &&
                        it.packageSha256 == entry.savedStateHandle.get<String>(VerificationPackageShaKey)
                }
            else owner.installer.activePackage)?.let { packageInfo ->
            if (!owner.installer.isSourceEnabled(packageInfo.manifest.sourceId.value)) {
                SourceDisabledState(navController)
                return@let
            }
            if (!metadataCurrent) {
                org.tsuyomi.core.ui.components.StateView(
                    kind = org.tsuyomi.core.ui.components.TsuyomiStateKind.ERROR,
                    title = stringResource(R.string.verification_snapshot_unbound),
                    actionLabel = stringResource(R.string.verification_back),
                    onAction = { navController.navigateUp() },
                )
                return@let
            }
            val browserRouteOwner = remember(entry, packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) {
                owner.controlledBrowserRouteOwner(entry.id, packageInfo)
            }
            val browserSourceOwner = remember(entry, packageInfo.packageSha256, packageInfo.effectiveGrantFingerprint) {
                owner.flow.controlledBrowserOwner(packageInfo)
            }
            val pageRequest by produceState(
                initialValue = VerificationPageRequest(
                    resolved = operation == VerifiedPageOperation.NONE && !nativeRequest,
                    url = null,
                ),
                operation,
                nativeRequest, nativeBinding,
                owner.verificationSearchBinding?.requestId,
                owner.verificationSearchBinding?.paused?.handleId,
                owner.flow.selectedBook?.identity?.remoteBookId,
                owner.flow.home.selectedFilters,
                packageInfo.packageSha256,
                chapterVerificationTarget?.chapterId,
                chapterVerificationTarget?.url,
            ) {
                value = VerificationPageRequest(
                    resolved = true,
                    url = if (nativeRequest) owner.nativeReadVerificationUrl(entry.id) else when (operation) {
                        VerifiedPageOperation.NONE -> null
                        VerifiedPageOperation.HOME -> owner.homeVerifiedPageRequestUrl()
                        VerifiedPageOperation.SEARCH -> owner.verificationSearchBinding?.requestUrl
                        VerifiedPageOperation.DETAIL -> owner.detailVerifiedPageRequestUrl()
                        VerifiedPageOperation.DIRECTORY -> owner.directoryVerifiedPageRequestUrl()
                        VerifiedPageOperation.CHAPTER -> owner.chapterVerifiedPageRequestUrl(chapterVerificationTarget)
                    },
                )
            }
            val openLabel = when (operation) {
                VerifiedPageOperation.NONE -> if (nativeBinding != null &&
                    owner.flow.modern.readVerification("home", nativeBinding.originId) === nativeBinding.capability) {
                    stringResource(R.string.verification_open_home_page)
                } else null
                VerifiedPageOperation.SEARCH -> stringResource(R.string.verification_open_requested_page)
                VerifiedPageOperation.HOME -> stringResource(R.string.verification_open_home_page)
                VerifiedPageOperation.DETAIL -> stringResource(R.string.verification_open_detail_page)
                VerifiedPageOperation.DIRECTORY -> stringResource(R.string.verification_open_directory_page)
                VerifiedPageOperation.CHAPTER -> stringResource(R.string.verification_open_chapter_page)
            }
            val unboundMessage = when (operation) {
                VerifiedPageOperation.NONE -> null
                VerifiedPageOperation.SEARCH -> stringResource(R.string.verification_snapshot_unbound)
                VerifiedPageOperation.DETAIL -> stringResource(R.string.verification_snapshot_unbound_detail)
                VerifiedPageOperation.HOME -> stringResource(R.string.verification_snapshot_unbound)
                VerifiedPageOperation.DIRECTORY -> stringResource(R.string.verification_snapshot_unbound_directory)
                VerifiedPageOperation.CHAPTER -> stringResource(R.string.verification_snapshot_unbound_chapter)
            }
            ManualVerificationRoute(
                packageInfo = packageInfo,
                onRecognizeBookUrl = if (requireCookieMetadata || nativeRequest || packageInfo.sourcePolicy?.recognizedBookUrls == null) null else { url ->
                    owner.flow.recognizeControlledBrowserBook(packageInfo, url) { browserRouteOwner() && browserSourceOwner() }
                },
                onOpenNativeBook = if (requireCookieMetadata || nativeRequest || packageInfo.sourcePolicy?.recognizedBookUrls == null) null else { url, browserCurrent, saveSession ->
                    if (!browserSourceOwner()) false else owner.openControlledBrowserBook(
                        packageInfo, url, { browserRouteOwner() && browserCurrent() }, saveSession,
                    )
                },
                onCompleted = { scope.launch(Dispatchers.Main.immediate) { owner.completeVerification() } },
                onVerifiedPageCompleted = { owner.completeVerifiedPage() },
                onCancel = { owner.clearNativeReadVerification(entry.id); navController.navigateUp() },
                verifiedPageRequestUrl = pageRequest.url,
                verifiedPageRequestResolved = pageRequest.resolved,
                requireExactRequest = nativeRequest,
                requireCookieMetadata = requireCookieMetadata,
                cookieMetadataOwnerCurrent = { owner.cookieMetadataVerificationIsCurrent(entry.id) },
                automaticRenewal = !requireCookieMetadata && nativeBinding?.automaticRenewal == true,
                onAutomaticRenewalAborted = { owner.abortAutomaticNativeReadRenewal(entry.id) },
                classifyRenewalPage = if (nativeRequest) ({ snapshot -> owner.classifyNativeReadRenewal(entry.id, snapshot) }) else null,
                admitRequestedPage = if (nativeRequest) ({ owner.nativeReadVerificationUrl(entry.id) }) else null,
                onUseVerifiedPage = if (nativeRequest || packageInfo.sourcePolicy != null && operation != VerifiedPageOperation.SEARCH) null else when (operation) {
                    VerifiedPageOperation.NONE -> null
                    VerifiedPageOperation.SEARCH -> owner.verificationSearchBinding?.paused?.let { owner::useSearchVerifiedPage }
                    VerifiedPageOperation.HOME -> owner::useHomeVerifiedPage
                    VerifiedPageOperation.DETAIL -> owner::useDetailVerifiedPage
                    VerifiedPageOperation.DIRECTORY -> owner::useDirectoryVerifiedPage
                    VerifiedPageOperation.CHAPTER -> { snapshot -> owner.useChapterVerifiedPage(snapshot, chapterVerificationTarget) }
                },
                verifiedPageOpenLabel = openLabel,
                verifiedPageUnboundMessage = unboundMessage,
            )
        } ?: org.tsuyomi.core.ui.components.StateView(
            kind = org.tsuyomi.core.ui.components.TsuyomiStateKind.ERROR,
            title = stringResource(if (operation == VerifiedPageOperation.SEARCH) R.string.verification_search_expired else R.string.verification_snapshot_unbound),
            actionLabel = stringResource(R.string.verification_back),
            onAction = { owner.clearNativeReadVerification(entry.id); navController.navigateUp() },
        )
    }
}

private val BookFailureDiagnosticStages = setOf(
    "source", "source-session", "source-native-read", "source-policy-exports", "detail-restore",
    "detail-network", "detail-network-request", "detail-classify", "detail-parse", "detail-admission",
    "directory-network", "directory-network-request", "directory-classify", "directory-parse", "directory-admission",
    "search-descriptor", "normalized-cache",
)

private val BookFailureDiagnosticCodes = buildSet {
    org.tsuyomi.core.network.HostNetworkError.entries.forEach { add(it.name.lowercase()) }
    org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.entries.forEach { add(it.wireValue) }
    addAll(listOf(
        "native_unavailable", "memory_limit", "execution_limit", "js_exception", "missing_function",
        "invalid_arguments", "non_json_result", "closed", "source-session-superseded", "source-not-open",
        "source-untrusted-or-closed", "requested-source-unavailable", "wrong-book-identity",
        "invalid-native-request", "native-read-network-only", "invalid-request-dto", "invalid-json-result",
        "invalid-detail", "invalid-directory", "invalid-search-descriptor", "invalid-page-classification",
        "wrong-page", "session-required", "expired-cursor", "client-closed", "detail-miss", "directory-miss",
    ))
}

@Composable
private fun <T, R> SourceBookState<T>.toBookScreenState(readVerificationAvailable: Boolean = true, transform: (T) -> R): BookScreenState<R> = when (this) {
    SourceBookState.Loading -> BookScreenState.Loading
    is SourceBookState.Content -> BookScreenState.Content(transform(value))
    is SourceBookState.Failure -> BookScreenState.Failure(
        message = if (diagnostic.safeCode == "source-disabled" || diagnostic.safeCode == "favorites-pull-disabled") {
            modernFailureMessage(diagnostic.safeCode)
        } else stringResource(
            R.string.verification_snapshot_diagnostic,
            diagnostic.stage.takeIf { it in BookFailureDiagnosticStages } ?: "source",
            diagnostic.safeCode.takeIf { it in BookFailureDiagnosticCodes } ?: code.name,
        ),
        verificationRequired = code == SourceErrorCode.SESSION_REQUIRED || code == SourceErrorCode.VERIFICATION_REQUIRED && readVerificationAvailable,
    )
}
