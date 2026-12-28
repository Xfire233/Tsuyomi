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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import org.tsuyomi.core.ui.components.TsuyomiInlineLoadingIndicator
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.draw.clipToBounds
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerItemVisible
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.runtime.DisposableEffect
import org.tsuyomi.core.ui.components.TsuyomiDialog
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.ui.components.TsuyomiCheckboxRow
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.ui.components.TsuyomiMenuItem
import org.tsuyomi.core.ui.components.rememberTsuyomiMeasuredPagerState
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.components.TsuyomiSnackbarHost
import org.tsuyomi.core.ui.components.rememberTsuyomiSnackbarState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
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
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.source.extensionmanager.RemoteOperation
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.feature.book.BookDetailScreen
import org.tsuyomi.feature.book.BookDestinationMenu
import org.tsuyomi.feature.book.bookDestinationMenuItemCount
import org.tsuyomi.feature.book.bookDestinationMenuItemKey
import org.tsuyomi.feature.book.DetailMutationReason
import org.tsuyomi.feature.book.detailMutationReasonResource
import org.tsuyomi.feature.book.DetailCollectionDestination
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.book.BookDetailContent
import org.tsuyomi.feature.book.BookDirectory
import org.tsuyomi.feature.book.BookScreenState
import org.tsuyomi.feature.book.unavailableChaptersNotice
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceDirectoryUnit
import org.tsuyomi.shared.sourcecontract.ReaderNavigationCountUnit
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

// Forum Detail caches physical pages only. Owner chapters need Reader's verified span and boundaries.
internal fun SourceDirectory.supportsDetailCache(forum: Boolean): Boolean =
    chapters.isNotEmpty() && (!forum || unit == SourceDirectoryUnit.PAGE)

// A familiar label can suggest a menu item, never prove group membership or bind an ADD.
internal fun proposedWebsiteTarget(targets: List<RemoteTarget>): RemoteTarget? =
    targets.singleOrNull { it.displayName == "默认书架" || it.displayName == "默认" }

private sealed interface DestinationMenuOrigin {
    data object Disclosure : DestinationMenuOrigin
    class Drop(val proposed: RemoteTarget?, val current: () -> Boolean) : DestinationMenuOrigin
}

private sealed interface DestinationFeedback {
    data class Text(val value: String) : DestinationFeedback
    data class Resource(@androidx.annotation.StringRes val id: Int) : DestinationFeedback
}

internal fun NavGraphBuilder.sourceRoutes(
    navController: NavHostController,
    owner: SourceRouteOwner,
    libraryFlow: LibraryFlowController,
    readerPreferences: PortableReaderPreferences,
    onReaderPreferencesChanged: (PortableReaderPreferences) -> Unit,
    detailChrome: @Composable (SourceDetailRouteOwner, VerifiedHxpPackage?, NavBackStackEntry, Boolean?, org.tsuyomi.core.ui.components.TsuyomiOverflowAction?) -> Unit,
    onExactChapterCompleted: suspend (BookIdentity.Remote, String, () -> Boolean) -> Unit,
    onRequestRemoveFromLibrary: () -> Unit,
    localBook: LocalBookFlow,
    publicationImports: PublicationImportCoordinator,
    sourceHomeList: () -> Boolean,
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

/** Keep the shared token flow attached; surface ownership wraps, but never replaces, the admitted continuation. */
@Composable
internal fun NativeReadRenewalRetry(
    owner: SourceRouteOwner,
    entry: NavBackStackEntry,
    packageInfo: VerifiedHxpPackage?,
    runRetry: suspend (suspend () -> Unit) -> Unit = { it() },
    retry: suspend () -> Unit,
) {
    val retryCurrent by rememberUpdatedState(retry)
    val runRetryCurrent by rememberUpdatedState(runRetry)
    LaunchedEffect(owner, entry, packageInfo?.packageSha256, packageInfo?.effectiveGrantFingerprint) {
        entry.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            entry.savedStateHandle.getStateFlow(NativeReadRenewalRetryKey, 0L).collect { token ->
                if (token > 0L && packageInfo != null && entry.savedStateHandle.get<Long>(NativeReadRenewalRetryKey) == token) {
                    entry.savedStateHandle[NativeReadRenewalRetryKey] = 0L
                    owner.consumeNativeReadRenewalRetry(entry.id, token, packageInfo, retryCurrent)?.let { admitted -> runRetryCurrent(admitted) }
                }
            }
        }
    }
}

/** A verified return owns this activation. Consuming its one-shot token does not finish the read. */
@Composable
internal fun rememberSourceEntryRenewal(
    owner: SourceRouteOwner,
    entry: NavBackStackEntry,
    packageInfo: VerifiedHxpPackage,
    foreground: Boolean,
    retry: suspend () -> Unit,
): Boolean {
    if (!foreground) return false
    return key(owner, entry, packageInfo, owner.credentialGeneration) {
        val token by entry.savedStateHandle.getStateFlow(NativeReadRenewalRetryKey, 0L).collectAsState()
        var running by remember { mutableStateOf(false) }
        if (token > 0L || running) {
            NativeReadRenewalRetry(owner, entry, packageInfo, runRetry = { admitted ->
                running = true
                try { admitted() } finally { running = false }
            }, retry = retry)
        }
        running || token > 0L && owner.hasNativeReadRenewalRetry(entry.id, packageInfo)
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
            inventoryReady = owner.installer.installedLoaded,
            onRetryInventory = { scope.launch { owner.installer.restoreInstalled() } },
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
                    icon = SourceIconCache.iconFor(verified),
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
                scope.launch(Dispatchers.Main.immediate, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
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
            onSessionChoice = owner.installer::selectSessionChoice,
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

internal fun NavGraphBuilder.sourceHomeRoute(
    navController: NavHostController,
    owner: SourceRouteOwner,
    list: () -> Boolean,
) {
    appDestination(Routes.SourceHome, homeSearchOwner = owner) { entry ->
        val packageInfo = owner.installer.activePackage
        if (packageInfo != null && !owner.installer.isSourceEnabled(packageInfo.manifest.sourceId.value)) {
            SourceDisabledState(navController)
            return@appDestination
        }
        if (packageInfo?.sourcePolicy?.home != null) {
            // Title switches reuse this entry. Replace the pager and its item provider together:
            // the departing source may have more tabs than the incoming source.
            key(packageInfo.packageSha256) {
                ModernSourceHome(owner, navController, packageInfo, entry, packageInfo.hasSourceHomeLayouts && list())
            }
            return@appDestination
        }
        owner.catalog(entry, true)
    }
}

/** Move the one live Standard catalog, not a second Home, while its direct Detail covers it. */
@Composable
internal fun DetailCaller(owner: SourceRouteOwner, detail: NavBackStackEntry, settled: Boolean) {
    val home = remember(detail) {
        owner.homeCaller()?.takeIf { it.id == detail.arguments?.getString(BookCallerEntryKey) }
    } ?: return
    val flow = owner.flow
    val epoch = remember { flow.homePresentationEpoch }
    val credential = remember { owner.credentialGeneration }
    if (!settled || epoch != flow.homePresentationEpoch || credential != owner.credentialGeneration ||
        LocalDisplayEnvironment.current.effectiveProfile != DisplayProfile.STANDARD) return
    val pkg = owner.installer.activePackage ?: return
    if (pkg.sourcePolicy?.home != null || pkg.packageSha256 != detail.arguments?.getString(DetailPackageShaKey) ||
        !owner.installer.isSourceEnabled(pkg.manifest.sourceId.value) || flow.home.activePage == null) return
    Layout(
        modifier = Modifier.clipToBounds().clearAndSetSemantics {}.focusProperties { canFocus = false },
        content = { owner.catalog(home, false) },
    ) { _, _ -> layout(0, 0) {} }
}

@Composable
internal fun LegacyHome(owner: SourceRouteOwner, navController: NavHostController, entry: NavBackStackEntry, visible: Boolean) {
    val scope = rememberCoroutineScope()
    val flow = owner.flow
    val packageInfo = owner.installer.activePackage
    val activeRevision = packageInfo?.packageSha256
    val filtersExpanded by entry.savedStateHandle
        .getStateFlow(SourceHomeFiltersExpandedKey, false)
        .collectAsStateWithLifecycle(lifecycleOwner = entry)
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

    if (visible && navController.isCurrentSourceEntry(entry)) {
        LaunchedEffect(packageInfo, owner.credentialGeneration) {
            packageInfo?.let { selected ->
                val opened = flow.openHome(selected)
                if (opened != SourceSessionOpenResult.SUPERSEDED && opened != SourceSessionOpenResult.UNAVAILABLE &&
                    flow.homeState is org.tsuyomi.feature.browse.SourceHomeViewState.Idle) {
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
    }

    CompositionLocalProvider(LocalLifecycleOwner provides entry, LocalTsuyomiPagerItemVisible provides visible) {
        key(activeRevision) {
            SourceHomeScreen(
                sourceName = packageInfo?.manifest?.displayName.orEmpty(),
                state = flow.home.presentationState(),
                filtersExpanded = filtersExpanded,
                onFiltersExpandedChange = { entry.savedStateHandle[SourceHomeFiltersExpandedKey] = it },
                onSelectPrimary = { value ->
                    if (navController.currentBackStackEntry === entry) flow.home.selectPrimary(value, load)
                },
                onSelectFilters = { filters -> flow.home.selectFilters(filters, load) },
                onRefresh = { flow.home.refresh(refreshLoad) },
                onLoadMore = { flow.home.append(load) },
                onPreviousPage = flow.home::previousCursorPage,
                onNextPage = { flow.home.nextCursorPage(load) },
                onRetryReplacement = { flow.home.retryReplacement(refreshLoad) },
                onUseOfflineCache = { flow.home.useOfflineCache(loadOffline) },
                onOpenBook = { book ->
                    scope.launch(Dispatchers.Main.immediate, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        if (packageInfo != null) owner.openHomeBook(packageInfo, book, entry)
                    }
                },
                onOpenFeature = { feature -> flow.home.openFeature(feature, load) },
                onOpenVerification = { navController.navigate(Routes.VerifiedHomePage) },
                onScrollPositionChanged = flow.home::updateScrollPosition,
                coverState = { book ->
                    // A covered, unplaced catalog does not follow other routes' media updates.
                    // Read the live, authority-checked state again before any preview is placed.
                    if (visible || book.coverUrl.isNullOrBlank()) flow.coverState(book)
                    else remember(book) { flow.coverState(book) }
                },
                onCoverVisibility = flow::setCoverVisible,
            )
        }
    }
}


private fun NavGraphBuilder.remoteLibraryRoute(
    navController: NavHostController,
    owner: SourceRouteOwner,
    libraryFlow: LibraryFlowController,
) {
    listOf(Routes.LibraryMirror, Routes.LibraryMirrorFolder).forEach { routePattern ->
        appDestination(routePattern) { entry ->
        val scope = rememberCoroutineScope()
        val mirrorBindingId = entry.arguments?.getString("bindingId")
        val mirrorTargetId = entry.arguments?.getString("targetId")
        fun currentMirrorPackage() = mirrorBindingId?.let { sourceId ->
            owner.installer.trustedInstalledPackage(sourceId)
        }
        val mirrorPackage = currentMirrorPackage()
        val application = owner.flow.applicationContext as TsuyomiApplication
        val handoverRevision by application.sourceCredentials.handoverChanges.collectAsState()
        val handoverGeneration = remember(application, mirrorPackage, handoverRevision) {
            mirrorPackage?.let { SourceGatewayFactory.ownerGeneration(application, it) }
        }
        if (mirrorPackage?.sourcePolicy?.favorites != null) {
            ModernSourceMirror(owner, navController, mirrorPackage, entry, handoverGeneration)
            return@appDestination
        }
        val visibleTargetId = mirrorTargetId
        val groupingEnabled = visibleTargetId != null || mirrorBindingId?.let(libraryFlow::isWebsiteGroupingEnabled) == true
        val legacyPullDisabled = mirrorDisabledReason(owner, mirrorBindingId)
        val foreground = navController.isCurrentSourceEntry(entry)
        val credential = owner.credentialGeneration
        fun enabledRevision() = mirrorBindingId?.let { owner.installer.sourcePolicies[it] }?.takeIf { it.sourceEnabled }?.sourceEnabledRevision
        val revision = enabledRevision()
        val remote = key(visibleTargetId != null && foreground) {
            rememberSourceRemoteLibraryRouteOwner(
                entry = entry,
                flow = owner.flow,
                source = mirrorPackage,
                credentialGeneration = credential,
                handoverGeneration = handoverGeneration,
                sourceRevision = revision,
                packageProvider = { currentMirrorPackage()?.takeIf { owner.credentialGeneration == credential && enabledRevision() == revision } },
            )
        }
        if (visibleTargetId != null) DisposableEffect(remote) {
            onDispose { remote.retireFolder() }
        }
        LaunchedEffect(remote, visibleTargetId, mirrorPackage, foreground, handoverGeneration, legacyPullDisabled) {
            fun current() = navController.currentBackStackEntry === entry && owner.credentialGeneration == credential &&
                currentMirrorPackage() == mirrorPackage
            if (!foreground || !current()) return@LaunchedEffect
            mirrorPackage?.let { pkg ->
                if (owner.flow.open(pkg) == SourceSessionOpenResult.SUPERSEDED || !current()) return@LaunchedEffect
                remote.restore(pkg.manifest.sourceId.value)
                if (!current()) return@LaunchedEffect
                remote.selectTarget(visibleTargetId)
                val hasRetainedCache = remote.hasCurrentMirror() && (remote.books.isNotEmpty() || remote.status == RemoteLibraryRouteStatus.Empty)
                if (hasRetainedCache && legacyPullDisabled == null && handoverGeneration != null &&
                    owner.flow.shouldAutoRefreshLegacyMirror(pkg) && current() && remote.hasCurrentMirror()
                ) {
                    remote.refresh(intent = SourceRequestIntent.FOLDER_PULL) { navController.currentBackStackEntry === entry }
                    owner.notifyLibraryChanged()
                }
            }
        }
        val mirrorMounted = remote.hasCurrentMirror()
        val mountedBooks = if (mirrorMounted) remote.books else emptyList()
        val mountedCredential = owner.credentialGeneration
        fun currentOwner() = remote.hasCurrentMirror() && owner.credentialGeneration == mountedCredential &&
            currentMirrorPackage() == mirrorPackage
        fun mounted() = currentOwner() && remote.books === mountedBooks
        val targets = if (mirrorMounted) remote.targets else emptyList()
        val missingTarget = mirrorMounted && visibleTargetId != null && targets.none { it.targetId == visibleTargetId }
        val visibleBooks = if (missingTarget) emptyList() else mountedBooks
        val status = when {
            handoverGeneration == null && mirrorPackage != null -> RemoteLibraryRouteStatus.VerificationRequired
            missingTarget ->
                RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
            mirrorMounted || remote.status is RemoteLibraryRouteStatus.Failure ||
                remote.status == RemoteLibraryRouteStatus.LoginRequired || remote.status == RemoteLibraryRouteStatus.VerificationRequired || remote.loading -> remote.status
            else -> RemoteLibraryRouteStatus.Idle
        }
        val refreshUnavailable = legacyPullDisabled != null || mirrorPackage?.hasWebsiteFavorites != true
        val viewState = when (status) {
            RemoteLibraryRouteStatus.Idle -> RemoteLibraryViewState.IDLE
            RemoteLibraryRouteStatus.Loading -> if (visibleBooks.isEmpty()) RemoteLibraryViewState.LOADING else RemoteLibraryViewState.CONTENT
            RemoteLibraryRouteStatus.Content -> RemoteLibraryViewState.CONTENT
            RemoteLibraryRouteStatus.Empty -> if (visibleTargetId == null && targets.isNotEmpty() && groupingEnabled) RemoteLibraryViewState.CONTENT else RemoteLibraryViewState.EMPTY
            RemoteLibraryRouteStatus.LoginRequired -> if (visibleBooks.isEmpty()) RemoteLibraryViewState.LOGIN_REQUIRED else RemoteLibraryViewState.CONTENT
            RemoteLibraryRouteStatus.VerificationRequired -> if (visibleBooks.isEmpty()) RemoteLibraryViewState.VERIFICATION_REQUIRED else RemoteLibraryViewState.CONTENT
            RemoteLibraryRouteStatus.Cancelled -> if (visibleBooks.isEmpty()) RemoteLibraryViewState.CANCELLED else RemoteLibraryViewState.CONTENT
            is RemoteLibraryRouteStatus.Failure -> if (visibleBooks.isEmpty()) RemoteLibraryViewState.ERROR else RemoteLibraryViewState.CONTENT
            is RemoteLibraryRouteStatus.Copied -> RemoteLibraryViewState.COPIED
            is RemoteLibraryRouteStatus.Mutation ->
                if (remote.books.isEmpty()) RemoteLibraryViewState.EMPTY else RemoteLibraryViewState.CONTENT
        }
        val message = when (status) {
            is RemoteLibraryRouteStatus.Failure -> stringResource(
                when (status.safeCode) {
                    "source-disabled" -> R.string.source_disabled_reason
                    "favorites-pull-disabled" -> R.string.source_favorites_pull_disabled_reason
                    "offline", "offline_miss", "network-offline" -> R.string.remote_mirror_network_cause
                    "timeout", "network-timeout" -> R.string.remote_mirror_timeout_cause
                    "access-denied" -> R.string.remote_mirror_access_denied
                    "empty-content" -> R.string.remote_mirror_content_missing
                    "source-not-open", "source-changed", "source-unavailable", "remote-read-not-granted", "mirror-owner-unavailable" ->
                        R.string.remote_mirror_source_cause
                    else -> R.string.remote_mirror_read_cause
                },
            )
            RemoteLibraryRouteStatus.LoginRequired -> if (visibleBooks.isEmpty()) null else
                stringResource(org.tsuyomi.feature.library.R.string.remote_library_login_message)
            RemoteLibraryRouteStatus.VerificationRequired -> if (visibleBooks.isEmpty()) null else
                stringResource(org.tsuyomi.feature.library.R.string.remote_library_verification_message)
            is RemoteLibraryRouteStatus.Copied -> stringResource(
                R.string.remote_library_copy_result,
                status.total,
                status.added,
            )
            is RemoteLibraryRouteStatus.Mutation -> {
                val siteLabel = mirrorPackage?.manifest?.displayName?.takeIf(String::isNotBlank) ?: mirrorBindingId.orEmpty()
                val operation = if (status.operation == "remove") stringResource(R.string.source_mirror_unfavorite_site, siteLabel) else "移动网站收藏"
                when (val result = status.result) {
                    RemoteMutationUiResult.Confirmed -> status.targetName?.let { "已${operation}至「$it」" } ?: "已完成：$operation"
                    RemoteMutationUiResult.CurrentStateObserved -> "已刷新当前状态；请核对后继续操作"
                    RemoteMutationUiResult.Unresolved -> "${operation}结果待确认"
                    RemoteMutationUiResult.Cancelled -> "${operation}已取消"
                    is RemoteMutationUiResult.Failure -> "${operation}未完成。${org.tsuyomi.feature.book.detailMutationReasonMessage(
                        org.tsuyomi.feature.book.DetailMutationReason.fromSafeCode(result.safeCode) ?: org.tsuyomi.feature.book.DetailMutationReason.FAILED)}"
                }
            }
            else -> null
        }
        val pinFailureMessage = stringResource(R.string.library_read_failure_safe)
        val artwork = remember(mirrorPackage, owner.credentialGeneration, owner.flow.mediaRetirement, handoverGeneration) { FavoriteMirrorArtwork() }
        var statusNotice by remember(mirrorPackage, owner.credentialGeneration, handoverGeneration) { mutableStateOf<String?>(null) }
        val canRefreshBooks = mirrorPackage?.manifest?.sourceId?.value?.let(owner.installer::isSourceEnabled) == true
        val deviceOnline = owner.flow.isDeviceOnline()
        val resources = LocalResources.current
        val resolvedSourceId = mirrorBindingId.orEmpty()
        val resolvedSourceName = mirrorPackage?.manifest?.displayName.orEmpty()
        val selectedMirrorIds = if (mirrorMounted && !missingTarget) remote.selectedIds else emptySet()
        fun moveCurrent() = navController.currentBackStackEntry === entry && remote.books === mountedBooks &&
            remote.targets === targets && (visibleTargetId != null || libraryFlow.isWebsiteGroupingEnabled(resolvedSourceId))
        fun submitMove(book: SourceBookSummary, target: RemoteTarget) {
            scope.launch(Dispatchers.Main.immediate) {
                remote.confirmMove(book, target, ::moveCurrent)
                owner.notifyLibraryChanged()
            }
        }
        BackHandler(enabled = foreground && selectedMirrorIds.isNotEmpty()) {
            remote.clearSelection()
        }
        RemoteLibraryScreen(
            sourceId = resolvedSourceId,
            sourceName = resolvedSourceName,
            books = visibleBooks,
            selectedIds = selectedMirrorIds,
            state = viewState,
            message = statusNotice ?: legacyPullDisabled?.let { modernFailureMessage(it) } ?: message
                ?: if (!deviceOnline && visibleBooks.isNotEmpty()) stringResource(R.string.source_mirror_offline_cache_notice) else null,
            refreshFailure = status is RemoteLibraryRouteStatus.Failure && visibleBooks.isNotEmpty(),
            onNavigateUp = { navController.navigateUp() },
            onRefresh = if (refreshUnavailable || handoverGeneration == null || remote.loading) null else ({ scope.launch(Dispatchers.Main.immediate) {
                val expected = mirrorPackage ?: return@launch
                if (navController.currentBackStackEntry !== entry ||
                    SourceGatewayFactory.ownerGeneration(application, expected) != handoverGeneration ||
                    !owner.flow.controlledBrowserOwner(expected)()) return@launch
                statusNotice = null
                remote.refresh(intent = SourceRequestIntent.FOLDER_PULL) { navController.currentBackStackEntry === entry }
                libraryFlow.reload(pinFailureMessage)
            } }),
            onToggleSelection = remote::toggleSelection,
            onClearSelection = remote::clearSelection,
            onRequestCopy = if (!mirrorMounted || missingTarget || !remote.canCopyMirror()) null else ({
                scope.launch(Dispatchers.Main.immediate) {
                    if (navController.currentBackStackEntry !== entry || !mounted() || remote.selectedIds != selectedMirrorIds) return@launch
                    if (remote.requestCopy() != null) owner.notifyLibraryChanged()
                }
            }),
            onOpenVerification = owner::navigateToVerification,
            onOpenBook = { book ->
                scope.launch(Dispatchers.Main.immediate) {
                    val expected = mirrorPackage ?: return@launch
                    if (!currentOwner()) return@launch
                    if (visibleTargetId != null && remote.targets.none { it.targetId == visibleTargetId }) return@launch
                    if (remote.books !== mountedBooks && book !in remote.books) return@launch
                    owner.openFavoriteDetail(expected, book, entry)
                }
            },
            onOpenTarget = { targetId ->
                if (mirrorBindingId != null && groupingEnabled && mounted() && targets.any { it.targetId == targetId }) {
                    navController.navigate(Routes.libraryMirrorFolder(mirrorBindingId, targetId))
                }
            },
            groupingEnabled = groupingEnabled,
            onGroupingEnabledChange = { enabled ->
                mirrorBindingId?.let { sourceId ->
                    scope.launch {
                        libraryFlow.setWebsiteGroupingEnabled(sourceId, enabled, pinFailureMessage)
                        if (!enabled && visibleTargetId != null && navController.currentBackStackEntry === entry) navController.navigateUp()
                    }
                }
            },
            targets = targets,
            selectedTargetId = visibleTargetId,
            websiteRemovalAvailable = remote.canMutateMirror(),
            unresolvedBookOperations = if (mirrorMounted) remote.unresolvedBookOperations else emptyMap(),
            removeConfirmationBook = remote.removeConfirmationBook.takeIf { mirrorMounted },
            onDismissRemoveConfirmation = remote::dismissRemove,
            onConfirmRemove = { book ->
                scope.launch {
                    remote.confirmRemove(book)
                    owner.notifyLibraryChanged()
                }
            },
            onRequestRemoveBook = { book -> scope.launch { remote.requestRemove(book) } },
            onRequestMoveBook = { book, dropTarget ->
                if (moveCurrent() && remote.requestMove(book)) {
                    // A Standard drop has already picked its target; the menu waits for the picker.
                    if (dropTarget != null) submitMove(book, dropTarget)
                }
            },
            moveTargetSelectionBook = remote.moveTargetSelectionBook.takeIf { mirrorMounted },
            onDismissMoveSelection = remote::dismissMove,
            onConfirmMove = ::submitMove,
            onCheckUpdates = if (!canRefreshBooks || handoverGeneration == null || resolvedSourceId.isBlank()) null else ({
                application.updateScheduler.enqueueManual(resolvedSourceId)
                statusNotice = resources.getString(R.string.source_mirror_updates_enqueued, resolvedSourceName.ifBlank { resolvedSourceId })
            }),
            coverState = { book -> artwork.coverState(owner.flow, book, mirrorPackage, navController, entry,
                foreground = foreground, resolveMissing = canRefreshBooks && !remote.loading && deviceOnline,
                mounted = ::mounted) },
        )
        }
    }
}

// Capture one value for both the effect key and its startup guard, including on remount.
@Composable
internal fun NavHostController.isCurrentSourceEntry(entry: NavBackStackEntry): Boolean =
    currentBackStackEntryFlow.collectAsState(initial = currentBackStackEntry).value === entry

private fun NavGraphBuilder.searchRoute(
    owner: SourceRouteOwner,
) {
    appDestination(Routes.Search, homeSearchOwner = owner) { entry ->
        val scope = rememberCoroutineScope()
        val search = rememberSourceSearchRouteOwner(entry, owner)
        val layout by search.layout.collectAsStateWithLifecycle()
        val state = search.uiState
        val displayedState = remember(state, layout) {
            if (state.layout == layout) state else state.copy(layout = layout)
        }
        LaunchedEffect(search, owner.installer.managementRevision, owner.installer.sourcePolicies, owner.credentialGeneration) {
            search.revalidateLeases()
        }
        LaunchedEffect(search) { search.initialize() }
        SearchScreen(
            state = displayedState,
            onAction = { action ->
                when (action) {
                    is SearchAction.Verify -> owner.openSearchVerification(search, action.sourceId)
                    is SearchAction.OpenBook -> scope.launch(
                        Dispatchers.Main.immediate,
                        start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED,
                    ) { owner.openSearchBook(search, action.book) }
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
    detailChrome: @Composable (SourceDetailRouteOwner, VerifiedHxpPackage?, NavBackStackEntry, Boolean?, org.tsuyomi.core.ui.components.TsuyomiOverflowAction?) -> Unit,
    onRequestRemoveFromLibrary: () -> Unit,
    localBook: LocalBookFlow,
    publicationImports: PublicationImportCoordinator,
) {
    appDestination(Routes.Detail, detailOwner = owner) { entry ->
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
        val detailEntryToken = remember(detail, entry) { Any() }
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
        val installed = requestedSourceId?.let(owner.installer::trustedInstalledPackage)
        val initialResolved = installed?.takeIf { requestedPackageSha == null || it.packageSha256 == requestedPackageSha }
        val requestedPackageState = produceState<Pair<Boolean, VerifiedHxpPackage?>>(
            (initialResolved != null) to initialResolved, requestedSourceId, requestedPackageSha, installed, owner.credentialGeneration,
        ) {
            value = (initialResolved != null) to initialResolved
            if (initialResolved != null && owner.installer.isCurrentInstallation(initialResolved)) return@produceState
            val resolved = requestedSourceId?.let { owner.installer.resolveInstalledSource(it) }
                ?.takeIf { (requestedPackageSha == null || it.packageSha256 == requestedPackageSha) &&
                    owner.installer.isCurrentInstallation(it) }
            value = true to resolved
        }
        val requestedPackage = requestedPackageState.value
        val packageInfo = requestedPackage.second
        val modern = owner.flow.modern
        val favoriteSourcePolicy = packageInfo?.manifest?.sourceId?.value?.let(owner.installer.sourcePolicies::get)
        ModernReadRecoveryLifetime(owner, entry)
        DisposableEffect(detail, entry) {
            onDispose {
                if (!owner.hasCurrentNativeReadRecoveryFrom(entry.id, owner.flow.operationPackage)) detail.clearFavoriteReadRecovery()
            }
        }
        var websiteVisit by remember(entry) { mutableStateOf(0L) }
        val visit = websiteVisit
        val activeCredential = owner.credentialGeneration
        val sourceRevision = favoriteSourcePolicy?.sourceEnabledRevision
        DisposableEffect(entry) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) websiteVisit++
            }
            entry.lifecycle.addObserver(observer)
            onDispose {
                entry.lifecycle.removeObserver(observer)
                websiteVisit++
            }
        }
        fun foreground() = websiteVisit == visit && entry.lifecycle.currentState == Lifecycle.State.RESUMED &&
            owner.credentialGeneration == activeCredential
        var legacyFavoriteFeedback by remember(packageInfo, detail.selectedBook?.identity, owner.credentialGeneration) {
            mutableStateOf<RemoteLibrarySnapshotRefreshResult?>(null)
        }
        var legacyMembership by remember(packageInfo, detail.selectedBook?.identity, owner.credentialGeneration) { mutableStateOf<Boolean?>(null) }
        var legacyFavoriteWorking by remember { mutableStateOf(false) }
        suspend fun refreshDetailFavorites() {
            val book = (detail.state as? SourceBookState.Content)?.value?.summary ?: return
            val expectedPackage = packageInfo ?: return
            if (mirrorDisabledReason(owner, expectedPackage.manifest.sourceId.value) != null) return
            if (!foreground() || navController.currentBackStackEntry !== entry || modern.working || detail.selectedBook?.identity != book.identity ||
                book.identity.sourceId != expectedPackage.manifest.sourceId.value) return
            if (expectedPackage.sourcePolicy != null) {
                owner.beginExplicitNativeRead()
                detail.clearReadVerification()
                detail.refreshFavoriteMembership(expectedPackage, entry.id, foreground = ::foreground)
            } else {
                if (legacyFavoriteWorking) return
                val current = owner.flow.controlledBrowserOwner(expectedPackage)
                if (!current()) return
                legacyFavoriteWorking = true
                legacyFavoriteFeedback = null
                try {
                    val feedback = detail.refreshLegacyFavorites(expectedPackage, ::foreground)
                    val result = feedback is RemoteLibrarySnapshotRefreshResult.Success
                    val membership = if (result) owner.flow.remoteLibrary.knownFavoriteMembership(expectedPackage, book.identity) else null
                    if (foreground() && current() && navController.currentBackStackEntry === entry && detail.selectedBook?.identity == book.identity) {
                        if (result) {
                            legacyMembership = membership
                            entry.savedStateHandle[RemoteBookMembershipKey] = membership
                        }
                        legacyFavoriteFeedback = feedback
                    }
                } finally { legacyFavoriteWorking = false }
            }
        }
        val favoriteReadVerification = modern.readVerification("favorites", entry.id)
        LaunchedEffect(packageInfo, favoriteReadVerification) {
            if (packageInfo != null && favoriteReadVerification != null && !modern.verificationNavigationBlocked)
                owner.autoRenewNativeRead(packageInfo, favoriteReadVerification,
                    { modern.readVerification("favorites", entry.id) === favoriteReadVerification }, modern::clearReadVerification, entry.id)
        }
        val renewalRetryToken by entry.savedStateHandle
            .getStateFlow(NativeReadRenewalRetryKey, 0L)
            .collectAsStateWithLifecycle()
        val renewalPending = renewalRetryToken > 0L && packageInfo?.let { owner.hasNativeReadRenewalRetry(entry.id, it) } == true
        val favoriteReadPending = detail.favoriteReadRecoveryIsCurrent(packageInfo, entry.id,
            owner.hasCurrentNativeReadRecoveryFrom(entry.id, packageInfo))
        val detailFailed = detail.state is SourceBookState.Failure
        val readVerification = if (detailFailed) detail.detailReadVerification else detail.directoryReadVerification
        LaunchedEffect(packageInfo, readVerification) {
            if (packageInfo?.sourcePolicy != null && readVerification != null) owner.autoRenewNativeRead(packageInfo, readVerification,
                { (if (detailFailed) detail.detailReadVerification else detail.directoryReadVerification) === readVerification },
                detail::clearReadVerification, entry.id, if (detailFailed) Routes.VerifiedDetailPage else Routes.VerifiedDirectoryPage)
        }
        NativeReadRenewalRetry(owner, entry, packageInfo, runRetry = { admitted ->
            owner.beginExplicitNativeRead()
            owner.flow.retryFailedVisibleCovers()
            val expectedPackage = packageInfo
            if (expectedPackage != null && detail.favoriteReadRecoveryMatches(expectedPackage, entry.id)) {
                detail.clearReadVerification()
                detail.refreshFavoriteMembership(expectedPackage, entry.id, renewedRead = admitted, renewedEntryToken = detailEntryToken)
            } else admitted()
        }) {
            if (!detail.favoriteReadRecoveryMatches(packageInfo, entry.id)) {
                owner.beginExplicitNativeRead()
                packageInfo?.let { detail.restore(it) } ?: detail.sourceUnavailable()
            }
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
        var handledCredentialGeneration by remember(entry) { mutableStateOf(owner.credentialGeneration) }
        LaunchedEffect(detail, requestedPackage.first, packageInfo?.packageSha256, verifiedDetailSequence, verifiedDirectorySequence,
            favoriteReadPending, renewalPending, owner.credentialGeneration) {
            if (!requestedPackage.first) return@LaunchedEffect
            if (!favoriteReadPending) detail.clearFavoriteReadRecovery()
            if (renewalPending) return@LaunchedEffect
            val credentialsAdvanced = owner.credentialGeneration != handledCredentialGeneration
            if (credentialsAdvanced) handledCredentialGeneration = owner.credentialGeneration
            if (packageInfo != null && entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256) {
                detail.requireExplicitRead()
                return@LaunchedEffect
            }
            if (packageInfo == null) { detail.sourceUnavailable(); return@LaunchedEffect }
            // A favorites verification return must not replay public metadata and retire the recovered custody again.
            if (favoriteReadPending) return@LaunchedEffect
            if (verifiedDetailSequence > 0L) {
                owner.flow.retryFailedVisibleCovers()
                detail.acceptVerifiedDetailResult(packageInfo, detailEntryToken)
                entry.savedStateHandle[VerifiedDetailResultSequenceKey] = 0L
            }
            if (verifiedDirectorySequence > 0L) {
                owner.flow.retryFailedVisibleCovers()
                detail.acceptVerifiedDirectoryResult()
                entry.savedStateHandle[VerifiedDirectoryResultSequenceKey] = 0L
            }
            if (verifiedDetailSequence == 0L && verifiedDirectorySequence == 0L) {
                val favoriteBookKey = entry.savedStateHandle.remove<String>(DetailFavoriteBookOpenKey)
                val favoriteOpen = favoriteBookKey != null && owner.consumeFavoriteOpen(entry, favoriteBookKey)
                val offlineOnly = (favoriteBookKey != null && !favoriteOpen) || detail.offlineReading
                if (credentialsAdvanced && !favoriteOpen && !offlineOnly && detail.hasAuthFailure()) {
                    detail.retryAfterVerification(packageInfo, detailEntryToken)
                } else {
                    detail.loadOnEntry(packageInfo, detailEntryToken,
                        offlineOnly = offlineOnly,
                        favoriteOpen = favoriteOpen)
                }
            }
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
        // Only live favorite presence is an input here. Legacy membership is published to
        // the destination's top bar; reading it back as an effect key restarts its own lookup.
        val remoteMembership = if (modernFavorites && packageInfo != null && summary != null) {
            detail.favoritePresence(packageInfo, summary.identity)
        } else null
        val displayedAuthority = modern.authorityGeneration
        var modernActionLease by remember(summary?.identity, packageInfo, activeCredential, modern.authorityGeneration, visit) {
            mutableStateOf<org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease?>(null)
        }
        var resyncResult by remember(summary?.identity) { mutableStateOf<Boolean?>(null) }
        val unresolvedUpdate = summary?.identity?.let(libraryFlow.state.updates::get)
        val updatedChapterIds = remember(unresolvedUpdate) { unresolvedUpdate?.newChapterIds?.toSet().orEmpty() }
        val websiteGroupingEnabled = !modernFavorites && summary?.identity?.sourceId?.let(libraryFlow::isWebsiteGroupingEnabled) == true
        val detailSiteName = packageInfo?.manifest?.displayName?.takeIf(String::isNotBlank)
            ?: summary?.identity?.sourceId.orEmpty()
        DisposableEffect(summary?.identity, summary?.coverUrl, summary?.canonicalUrl, summary?.coverPurpose) {
            summary?.let { owner.flow.setCoverVisible(it, true) }
            onDispose { summary?.let { owner.flow.setCoverVisible(it, false) } }
        }
        val coverState = summary?.let(owner.flow::coverState)
            ?: CoverUiState.Fallback(FallbackSpec("书籍详情", "source"))
        var opening by remember(entry, summary?.identity) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        var openingTitle by remember(entry, summary?.identity) { mutableStateOf<String?>(null) }
        var targetMissing by remember(entry, summary?.identity) { mutableStateOf(false) }
        var readerEntryFailed by remember(summary?.identity) { mutableStateOf(false) }
        if (readerEntryFailed) TsuyomiDialog(
            title = stringResource(R.string.title_reader),
            text = stringResource(if (targetMissing) org.tsuyomi.feature.reader.R.string.reader_failure_content_missing
                else R.string.forum_entry_unavailable),
            onDismissRequest = { readerEntryFailed = false },
            confirmLabel = stringResource(
                if (packageInfo != null) R.string.detail_reload else R.string.publication_close,
            ),
            onConfirm = {
                readerEntryFailed = false
                val reloadPackage = packageInfo
                if (reloadPackage != null) {
                    owner.flow.retryFailedVisibleCovers()
                    scope.launch { detail.restore(reloadPackage) }
                }
            },
            dismissLabel = if (packageInfo != null) stringResource(R.string.publication_close) else null,
        )
        val forumReadingAvailable = packageInfo?.sourcePolicy?.forum != null && summary != null &&
            summary.identity.sourceId == packageInfo.manifest.sourceId.value && detail.state is SourceBookState.Content
        fun openChapter(target: ReaderNavigationTarget?, resume: Boolean = false) {
            if (navController.currentBackStackEntry !== entry) return
            opening?.cancel()
            val book = summary ?: run { readerEntryFailed = true; return }
            val session = owner.flow.operationPackage?.let(owner.flow::controlledBrowserOwner)
            targetMissing = false
            readerEntryFailed = false
            openingTitle = target?.title ?: book.title
            // A restored row can be visible before the install check completes. Capture the exact
            // user target now and join that check, without waiting for metadata, Room or a snapshot.
            val request = scope.launch(Dispatchers.Main.immediate, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    val admitted = if (requestedPackage.first) packageInfo
                        else snapshotFlow { requestedPackageState.value }.first { it.first }.second
                    currentCoroutineContext().ensureActive()
                    // This job is cancelled by the next tap. Same-book internal hydration is not
                    // another user intent; authorize the resulting exact entry rather than its old generation.
                    if (navController.currentBackStackEntry !== entry) return@launch
                    if (owner.credentialGeneration != activeCredential || admitted == null ||
                        session?.invoke() == false || !detail.hasCurrentSession ||
                        !owner.installer.isCurrentInstallation(admitted) || !owner.flow.controlledBrowserOwner(admitted)() ||
                        detail.selectedBook?.identity != book.identity) {
                        readerEntryFailed = true
                        return@launch
                    }
                    val chapter = target?.let { detail.chapterForReading(admitted, book.identity, it.contentId) }
                    if (target != null && chapter == null) {
                        targetMissing = true
                        readerEntryFailed = true
                        return@launch
                    }
                    if (admitted.sourcePolicy?.forum != null) {
                        openForumReader(navController, owner.flow, admitted, book, chapter?.chapterId.takeUnless { resume })
                    } else if (chapter != null) {
                        owner.flow.beginReaderSelection(chapter)
                        val offline = detail.offlineReading || owner.installer.sourcePolicies[book.identity.sourceId]?.sourceEnabled == false
                        if (!owner.openReader(admitted, book, chapter, offlineOnly = offline)) readerEntryFailed = true
                    } else readerEntryFailed = true
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (navController.currentBackStackEntry === entry) readerEntryFailed = true
                } catch (_: org.tsuyomi.shared.sourcecontract.SourceException) {
                    if (navController.currentBackStackEntry === entry) readerEntryFailed = true
                } catch (_: IllegalArgumentException) {
                    if (navController.currentBackStackEntry === entry) readerEntryFailed = true
                } finally {
                    if (opening === currentCoroutineContext()[kotlinx.coroutines.Job]) {
                        opening = null
                        openingTitle = null
                    }
                }
            }
            opening = request
            request.start()
        }
        fun openDetailSearch(submit: suspend SourceSearchRouteOwner.() -> Unit) {
            if (detail.cacheState.working) return
            navController.navigate(Routes.Search)
            val searchEntry = requireNotNull(navController.currentBackStackEntry)
            searchEntry.lifecycleScope.launch(Dispatchers.Main.immediate) {
                submit(sourceSearchRouteOwner(searchEntry, owner))
            }
        }
        fun openAuthorSearch(reference: SourceAuthorReference) = openDetailSearch { submitAuthor(reference) }
        var menuOrigin by remember(summary?.identity, packageInfo, activeCredential, modern.authorityGeneration, visit) {
            mutableStateOf<DestinationMenuOrigin?>(null)
        }
        val destinationMenuExpanded = menuOrigin != null
        val modernAddUnavailable = if (destinationMenuExpanded && modernFavorites && packageInfo != null)
            modern.favoriteWriteUnavailableReason(packageInfo, true) else null
        var destinationTargets by remember(summary?.identity, packageInfo, activeCredential, sourceRevision, favoriteSourcePolicy?.favoritesPullRevision, visit) {
            mutableStateOf<List<org.tsuyomi.shared.sourcecontract.RemoteTarget>>(emptyList())
        }
        var loadingDestinationTargets by remember(summary?.identity, packageInfo, activeCredential, visit) { mutableStateOf(false) }
        var legacyLoginRequired by remember(summary?.identity, packageInfo, activeCredential) { mutableStateOf(false) }
        var selectedDestinationCollections by remember(summary?.identity) { mutableStateOf<Set<String>?>(null) }
        var remoteRemoveConfirmationVisible by remember(summary?.identity, packageInfo, activeCredential, modern.authorityGeneration, visit) { mutableStateOf(false) }
        var remoteMoveTargetSelectionVisible by remember(summary?.identity, packageInfo, activeCredential, visit) { mutableStateOf(false) }
        var selectedWebsiteTargetId by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) { mutableStateOf<String?>(null) }
        var destinationFeedback by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) {
            mutableStateOf<DestinationFeedback?>(null)
        }
        fun showDestinationFailure(code: String) {
            val reason = DetailMutationReason.fromSafeCode(code) ?: DetailMutationReason.FAILED
            destinationFeedback = DestinationFeedback.Resource(detailMutationReasonResource(reason))
        }
        fun showDestinationMessage(text: String) {
            destinationFeedback = DestinationFeedback.Text(text)
        }
        var partialMoveTargetName by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) { mutableStateOf<String?>(null) }
        LaunchedEffect(summary?.identity, packageInfo?.packageSha256, packageInfo?.effectiveGrantFingerprint, owner.credentialGeneration, modern.authorityGeneration, modern.favoritesObservedAt, remoteMembership) {
            val identity = summary?.identity
            entry.savedStateHandle.set<Boolean?>(RemoteBookMembershipKey, null)
            if (identity == null) return@LaunchedEffect
            kotlinx.coroutines.yield()
            val requestedPackage = packageInfo?.takeIf { it.manifest.sourceId.value == identity.sourceId }
            if (owner.requiresExplicitNativeRead(requestedPackage)) return@LaunchedEffect
            val membership = if (requestedPackage?.sourcePolicy != null) {
                detail.favoritePresence(requestedPackage, identity)
            } else requestedPackage?.let { expected ->
                val known = owner.flow.remoteLibrary.knownFavoriteMembership(expected, identity)
                if (detail.selectedBook?.identity != identity) return@LaunchedEffect
                legacyMembership = known
                known
            }
            entry.savedStateHandle[RemoteBookMembershipKey] = membership
            val record = owner.flow.remoteReconciliation(identity) ?: return@LaunchedEffect
            val pendingTarget = record.targetName ?: record.targetId
            val continuationPending = pendingTarget != null && when (record.operation.uppercase()) {
                "MOVE" -> record.state in setOf(
                    RemoteReconciliationState.CANCELLED,
                    RemoteReconciliationState.UNRESOLVED,
                )
                else -> false
            }
            if (continuationPending) {
                partialMoveTargetName = pendingTarget
                showDestinationMessage(if (record.state == RemoteReconciliationState.UNRESOLVED) {
                    "移动结果待确认，可安全重试目标移动"
                } else {
                    "已加入默认书架，目标移动尚未完成"
                })
            }
        }
        LaunchedEffect(remoteRemoveRequest) {
            if (remoteRemoveRequest <= 0L) return@LaunchedEffect
            modernActionLease = if (modernFavorites && summary != null) owner.flow.takeFavoriteAction(summary.identity, false) else null
            remoteRemoveConfirmationVisible = !modernFavorites || modernActionLease != null
            entry.savedStateHandle[RemoteRemoveRequestKey] = 0L
        }
        val localDestinationFailure = stringResource(R.string.library_read_failure_safe)
        fun websiteOwner(book: org.tsuyomi.shared.sourcecontract.SourceBookSummary): () -> Boolean {
            val selection = owner.flow.favoriteSelectionOwner(book)
            val source = packageInfo?.let(owner.flow::controlledBrowserOwner)
            val authority = modern.authorityGeneration
            return {
                foreground() && navController.currentBackStackEntry === entry && selection() && source?.invoke() == true &&
                    (!modernFavorites || modern.authorityGeneration == authority) &&
                    owner.installer.sourcePolicies[book.identity.sourceId]?.let { it.sourceEnabled && it.sourceEnabledRevision == sourceRevision } == true
            }
        }
        suspend fun loadRemoteDestinationTargets(expectedSourceId: String, drop: (() -> Boolean)? = null): Boolean {
            val expectedPackage = packageInfo
                ?.takeIf { it.manifest.sourceId.value == expectedSourceId }
            if (expectedPackage == null) {
                showDestinationFailure("source-changed")
                return false
            }
            val current = drop ?: summary?.let { websiteOwner(it) } ?: return false
            if (!current() || mirrorDisabledReason(owner, expectedSourceId) != null) {
                showDestinationFailure("source-changed")
                return false
            }
            if (!owner.flow.isDeviceOnline()) {
                showDestinationFailure("network:OFFLINE")
                return false
            }
            val result = owner.flow.remoteLibrary.listRemoteTargets(routeCurrent = current)
            if (!current()) return false
            if (mirrorDisabledReason(owner, expectedSourceId) != null ||
                favoriteSourcePolicy?.favoritesPullRevision != owner.installer.sourcePolicies[expectedSourceId]?.favoritesPullRevision) {
                showDestinationFailure("source-changed")
                return false
            }
            when (result) {
                is RemoteTargetReadResult.Success -> {
                    if (result.sourceId != expectedSourceId) {
                        showDestinationFailure("source-identity-mismatch")
                        return false
                    }
                    destinationTargets = result.targets
                    legacyLoginRequired = false
                    return true
                }
                RemoteTargetReadResult.Unsupported -> {
                    destinationTargets = emptyList()
                    return true
                }
                RemoteTargetReadResult.LoginRequired, RemoteTargetReadResult.VerificationRequired -> {
                    legacyLoginRequired = true
                    showDestinationFailure(if (result == RemoteTargetReadResult.LoginRequired) "login-required" else "verification-required")
                }
                RemoteTargetReadResult.Cancelled -> showDestinationMessage("操作已取消")
                is RemoteTargetReadResult.Failure -> showDestinationFailure(result.safeCode)
            }
            return false
        }
        LaunchedEffect(remoteMoveRequest) {
            if (remoteMoveRequest <= 0L) return@LaunchedEffect
            val sourceId = summary?.identity?.sourceId
            if (sourceId == null) {
                showDestinationFailure("source-not-open")
            } else if (loadRemoteDestinationTargets(sourceId)) {
                if (destinationTargets.isEmpty()) {
                    showDestinationMessage("网站目标不可用")
                } else {
                    remoteMoveTargetSelectionVisible = true
                }
            }
            entry.savedStateHandle[RemoteMoveRequestKey] = 0L
        }
        // Local checks never wait for (or initiate) any website request.
        LaunchedEffect(destinationMenuExpanded, summary?.identity, libraryFlow.collections) {
            val identity = summary?.identity ?: return@LaunchedEffect
            if (destinationMenuExpanded) {
                selectedDestinationCollections = null
                try {
                    selectedDestinationCollections = libraryFlow.manualCollectionIds(identity)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    destinationFeedback = DestinationFeedback.Resource(R.string.library_read_failure_safe)
                }
            }
        }
        LaunchedEffect(destinationMenuExpanded, packageInfo, summary?.identity, legacyMembership, websiteGroupingEnabled) {
            if (!destinationMenuExpanded || !websiteGroupingEnabled || packageInfo == null || summary == null) return@LaunchedEffect
            selectedWebsiteTargetId = if (legacyMembership == true) owner.flow.remoteMirrorSnapshot(packageInfo)
                ?.books?.firstOrNull { it.book.identity == summary.identity }?.targetId else null
        }
        suspend fun updateLocalCollection(id: String, title: String? = null): Boolean {
            val content = (detail.state as? SourceBookState.Content)?.value ?: return false
            val book = content.summary
            if (book.identity != summary?.identity || navController.currentBackStackEntry !== entry) return false
            val selection = owner.flow.favoriteSelectionOwner(book)
            val remove = title == null && selectedDestinationCollections?.contains(id) == true
            val applied = libraryFlow.updateDetailCollection(content, localDestinationFailure, id, title, remove) {
                if (!selection() || !foreground()) throw CancellationException("Detail retired")
            }
            if (selection() && foreground()) {
                if (applied) {
                    owner.flow.remoteLibrary.refreshSelection(book)
                    destinationFeedback = DestinationFeedback.Resource(org.tsuyomi.feature.book.R.string.book_collection_updated)
                } else destinationFeedback = DestinationFeedback.Resource(R.string.library_read_failure_safe)
            }
            return applied
        }
        val createCollection = BookDestinationMenu.rememberCreateAction(summary?.identity?.storageKey.orEmpty(), summary?.title.orEmpty()) { title, id ->
            updateLocalCollection(id, title)
        }
        fun selectedWebsiteTarget(targetId: String?): RemoteTarget? =
            if (targetId == null) null else destinationTargets.firstOrNull { it.targetId == targetId }
        val detailResources = LocalResources.current
        var pendingWebsiteAdd by remember(summary?.identity, packageInfo, activeCredential, sourceRevision, visit) {
            mutableStateOf<PendingWebsiteAdd?>(null)
        }
        suspend fun applyWebsiteDestination(
            book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            targetId: String?,
            pinLocally: Boolean,
            current: () -> Boolean = websiteOwner(book),
        ) {
            if (!current()) return
            partialMoveTargetName = null
            val target = selectedWebsiteTarget(targetId)
            if (websiteGroupingEnabled != (targetId != null) || (targetId != null && target == null)) {
                showDestinationMessage("网站目标不可用")
                return
            }
            val result = owner.flow.remoteLibrary.addBookToWebsiteTarget(
                book,
                target,
                pinLocally = pinLocally,
                routeCurrent = current,
            )
            if (!current()) return
            when (result) {
                RemoteTargetedAddResult.PinnedPendingRemoteVerify -> {
                    showDestinationMessage(detailResources.getString(R.string.website_add_pinned_pending_verify))
                }
                RemoteTargetedAddResult.Unresolved -> showDestinationMessage("网站结果待确认")
                RemoteTargetedAddResult.Cancelled -> showDestinationMessage("操作已取消")
                is RemoteTargetedAddResult.Failure -> {
                    legacyLoginRequired = result.safeCode in favoriteLoginReasons || result.safeCode == "remote-add-not-authorized"
                    if (detail.recordLocalPinFailure(book, result.safeCode, current)) destinationFeedback = null
                    else showDestinationFailure(result.safeCode)
                }
            }
            owner.notifyLibraryChanged()
        }
        fun requestLegacyWebsiteAdd(
            book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            targetId: String?,
        ) {
            if (detail.localPinFailure != null) return
            val current = websiteOwner(book)
            if (!current()) return
            if (detail.localState.inLibrary) {
                scope.launch(Dispatchers.Main.immediate) { if (current()) applyWebsiteDestination(book, targetId, pinLocally = false) }
            } else {
                val target = selectedWebsiteTarget(targetId)
                pendingWebsiteAdd = PendingWebsiteAdd.Legacy(
                    book = book,
                    current = current,
                    targetId = targetId,
                    targetName = target?.displayName?.takeIf { websiteGroupingEnabled },
                )
            }
        }
        suspend fun applyFlatFavorite(
            book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            lease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease,
            pinLocally: Boolean,
        ) {
            val current = websiteOwner(book)
            if (!current()) return
            detail.addBookToWebsite(book, lease, pinLocalBook = pinLocally, foreground = ::foreground)
            if (current() && detail.localPinFailure == SourceDetailRouteOwner.LocalPinFailure.CONFIRMED) {
                destinationFeedback = null
                entry.savedStateHandle[RemoteBookMembershipKey] = true
                return
            }
            if (current() && modern.canPublishFavoriteResult(book.identity) &&
                detail.mutation?.operation == org.tsuyomi.feature.book.DetailMutationOperation.ADD_TO_REMOTE &&
                detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.SUCCESS) {
                entry.savedStateHandle[RemoteBookMembershipKey] = true
                if (pinLocally) {
                    owner.notifyLibraryChanged()
                    showDestinationMessage(detailResources.getString(R.string.website_add_confirmed_and_pinned))
                }
            }
        }
        fun requestFlatFavorite(capturedLease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease? = null) {
            if (detail.localPinFailure != null) return
            val book = summary ?: return
            val expectedPackage = packageInfo ?: return
            val options = favoriteSourcePolicy ?: return
            if (!foreground() || navController.currentBackStackEntry !== entry || pendingWebsiteAdd?.current?.invoke() == true || modern.working ||
                detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.WORKING) return
            val selection = owner.flow.favoriteSelectionOwner(book)
            val source = owner.flow.controlledBrowserOwner(expectedPackage)
            fun current() = foreground() && selection() && source() && navController.currentBackStackEntry === entry
            if (!current() || modern.authorityGeneration != displayedAuthority) return
            if (!owner.flow.isDeviceOnline()) {
                detail.favoriteActionUnavailable(book, true, "network:OFFLINE")
                return
            }
            owner.beginExplicitNativeRead()
            // Never replace a previously captured lease with authority acquired after an account switch.
            val preflight = capturedLease == null && modernAddUnavailable == "account-unconfirmed"
            val prepare = if (preflight) detail.prepareFavoriteAdd(expectedPackage, book, options, ::current) else null
            val direct = capturedLease ?: if (preflight) null else modern.captureFavoriteAction(expectedPackage, book, true, options)
            scope.launch(Dispatchers.Main.immediate) {
                val lease = direct ?: prepare?.invoke()
                if (!current()) return@launch
                if (lease == null) {
                    val reason = modern.favoriteWriteUnavailableReason(expectedPackage, true)
                    detail.favoriteActionUnavailable(book, true, reason?.takeUnless { it == "account-unconfirmed" }
                        ?: modern.failure ?: "favorite-owner-retired")
                    return@launch
                }
                val ownsLease = websiteOwner(book)
                if (!ownsLease()) return@launch
                if (detail.localState.inLibrary) applyFlatFavorite(book, lease, pinLocally = false)
                else pendingWebsiteAdd = PendingWebsiteAdd.Modern(book, lease, ownsLease)
            }
        }
        fun loadWebsiteChoices(book: SourceBookSummary, chooseDefault: Boolean, drop: (() -> Boolean)? = null) {
            if (loadingDestinationTargets) return
            val current = websiteOwner(book)
            loadingDestinationTargets = true
            scope.launch(Dispatchers.Main.immediate) {
                try {
                    if (!loadRemoteDestinationTargets(book.identity.sourceId, drop) || !current()) return@launch
                    val target = proposedWebsiteTarget(destinationTargets)
                    when {
                        drop != null && chooseDefault -> applyWebsiteDestination(book, null, pinLocally = false, current = drop)
                        chooseDefault -> requestLegacyWebsiteAdd(book, null)
                        destinationTargets.isEmpty() -> showDestinationMessage("网站目标不可用")
                        drop != null -> menuOrigin = DestinationMenuOrigin.Drop(target, drop)
                        else -> menuOrigin = DestinationMenuOrigin.Disclosure
                    }
                } finally {
                    loadingDestinationTargets = false
                }
            }
        }
        if (remoteDestinationRequest > 0L && requestedPackage.first) {
            val destinationLifecycle by entry.lifecycle.currentStateFlow.collectAsState()
            LaunchedEffect(remoteDestinationRequest, packageInfo?.packageSha256, destinationLifecycle) {
                if (destinationLifecycle != Lifecycle.State.RESUMED) return@LaunchedEffect
                if (modernFavorites) {
                    entry.savedStateHandle[RemoteDestinationRequestKey] = 0L
                    val capturedLease = summary?.let { owner.flow.takeFavoriteAction(it.identity, true) }
                    if (capturedLease != null) requestFlatFavorite(capturedLease)
                    else summary?.let { detail.favoriteActionUnavailable(it, true,
                        packageInfo?.let { info -> modern.favoriteWriteUnavailableReason(info, true) } ?: "favorite-owner-retired") }
                    return@LaunchedEffect
                }
                entry.savedStateHandle[RemoteDestinationRequestKey] = 0L
                val drop = owner.takeLegacyDrop() ?: return@LaunchedEffect
                if (summary != null && packageInfo != null && drop()) {
                    loadWebsiteChoices(summary, chooseDefault = !websiteGroupingEnabled) { foreground() && drop() }
                }
            }
        }
        BackHandler(enabled = detail.cacheState.selecting) {
            scope.launch(Dispatchers.Main.immediate) {
                detail.handleCacheAction(
                    if (detail.cacheState.working) org.tsuyomi.feature.book.DetailCacheAction.Cancel
                    else org.tsuyomi.feature.book.DetailCacheAction.Close,
                )
            }
        }
        val destinationCollections = remember(libraryFlow.collections, selectedDestinationCollections) {
            val selected = selectedDestinationCollections ?: return@remember emptyList<DetailCollectionDestination>()
            libraryFlow.collections
                .filter { it.kind == org.tsuyomi.shared.librarydomain.CollectionKind.MANUAL }
                .map { DetailCollectionDestination(it.collectionId, it.title, it.collectionId in selected) }
        }
        Column(Modifier.fillMaxSize()) {
            val disabledReason = mirrorDisabledReason(owner, packageInfo?.manifest?.sourceId?.value)
            val metadataReady = (detail.state as? SourceBookState.Content)?.value?.directoryAvailable == false ||
                detail.directoryState != SourceBookState.Loading
            val canRefresh = metadataReady && !detail.cacheState.working && !modern.working && !legacyFavoriteWorking &&
                detail.mutation?.phase != org.tsuyomi.feature.book.DetailMutationPhase.WORKING
            val refreshAction = packageInfo?.takeIf { it.hasWebsiteFavorites && detail.state is SourceBookState.Content && disabledReason == null }
                ?.let { org.tsuyomi.core.ui.components.TsuyomiOverflowAction(
                    label = stringResource(R.string.detail_website_favorites_refresh),
                    onClick = { scope.launch(Dispatchers.Main.immediate) { refreshDetailFavorites() } }, enabled = canRefresh,
                ) }
            detailChrome(detail, packageInfo, entry, if (modernFavorites) remoteMembership else legacyMembership, refreshAction)
            val readFailure = modern.failure?.takeIf { modern.ownsReadFailure("favorites", entry.id) }
            val website: List<BookDestinationMenu.WebsiteAction> = when {
                !destinationMenuExpanded || packageInfo == null || summary == null || !packageInfo.hasWebsiteFavorites ||
                    favoriteSourcePolicy?.sourceEnabled != true || modern.working || legacyFavoriteWorking || loadingDestinationTargets ||
                    detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.WORKING -> emptyList()
                legacyLoginRequired || legacyFavoriteFeedback == RemoteLibrarySnapshotRefreshResult.LoginRequired ||
                    legacyFavoriteFeedback == RemoteLibrarySnapshotRefreshResult.VerificationRequired ||
                    modernAddUnavailable in favoriteLoginReasons || readFailure in favoriteLoginReasons ||
                    detail.mutation?.safeCode in favoriteLoginReasons -> listOf(
                    BookDestinationMenu.WebsiteAction("verify", stringResource(org.tsuyomi.feature.book.R.string.book_verify_favorites)) {
                        if (foreground() && navController.currentBackStackEntry === entry) {
                            if (modernFavorites) owner.navigateToModernReadVerification("favorites", packageInfo)
                            else owner.navigateToVerificationFor(packageInfo)
                        }
                    },
                )
                modernFavorites && modernAddUnavailable != null && modernAddUnavailable != "account-unconfirmed" -> emptyList()
                !modernFavorites && owner.remoteDestinationUnavailableReason(packageInfo) != null -> emptyList()
                modernFavorites -> listOf(BookDestinationMenu.WebsiteAction("flat",
                    stringResource(org.tsuyomi.feature.book.R.string.book_website_destination, packageInfo.manifest.displayName.trim()),
                    remoteMembership) { requestFlatFavorite() })
                disabledReason != null -> emptyList()
                !websiteGroupingEnabled -> listOf(BookDestinationMenu.WebsiteAction("flat",
                    stringResource(org.tsuyomi.feature.book.R.string.book_website_destination, packageInfo.manifest.displayName.trim()),
                    legacyMembership) { loadWebsiteChoices(summary, chooseDefault = true) })
                destinationTargets.isEmpty() -> listOf(BookDestinationMenu.WebsiteAction("load",
                    stringResource(org.tsuyomi.feature.book.R.string.book_load_website_targets)) {
                    loadWebsiteChoices(summary, chooseDefault = false)
                })
                else -> {
                    val drop = menuOrigin as? DestinationMenuOrigin.Drop
                    fun action(target: RemoteTarget): BookDestinationMenu.WebsiteAction {
                        val label = if (target === drop?.proposed) "${target.displayName}（预选）" else target.displayName
                        return BookDestinationMenu.WebsiteAction("target:${target.targetId}", label,
                            selectedWebsiteTargetId?.let { it == target.targetId }) {
                            if (drop == null) requestLegacyWebsiteAdd(summary, target.targetId)
                            else scope.launch(Dispatchers.Main.immediate) {
                                applyWebsiteDestination(summary, target.targetId, pinLocally = false, current = drop.current)
                            }
                        }
                    }
                    buildList(destinationTargets.size) {
                        drop?.proposed?.let { add(action(it)) }
                        for (target in destinationTargets) if (target !== drop?.proposed) add(action(target))
                    }
                }
            }
            val menu = BookDestinationMenu(
                readLater = detail.localState.readLater.takeIf { summary != null && summary.identity == detail.selectedBook?.identity },
                collections = destinationCollections,
                onToggleReadLater = { enabled ->
                    summary?.let { book ->
                        scope.launch(Dispatchers.Main.immediate) {
                            if (foreground() && navController.currentBackStackEntry === entry) {
                                detail.setReadLater(book.identity, enabled)
                            }
                        }
                    }
                },
                onToggleCollection = { id -> scope.launch(Dispatchers.Main.immediate) { updateLocalCollection(id) } },
                onCreateCollection = createCollection,
                website = website,
                refresh = refreshAction?.takeIf { it.enabled && !loadingDestinationTargets }?.let {
                    BookDestinationMenu.WebsiteAction("refresh", it.label, onClick = it.onClick)
                },
            )
            val preview = owner.cookieReadPreviewDisplay(entry.id)
            val routeHeaderBanners: @Composable () -> Unit = {
            detail.localPinFailure?.let { problem ->
                val canRetry = !detail.localState.inLibrary &&
                    detail.mutation?.phase != org.tsuyomi.feature.book.DetailMutationPhase.WORKING
                org.tsuyomi.core.ui.components.InfoBanner(
                    title = problem.message,
                    primaryActionLabel = if (canRetry) "仅重试加入本地书架" else null,
                    onPrimaryAction = if (canRetry) ({
                        scope.launch(Dispatchers.Main.immediate) {
                            if (detail.localPinFailure == problem && navController.currentBackStackEntry === entry) {
                                detail.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name)
                            }
                        }
                    }) else null,
                    primaryActionStyle = TsuyomiButtonStyle.SECONDARY,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("detail-retry-local-pin"),
                )
            }
            legacyFavoriteFeedback?.let { feedback ->
                val failure = when (feedback) {
                    is RemoteLibrarySnapshotRefreshResult.Success -> null
                    RemoteLibrarySnapshotRefreshResult.LoginRequired -> "login-required"
                    RemoteLibrarySnapshotRefreshResult.VerificationRequired -> "verification-required"
                    RemoteLibrarySnapshotRefreshResult.Cancelled -> "cancelled"
                    is RemoteLibrarySnapshotRefreshResult.Failure -> feedback.safeCode
                }
                val needsLogin = disabledReason == null && failure in setOf("login-required", "verification-required")
                org.tsuyomi.core.ui.components.InfoBanner(
                    title = if (failure == null) stringResource(R.string.legacy_detail_favorites_refreshed)
                        else stringResource(R.string.remote_mirror_read_cause),
                    message = failure?.let { modernFailureMessage(it) },
                    primaryActionLabel = if (needsLogin) stringResource(R.string.title_verification) else null,
                    onPrimaryAction = if (needsLogin) owner::navigateToVerification else null,
                    primaryActionStyle = org.tsuyomi.core.ui.components.TsuyomiButtonStyle.SECONDARY,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            if (modernFavorites && detail.state is SourceBookState.Content && disabledReason == null &&
                (readFailure != null || favoriteReadPending || preview != null)) {
                val recoveryReady = canRefresh
                val verificationNeeded = readFailure in setOf("login-required", "session-expired", "verification-required")
                val metadataNeeded = modern.cookieMetadataRequiredPackage != null
                val listed = preview?.books?.any { it.identity == detail.selectedBook?.identity } == true
                val recoveryLabel = when {
                    !recoveryReady -> null
                    metadataNeeded -> stringResource(cookieRecoveryLabel(owner))
                    verificationNeeded && !modern.verificationNavigationBlocked -> stringResource(R.string.title_verification)
                    else -> null
                }
                org.tsuyomi.core.ui.components.InfoBanner(
                    title = stringResource(if (listed) R.string.cookie_read_preview_favorite_seen else R.string.detail_website_favorites_status),
                    message = when {
                        modern.working -> stringResource(R.string.modern_source_loading)
                        listed -> stringResource(R.string.cookie_read_preview_only)
                        preview != null -> stringResource(R.string.cookie_read_preview_favorite_not_seen)
                        readFailure != null -> modernFailureMessage(readFailure)
                        else -> null
                    },
                    primaryActionLabel = recoveryLabel,
                    onPrimaryAction = recoveryLabel?.let { { owner.navigateToModernReadVerification("favorites") } },
                    primaryActionStyle = org.tsuyomi.core.ui.components.TsuyomiButtonStyle.SECONDARY,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            }
        val directoryRefreshState: SourceBookState<SourceDirectory>? = detail.directoryRefreshFailure.takeUnless { detail.cacheState.working }
        fun openDetailVerification(detailFailed: Boolean) {
            if (detail.cacheState.working) return
            val target = if (detailFailed) Routes.VerifiedDetailPage else Routes.VerifiedDirectoryPage
            val capability = if (detailFailed) detail.detailReadVerification else detail.directoryReadVerification
            val failure = if (detailFailed) detail.state as? SourceBookState.Failure
                else detail.directoryRefreshFailure ?: detail.directoryState as? SourceBookState.Failure
            if (packageInfo?.sourcePolicy != null) {
                if (capability != null) owner.navigateToNativeReadVerification(packageInfo, capability,
                    { (if (detailFailed) detail.detailReadVerification else detail.directoryReadVerification) === capability },
                    detail::clearReadVerification, target)
                else if (failure?.code == SourceErrorCode.SESSION_REQUIRED) owner.navigateToVerification()
            } else navController.navigate(target)
        }
        // Stable pure transforms let toBookScreenState retain the mapped content by its actual
        // source state; opening a menu must not rebuild a multi-thousand-entry directory.
        val projectDetail: (SourceBookDetail) -> BookDetailContent = remember {
            { source -> BookDetailContent(source.summary.identity, source.summary.title, source.summary.author,
                source.description, source.tags, source.status, source.lastUpdatedDate,
                authorReference = source.summary.authorReference, directoryAvailable = source.directoryAvailable) }
        }
        val projectDirectory: (SourceDirectory) -> BookDirectory = remember {
            { source -> BookDirectory(source.bookIdentity, source.chapters.map {
                ReaderNavigationTarget(it.chapterId, it.title, sectionTitle = it.volumeTitle)
            }, unit = source.unit, complete = source.complete, unavailableChapterRanges = source.unavailableChapterRanges) }
        }
        val detailScreenState = detail.state.toBookScreenState(
            readVerificationAvailable = packageInfo?.sourcePolicy == null || detail.detailReadVerification != null,
            transform = projectDetail)
        val directoryScreenState = detail.directoryState.toBookScreenState(
            readVerificationAvailable = packageInfo?.sourcePolicy == null || detail.directoryReadVerification != null,
            transform = projectDirectory)
        val loadedDirectory = (directoryScreenState as? BookScreenState.Content)?.value
        val currentDirectory = loadedDirectory?.takeIf { it.identity == detail.selectedBook?.identity }
        val directoryRefreshScreenState = directoryRefreshState?.toBookScreenState(
            readVerificationAvailable = packageInfo?.sourcePolicy == null || detail.directoryReadVerification != null,
            transform = projectDirectory)
        Box(Modifier.weight(1f)) {
        BookDetailScreen(
            modifier = Modifier.fillMaxSize(),
            headerBanners = routeHeaderBanners,
            selectedSummary = detail.selectedBook,
            directoryRefreshFailure = directoryRefreshScreenState as? BookScreenState.Failure,
            state = detailScreenState,
            directoryState = if (loadedDirectory != null && currentDirectory == null) BookScreenState.Loading else directoryScreenState,
            localState = detail.localState.copy(updatedChapterIds = updatedChapterIds),
            mutation = detail.mutation,
            coverState = coverState,
            unreadOnly = unreadOnly,
            descending = descending,
            focusChapterId = updateFocusChapterId,
            onFocusHandled = { entry.savedStateHandle[UpdateFocusChapterIdKey] = null },
            selectedChapterId = detail.selectedChapter?.chapterId,
            cacheState = detail.cacheState,
            onVisibleChapters = detail::prioritizeVisibleChapters,
            onCacheAction = { action ->
                if (navController.currentBackStackEntry === entry) {
                    scope.launch(Dispatchers.Main.immediate) { detail.handleCacheAction(action) }
                }
            },
            onSetRating = { rating -> scope.launch { detail.setRating(rating) } },
            onSearchAuthor = { _ -> openAuthorSearch(requireNotNull(summary?.authorReference)) },
            onSearchSourceAuthor = ::openAuthorSearch,
            onSearchSourceTag = if (detail.tagSearchAvailable) { identity, tag ->
                openDetailSearch { submitTag(identity, tag) }
            } else null,
            tagEditorOpen = tagEditorOpen,
            tagDraft = tagDraft,
            onOpenTagEditor = detail::openTagEditor,
            onTagDraftChange = detail::updateTagDraft,
            onDismissTagEditor = detail::dismissTagEditor,
            onConfirmTag = { scope.launch { detail.confirmTagEditor() } },
            onToggleUnreadOnly = detail::toggleUnreadOnly,
            onToggleOrder = detail::toggleOrder,
            // Pass a lambda instead of ::openChapter; Kotlin's capturing local FunctionReferenceImpl
            // omits closure fields (packageInfo/requestedPackage) from equals(), pinning stale rows.
            onSelectChapter = { openChapter(it) },
            onContinueReading = { target -> openChapter(target, resume = true) },
            onReadSource = if (forumReadingAvailable) ({ openChapter(null, resume = true) }) else null,
            onAddToLibrary = {
                scope.launch { detail.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name) }
            },
            onOpenDestinations = { menuOrigin = DestinationMenuOrigin.Disclosure },
            destinationMenuExpanded = destinationMenuExpanded,
            onDestinationMenuExpandedChange = { menuOrigin = if (it) DestinationMenuOrigin.Disclosure else null },
            destinationMenuItemCount = bookDestinationMenuItemCount(menu),
            destinationMenuItemKey = { bookDestinationMenuItemKey(it, menu) },
            destinationMenuItemContent = { index, dismiss -> menu.Item(index, dismiss) },
            destinationMessage = when (val feedback = destinationFeedback) {
                is DestinationFeedback.Text -> feedback.value
                is DestinationFeedback.Resource -> stringResource(feedback.id)
                null -> null
            },
            partialMoveTargetName = partialMoveTargetName.takeIf { websiteGroupingEnabled },
            onKeepDefaultLibrary = {
                destinationFeedback = null
                partialMoveTargetName = null
            },
            onRetryMoveOnly = {
                summary?.let { book ->
                    scope.launch {
                        when (owner.flow.retryRemoteMutation(book, expectedOperation = RemoteOperation.MOVE, options = null)) {
                            RemoteMutationUiResult.Confirmed -> {
                                showDestinationMessage("已完成移动")
                                partialMoveTargetName = null
                            }
                            RemoteMutationUiResult.CurrentStateObserved -> {
                                showDestinationMessage("已刷新当前状态；可重新选择目标分类")
                                partialMoveTargetName = null
                            }
                            RemoteMutationUiResult.Unresolved -> showDestinationMessage("移动结果仍待确认")
                            RemoteMutationUiResult.Cancelled -> showDestinationMessage("移动已取消；请先核对网站当前状态")
                            is RemoteMutationUiResult.Failure -> showDestinationMessage("移动重试失败")
                        }
                    }
                }
            },
            onRequestRemoveFromLibrary = onRequestRemoveFromLibrary,
            onRetry = { scope.launch {
                if (detail.cacheState.working) return@launch
                owner.flow.retryFailedVisibleCovers()
                packageInfo?.let { detail.restore(it) } ?: detail.sourceUnavailable()
            } },
            onRetryDirectory = { scope.launch {
                if (detail.cacheState.working) return@launch
                owner.flow.retryFailedVisibleCovers()
                detail.loadDirectory(manualRefresh = true)
            } },
            onOpenDirectoryVerification = { openDetailVerification(detailFailed = false) },
            onUseOfflineCache = { scope.launch { if (!detail.cacheState.working) detail.loadAll(offlineOnly = true) } },
            onOpenVerification = { openDetailVerification(detailFailed = detail.state is SourceBookState.Failure) },

            remoteResyncEnabled = disabledReason == null && canRefresh,
            resyncMessage = if (disabledReason != null) modernFailureMessage(disabledReason)
                else if (modernFavorites && resyncResult != null) modern.receipt ?: modern.failure?.let { modernFailureMessage(it) }
                ?: stringResource(R.string.modern_source_favorite_unresolved) else when (resyncResult) {
                true -> stringResource(org.tsuyomi.feature.book.R.string.book_reconciliation_resync_success)
                false -> stringResource(org.tsuyomi.feature.book.R.string.book_reconciliation_resync_failure)
                null -> null
            },
            onResyncRemoteLibrary = { scope.launch {
                val expectedPackage = packageInfo ?: return@launch
                if (mirrorDisabledReason(owner, expectedPackage.manifest.sourceId.value) != null) return@launch
                val current = owner.flow.controlledBrowserOwner(expectedPackage)
                val result = detail.resyncRemoteLibrary(expectedPackage, favoriteSourcePolicy)
                if (current() && navController.currentBackStackEntry === entry && detail.selectedBook?.identity == summary?.identity) {
                    if (result && !modernFavorites && summary != null) {
                        val known = owner.flow.remoteLibrary.knownFavoriteMembership(expectedPackage, summary.identity)
                        if (current() && navController.currentBackStackEntry === entry && detail.selectedBook?.identity == summary.identity) {
                            legacyMembership = known
                            entry.savedStateHandle[RemoteBookMembershipKey] = known
                        }
                    }
                    resyncResult = result
                }
            } },
            onRetryRemoteReconciliation = {
                val options = summary?.let { owner.installer.sourcePolicies[it.identity.sourceId] }
                resyncResult = null
                scope.launch {
                    detail.retryRemoteReconciliation(options)
                    owner.notifyLibraryChanged()
                }
            },
        )
        if (openingTitle != null) {
            TsuyomiInlineLoadingIndicator(
                text = stringResource(org.tsuyomi.feature.reader.R.string.reader_loading_chapter) + "：" + openingTitle,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = TsuyomiSpacing.Md)
                    .testTag("detail-chapter-loading-indicator"),
            )
        }
        }
        val noticeDirectory = currentDirectory?.takeIf {
            summary != null && it.identity == summary.identity && requestedSourceId == summary.identity.sourceId &&
                packageInfo?.manifest?.sourceId?.value == requestedSourceId &&
                (detailScreenState as? BookScreenState.Content)?.value?.directoryAvailable != false
        }
        if (noticeDirectory != null) DirectoryUnavailableNotice(entry, navController, noticeDirectory)
        }
        pendingWebsiteAdd?.takeIf { it.current() }?.let { pending ->
            val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
            var alsoPinLocal by remember(pending) { mutableStateOf(true) }
            val bodyText = when (pending) {
                is PendingWebsiteAdd.Legacy -> pending.targetName?.let { targetName ->
                    stringResource(R.string.website_add_confirm_target_message, pending.book.title, detailSiteName, targetName)
                } ?: stringResource(R.string.website_add_confirm_message, pending.book.title, detailSiteName)
                is PendingWebsiteAdd.Modern -> stringResource(R.string.website_add_confirm_message, pending.book.title, detailSiteName)
            }
            val pinCheckboxRow: @Composable () -> Unit = {
                val pinLabel = stringResource(R.string.website_add_also_pin_local)
                val pinHint = stringResource(R.string.website_add_also_pin_local_hint)
                TsuyomiCheckboxRow(
                    label = pinLabel,
                    checked = alsoPinLocal,
                    onCheckedChange = { alsoPinLocal = it },
                    modifier = Modifier.fillMaxWidth().testTag("detail-website-add-pin-local-checkbox"),
                    labelContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(pinLabel, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                pinHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                )
            }
            TsuyomiDialog(
                onDismissRequest = {
                    pendingWebsiteAdd = null
                },
                title = stringResource(R.string.website_add_confirm_title, detailSiteName),
                text = if (eInk) null else bodyText,
                body = {
                    if (eInk) {
                        TsuyomiMeasuredPager(
                            itemCount = 2,
                            itemKey = { "website-add:$it" },
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("detail-website-add-pager"),
                            fillViewport = false,
                            itemContent = { idx ->
                                if (idx == 0) TsuyomiMeasuredTextPager(bodyText, fillViewport = false, alwaysShowPageControls = false)
                                else pinCheckboxRow()
                            },
                        )
                    } else {
                        pinCheckboxRow()
                    }
                },
                confirmLabel = stringResource(R.string.website_add_confirm_action),
                dismissLabel = "取消",
                onConfirm = {
                    if (pendingWebsiteAdd !== pending || !pending.current()) return@TsuyomiDialog
                    val pinChoice = alsoPinLocal
                    pendingWebsiteAdd = null
                    when (pending) {
                        is PendingWebsiteAdd.Legacy -> scope.launch(Dispatchers.Main.immediate) {
                            if (pending.current()) applyWebsiteDestination(pending.book, pending.targetId, pinLocally = pinChoice)
                        }
                        is PendingWebsiteAdd.Modern -> scope.launch(Dispatchers.Main.immediate) {
                            if (pending.current()) applyFlatFavorite(pending.book, pending.lease, pinLocally = pinChoice)
                        }
                    }
                },
            )
        }
        if (remoteMoveTargetSelectionVisible && summary != null) {
            val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
            var pickedMoveTargetId by rememberSaveable(summary.identity.storageKey) {
                mutableStateOf(selectedWebsiteTargetId ?: destinationTargets.firstOrNull()?.targetId.orEmpty())
            }
            fun moveTo(target: org.tsuyomi.shared.sourcecontract.RemoteTarget) {
                val current = websiteOwner(summary)
                remoteMoveTargetSelectionVisible = false
                scope.launch(Dispatchers.Main.immediate) {
                    if (!current()) return@launch
                    detail.moveSelectedBookOnWebsite(target.targetId, target.displayName, current)
                    if (current()) owner.notifyLibraryChanged()
                }
            }
            TsuyomiDialog(
                onDismissRequest = { remoteMoveTargetSelectionVisible = false },
                title = "移至网站分组",
                body = {
                    if (eInk) {
                        TsuyomiMeasuredPager(
                            itemCount = destinationTargets.size,
                            itemKey = { "detail-move:${destinationTargets[it].targetId}" },
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("detail-move-target-pager"),
                            fillViewport = false,
                            state = rememberTsuyomiMeasuredPagerState(pickedMoveTargetId.takeIf(String::isNotEmpty)?.let { "detail-move:$it" }),
                            itemContent = { index ->
                                val target = destinationTargets[index]
                                TsuyomiMenuItem(
                                    label = target.displayName,
                                    onClick = { pickedMoveTargetId = target.targetId },
                                    selected = pickedMoveTargetId == target.targetId,
                                    modifier = Modifier.testTag("detail-move-target-${target.targetId}"),
                                )
                            },
                        )
                    } else {
                        Column {
                            destinationTargets.forEach { target ->
                                TsuyomiButton(
                                    text = target.displayName,
                                    style = TsuyomiButtonStyle.TEXT,
                                    modifier = Modifier.fillMaxWidth().testTag("detail-move-target-${target.targetId}"),
                                    onClick = { moveTo(target) },
                                )
                            }
                        }
                    }
                },
                confirmLabel = if (eInk) "确认移动" else null,
                onConfirm = if (eInk) ({
                    val picked = destinationTargets.firstOrNull { it.targetId == pickedMoveTargetId }
                    if (picked != null) moveTo(picked) else remoteMoveTargetSelectionVisible = false
                }) else null,
                confirmEnabled = eInk && pickedMoveTargetId.isNotEmpty(),
                dismissLabel = "取消",
            )
        }
        if (remoteRemoveConfirmationVisible && summary != null) {
            val unfavoriteLabel = stringResource(R.string.source_mirror_unfavorite_site, detailSiteName)
            TsuyomiDialog(
                onDismissRequest = { remoteRemoveConfirmationVisible = false; modernActionLease = null },
                title = unfavoriteLabel,
                text = stringResource(R.string.source_mirror_unfavorite_confirm_message, detailSiteName, summary.title),
                confirmLabel = unfavoriteLabel,
                dismissLabel = "取消",
                destructive = true,
                onConfirm = {
                        remoteRemoveConfirmationVisible = false
                        if (modernFavorites) {
                            val lease = modernActionLease ?: return@TsuyomiDialog
                            modernActionLease = null
                            val current = websiteOwner(summary)
                            scope.launch(Dispatchers.Main.immediate) {
                                if (!current()) return@launch
                                detail.removeSelectedBookFromWebsite(lease, foreground = ::foreground)
                                if (current() && modern.canPublishFavoriteResult(summary.identity) &&
                                    detail.mutation?.operation == org.tsuyomi.feature.book.DetailMutationOperation.REMOVE_FROM_REMOTE &&
                                    detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.SUCCESS)
                                    entry.savedStateHandle[RemoteBookMembershipKey] = false
                            }
                            return@TsuyomiDialog
                        }
                        val current = websiteOwner(summary)
                        scope.launch(Dispatchers.Main.immediate) {
                            if (!current()) return@launch
                            detail.removeSelectedBookFromWebsite(foreground = current)
                            if (!current()) return@launch
                            owner.notifyLibraryChanged()
                            if (detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.SUCCESS) {
                                legacyMembership = false
                                entry.savedStateHandle[RemoteBookMembershipKey] = false
                            }
                        }
                },
            )
        }
    }
}

private val favoriteLoginReasons = setOf(
    "login-required", "session-required", "session-expired", "verification-required", "source-reverification-required",
    "favorite-account-identity-missing", "cookie-metadata-required", "cookie-metadata-provider-unsupported",
)

private sealed interface PendingWebsiteAdd {
    val book: org.tsuyomi.shared.sourcecontract.SourceBookSummary
    val current: () -> Boolean

    data class Legacy(
        override val book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
        val targetId: String?,
        val targetName: String?,
        override val current: () -> Boolean,
    ) : PendingWebsiteAdd

    data class Modern(
        override val book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
        val lease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease,
        override val current: () -> Boolean,
    ) : PendingWebsiteAdd
}

@Composable
private fun DirectoryUnavailableNotice(entry: NavBackStackEntry, navController: NavHostController, directory: BookDirectory) {
    if (directory.unavailableChapterRanges.isEmpty()) return
    val routeLifecycle by entry.lifecycle.currentStateFlow.collectAsState()
    if (routeLifecycle != Lifecycle.State.RESUMED || navController.currentBackStackEntry !== entry) return

    key(directory.identity.storageKey, directory.unavailableChapterRanges) {
        val snackbar = rememberTsuyomiSnackbarState()
        val message = unavailableChaptersNotice(directory.unavailableChapterRanges)
        LaunchedEffect(entry, message) {
            val identity = directory.identity.storageKey
            val seenKey = "detail.unavailable-chapters-notice-book"
            if (entry.lifecycle.currentState != Lifecycle.State.RESUMED || navController.currentBackStackEntry !== entry ||
                entry.savedStateHandle.get<String>(seenKey) == identity) return@LaunchedEffect
            // Mark before display suspends so leaving for Reader cannot replay the same notice.
            entry.savedStateHandle[seenKey] = identity
            snackbar.showMessage(message)
        }
        TsuyomiSnackbarHost(snackbar)
    }
}


@Composable
internal fun ReaderStorageFeedback(flow: SourceFlowController, reader: Any, generation: Long, active: () -> Boolean) {
    DisposableEffect(flow, reader, generation) {
        val feedback: (Int) -> Unit = { message ->
            if (active()) Toast.makeText(flow.applicationContext, message, Toast.LENGTH_LONG).show()
        }
        flow.readerStorageFeedback = feedback
        onDispose { if (flow.readerStorageFeedback === feedback) flow.readerStorageFeedback = null }
    }
}

private fun NavGraphBuilder.readerRoute(
    navController: NavHostController,
    owner: SourceRouteOwner,
    readerPreferences: PortableReaderPreferences,
    onReaderPreferencesChanged: (PortableReaderPreferences) -> Unit,
    onExactChapterCompleted: suspend (BookIdentity.Remote, String, () -> Boolean) -> Unit,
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
        val installed = requestedSourceId?.let(owner.installer::trustedInstalledPackage)
        val initial = reader.initialPresentation?.takeIf {
            it.packageInfo.manifest.sourceId.value == requestedSourceId && it.packageInfo.packageSha256 == requestedPackageSha &&
                it.packageInfo.effectiveGrantFingerprint.orEmpty() == requestedGrant &&
                (it.packageInfo === installed || (installed == null && owner.installer.isCurrentInstallation(it.packageInfo)))
        }
        val initialResolved = initial?.packageInfo ?: installed?.takeIf {
            it.manifest.sourceId.value == requestedSourceId &&
                it.packageSha256 == requestedPackageSha &&
                it.effectiveGrantFingerprint.orEmpty() == requestedGrant &&
                owner.installer.isCurrentInstallation(it)
        }
        // Reset synchronously with the route/installation key. A previous installation
        // must never render for one frame while the new resolution is scheduled.
        var requestedPackage by remember(reader, requestedSourceId, requestedPackageSha, requestedGrant, installed) {
            mutableStateOf<Pair<Boolean, VerifiedHxpPackage?>>((initialResolved != null) to initialResolved)
        }
        val packageInfo = requestedPackage.second
        val renewalRetryToken by entry.savedStateHandle
            .getStateFlow(NativeReadRenewalRetryKey, 0L)
            .collectAsStateWithLifecycle()
        val renewalPending = renewalRetryToken > 0L && packageInfo?.let { owner.hasNativeReadRenewalRetry(entry.id, it) } == true
        val readVerification = reader.failure?.nativeReadVerification()
        LaunchedEffect(packageInfo, readVerification) {
            if (packageInfo?.sourcePolicy != null && readVerification != null) owner.autoRenewNativeRead(packageInfo, readVerification,
                { reader.failure?.nativeReadVerification() === readVerification }, reader::clearReadVerification,
                entry.id, Routes.VerifiedChapterPage)
        }
        NativeReadRenewalRetry(owner, entry, packageInfo) {
            owner.beginExplicitNativeRead()
            packageInfo?.let { reader.restore(it); reader.retryLoad(offlineOnly = false) }
        }
        LaunchedEffect(reader, owner.flow.mediaOwnerGeneration, owner.flow.mediaRetirement, reader.failure) {
            reader.revalidateReadVerification()
        }
        val mediaOwner = packageInfo?.let(owner.flow::sourceMediaSession)
        val coverCache = remember(owner, requestedPackage.first, packageInfo, installed,
            owner.credentialGeneration, mediaOwner, owner.flow.mediaOwnerGeneration, owner.flow.mediaRetirement,
            owner.flow.modern.authorityGeneration) {
            if (requestedPackage.first) owner.coverCacheState(packageInfo) else SourceCoverCacheState.Empty
        }
        val adjacentPreloadEnabled =
            org.tsuyomi.core.display.LocalDisplayEnvironment.current.effectiveProfile !=
                org.tsuyomi.core.display.DisplayProfile.EINK
        var handledCredentialGeneration by remember(entry) { mutableStateOf(owner.credentialGeneration) }
        LaunchedEffect(reader, requestedSourceId, requestedPackageSha, requestedGrant, installed,
            owner.credentialGeneration, verifiedChapterSequence, renewalPending) {
            // Continue directly into restore, without first composing an intermediate
            // package-only Reader and waiting for its effects to start.
            if (!requestedPackage.first) {
                val resolved = if (requestedSourceId != null && requestedPackageSha != null && requestedGrant != null) {
                    owner.installer.resolveInstalledSource(requestedSourceId)?.takeIf {
                        it.packageSha256 == requestedPackageSha && it.effectiveGrantFingerprint.orEmpty() == requestedGrant &&
                            owner.installer.isCurrentInstallation(it)
                    }
                } else null
                requestedPackage = true to resolved
            }
            val resolvedPackage = requestedPackage.second
            if (renewalPending) return@LaunchedEffect
            val credentialsAdvanced = owner.credentialGeneration != handledCredentialGeneration
            if (credentialsAdvanced) handledCredentialGeneration = owner.credentialGeneration
            if (resolvedPackage != null && entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == resolvedPackage.packageSha256) {
                reader.requireExplicitRead()
                return@LaunchedEffect
            }
            if (resolvedPackage == null) { reader.sourceUnavailable(); return@LaunchedEffect }
            val retryAuthFailure = credentialsAdvanced && verifiedChapterSequence == 0L && (
                reader.failure?.code == SourceErrorCode.VERIFICATION_REQUIRED ||
                    reader.failure?.code == SourceErrorCode.SESSION_REQUIRED
                )
            if (initial == null || retryAuthFailure || !reader.sourceReady) {
                reader.restore(resolvedPackage)
            }
            if (!reader.sourceReady) return@LaunchedEffect
            if (retryAuthFailure) {
                reader.retryLoad(offlineOnly = false)
                return@LaunchedEffect
            }
            if (verifiedChapterSequence == 0L) return@LaunchedEffect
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
        fun canLoadChapter() = reader.sourceReady && requestedPackage.first && packageInfo != null &&
            reader.loadTargetChapter != null && !renewalPending &&
            entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) != packageInfo.packageSha256 &&
            verifiedChapterSequence == 0L && reader.failure == null && !reader.chapterLoadInFlight &&
            (reader.document == null || reader.pendingChapter != null)
        // Restore can finish before effects from the previous composition run. Don't start a
        // read under an unresolved key that the ready composition is about to cancel.
        val targetId = reader.loadTargetChapter?.chapterId
        val selection = reader.chapterSelectionGeneration
        if (reader.sourceReady && requestedPackage.first && packageInfo != null && targetId != null &&
            verifiedChapterSequence == 0L && !renewalPending) {
            LaunchedEffect(reader, targetId, selection, packageInfo.packageSha256) {
                if (reader.chapterSelectionGeneration == selection && reader.loadTargetChapter?.chapterId == targetId &&
                    canLoadChapter()) reader.load()
            }
        }
        val document = reader.document.takeIf { reader.sourceReady && requestedPackage.first && packageInfo != null }
        LaunchedEffect(reader, reader.sourceReady, packageInfo?.packageSha256) {
            if (document != null) reader.hydratePreparedDirectory()
        }
        val documentGeneration = reader.documentGeneration
        val imageGeneration = reader.imageGeneration
        val identity = document?.identity?.book ?: owner.flow.selectedBook?.identity
            ?.takeIf { reader.sourceReady && requestedPackage.first && packageInfo != null }
        val preferenceContext = LocalContext.current
        val preferencesRepository =
            (LocalContext.current.applicationContext as TsuyomiApplication).readerPreferencesRepository
        // Seed only this admitted entry. Live subscriptions still own subsequent changes.
        val observationBook = identity ?: reader.document?.identity?.book
        val bookmarks = key(observationBook) {
            remember(observationBook, owner.flow) { observationBook?.let(owner.flow::observeBookmarks) }
                ?.collectAsStateWithLifecycle(initialValue = initial?.bookmarks)?.value
        }
        val requestedFlow = key(observationBook) {
            remember(observationBook, preferencesRepository, readerPreferences.flow) {
                observationBook?.let { preferencesRepository.requestedFlow(it, readerPreferences) }
            }?.collectAsStateWithLifecycle(
                initialValue = initial?.requestedFlow
                    ?: observationBook?.let { preferencesRepository.cachedRequestedFlow(it, readerPreferences) },
            )?.value
        }
        key(identity) {
        var mounted by remember(reader, documentGeneration) { mutableStateOf<ReaderLocator?>(null) }
        val routeLifecycle by entry.lifecycle.currentStateFlow.collectAsState()
        fun activeReader() = entry.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            navController.currentBackStackEntry === entry
        ReaderStorageFeedback(owner.flow, reader, documentGeneration) {
            activeReader() && reader.documentGeneration == documentGeneration && reader.document != null
        }
        val explicitReturnOnly = packageInfo != null &&
            entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256
        val chapters = if (reader.sourceReady && packageInfo != null) reader.chapters else emptyList()
        val navigationTargets = remember(chapters) {
            chapters.map { ReaderNavigationTarget(it.chapterId, it.title, sectionTitle = it.volumeTitle) }
        }
        ReaderScreen(
            bookIdentity = identity,
            document = document,
            loading = !requestedPackage.first || reader.loading ||
                (!explicitReturnOnly && !renewalPending && verifiedChapterSequence == 0L &&
                    reader.loadTargetChapter != null &&
                    (reader.document == null || (reader.pendingChapter != null && !reader.hasCachedResponse(reader.pendingChapter))) &&
                    reader.failure == null) ||
                (packageInfo != null && !reader.sourceReady && reader.failure == null) ||
                (identity != null && (bookmarks == null || requestedFlow == null)),
            failure = reader.failure,
            chapterLoadInFlight = reader.chapterLoadInFlight,
            verificationAvailable = packageInfo?.sourcePolicy == null || reader.failure?.code == SourceErrorCode.SESSION_REQUIRED ||
                reader.failure?.nativeReadVerification() != null,
            restoredLocator = reader.restoredLocator.takeIf { document != null },
            restorationGeneration = reader.restorationGeneration,
            navigationTargets = navigationTargets,
            navigationCountUnit = when (reader.directoryUnit) {
                SourceDirectoryUnit.CHAPTER -> ReaderNavigationCountUnit.CHAPTER
                SourceDirectoryUnit.PAGE -> ReaderNavigationCountUnit.PAGE
            },
            currentContentId = reader.currentChapter?.chapterId.orEmpty(),
            bookmarks = if (identity != null) bookmarks.orEmpty() else emptyList(),
            onToggleBookmark = { locator -> scope.launch { preferenceContext.withImportMutationFeedback { owner.flow.toggleBookmark(locator) } } },
            onSelectBookmark = { locator -> scope.launch(Dispatchers.Main.immediate) { reader.selectBookmark(locator) } },
            onReturnToOrigin = { locator -> scope.launch(Dispatchers.Main.immediate) { reader.selectLocator(locator) } },
            onRemoveBookmark = { locator -> scope.launch { preferenceContext.withImportMutationFeedback { owner.flow.removeBookmark(locator) } } },
            requestedFlow = requestedFlow?.takeIf { identity != null }?.flow ?: readerPreferences.flow ?: "scroll",
            hasFlowOverride = identity != null && requestedFlow?.overridden == true,
            onFlowOverrideChanged = { requested ->
                identity?.let { book -> scope.launch { preferenceContext.withImportMutationFeedback { preferencesRepository.setFlowOverride(book, requested) } } }
            },
            onSelectContent = { target ->
                reader.chapters.firstOrNull { it.chapterId == target.contentId }?.let { chapter ->
                    scope.launch(Dispatchers.Main.immediate, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        reader.selectChapter(chapter)
                        // Do not compose a pending-only frame just to launch the foreground read.
                        if (reader.pendingChapter == chapter && canLoadChapter()) reader.load()
                    }
                }
            },
            onSelectAdjacentContent = { target, end ->
                // Register the provisional handoff before returning control to Back or another turn.
                scope.launch(Dispatchers.Main.immediate, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    reader.requestAdjacent(target.contentId, end)
                }
            },
            onCancelAdjacent = reader::cancelAdjacent,
            onDismissFailure = reader::dismissFailure,
            onNavigateLink = { target -> when (target) {
                is ReaderLinkTarget.Internal -> scope.launch(Dispatchers.Main.immediate) { reader.navigateLink(target) }
                is ReaderLinkTarget.ExternalHttps -> try { uriHandler.openUri(target.url) }
                    catch (_: Exception) { externalLinkFailure = resources.getString(R.string.publication_external_unavailable) }
            } },
            onNavigateUp = { navController.navigateUp() },
            imageStore = reader.imageStore,
            imageVisibilityGeneration = imageGeneration,
            onImageVisible = { block ->
                if (reader.imageGeneration != imageGeneration) return@ReaderScreen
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
                if (reader.imageGeneration != imageGeneration) return@ReaderScreen
                reader.loadImage(
                    block,
                    coverCache.repository,
                    coverCache.packageRevision,
                    coverCache.credentialRevision,
                    scope,
                    retry = true,
                )
            },
            onMountedLocator = { locator, _ ->
                val currentMountedRoute = navController.currentBackStackEntry === entry &&
                    entry.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                if (mounted == null && currentMountedRoute && document != null && reader.document === document &&
                    locator.document == document.identity && reader.documentGeneration == documentGeneration
                ) {
                    mounted = locator
                    owner.flow.submitReaderObservation { reader.recordMountedDocument(document, documentGeneration, locator) }
                }
            },
            onLocatorChanged = { locator, precision ->
                if (mounted != null) owner.flow.submitReaderObservation {
                    reader.saveProgress(locator, precision, documentGeneration)
                }
            },
            onChapterCompleted = { chapterId ->
                if (mounted == null) return@ReaderScreen
                val activeDocument = reader.document ?: return@ReaderScreen
                val identity = activeDocument.identity.book as? BookIdentity.Remote ?: return@ReaderScreen
                val completionOwner = reader.completionOwner(chapterId, documentGeneration) ?: return@ReaderScreen
                val consumer = owner.flow.readerStorageFeedback
                owner.flow.submitReaderObservation {
                    if (completionOwner()) {
                        owner.flow.markChapterCompleted(identity, chapterId)
                        if (completionOwner()) owner.flow.withReaderStorageFeedback(committed = true, consumer = consumer) {
                            onExactChapterCompleted(identity, chapterId, completionOwner)
                        }
                    }
                }
            },
            preferences = readerPreferences,
            onPreferencesChanged = onReaderPreferencesChanged,
            onRetry = { packageInfo?.let { captured -> scope.launch(Dispatchers.Main.immediate) {
                reader.restore(captured)
                if (reader.sourceReady) reader.retryLoad()
            } } },
            onRefresh = { packageInfo?.let { captured -> scope.launch { reader.restore(captured); reader.load(offlineOnly = false, refresh = true) } } },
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
        val settledDocument = document?.takeIf { bookmarks != null && requestedFlow != null && !reader.loading && reader.failure == null }
        LaunchedEffect(owner.flow.navigationSaveFailed) {
            if (owner.flow.navigationSaveFailed) Toast.makeText(preferenceContext,
                "阅读位置未能保存，重新打开时可能无法恢复本章。", Toast.LENGTH_LONG).show()
        }
        val preloadDocument = settledDocument.takeIf {
            mounted != null && routeLifecycle.isAtLeast(Lifecycle.State.RESUMED) && !renewalPending &&
                adjacentPreloadEnabled && reader.pendingChapter == null && reader.currentChapter == owner.flow.selectedChapter
        }
        LaunchedEffect(
            reader,
            preloadDocument,
            documentGeneration,
            if (preloadDocument != null) reader.adjacentPreloadChapter else null,
            coverCache.packageRevision,
            coverCache.credentialRevision,
        ) {
            reader.preloadAdjacent(
                scope = scope,
                enabled = preloadDocument != null,
                repository = coverCache.repository,
                packageRevision = coverCache.packageRevision,
                credentialRevision = coverCache.credentialRevision,
                isActive = ::activeReader,
            )
        }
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
        val nativeRequest = entry.savedStateHandle.get<Boolean>(NativeReadVerificationKey) == true
        val requireCookieMetadata = entry.savedStateHandle.get<Boolean>(CookieMetadataVerificationKey) == true
        val cookieReadPreview = entry.savedStateHandle.get<Boolean>(CookieReadPreviewKey) == true
        val previewUrl = if (cookieReadPreview) owner.cookieReadPreviewUrl(entry.id) else null
        val searchBinding = owner.verificationSearchBinding.takeIf { operation == VerifiedPageOperation.SEARCH }
        val metadataCurrent = !requireCookieMetadata || owner.cookieMetadataVerificationIsCurrent(entry.id)
        DisposableEffect(entry, requireCookieMetadata, cookieReadPreview) {
            onDispose {
                if (requireCookieMetadata) owner.clearCookieMetadataVerification(entry.id)
                if (cookieReadPreview) owner.clearCookieReadPreviewBinding(entry.id)
            }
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
        val savedVerificationSource = entry.savedStateHandle.get<String>(VerificationSourceIdKey)
        val savedVerificationPackage = entry.savedStateHandle.get<String>(VerificationPackageShaKey)
        (if (nativeRequest || operation == VerifiedPageOperation.NONE && savedVerificationSource != null)
                savedVerificationSource?.let(owner.installer::trustedInstalledPackage)?.takeIf { it.packageSha256 == savedVerificationPackage }
            else if (operation == VerifiedPageOperation.SEARCH) searchBinding?.packageInfo
            else if (operation in setOf(VerifiedPageOperation.DETAIL, VerifiedPageOperation.DIRECTORY, VerifiedPageOperation.CHAPTER))
                owner.flow.selectedBook?.identity?.sourceId?.let(owner.installer::trustedInstalledPackage)
            else owner.installer.activePackage)?.let { packageInfo ->
            if (!owner.installer.isSourceEnabled(packageInfo.manifest.sourceId.value)) {
                SourceDisabledState(navController)
                return@let
            }
            if (cookieReadPreview && (!metadataCurrent || previewUrl == null)) {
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
            val completeInteractive = remember(entry, browserRouteOwner) {
                owner.interactiveVerificationCompletion(entry, packageInfo, browserRouteOwner)
            }
            val pageRequest by produceState(
                initialValue = VerificationPageRequest(
                    resolved = operation == VerifiedPageOperation.NONE && !nativeRequest,
                    url = null,
                ),
                operation,
                nativeRequest, nativeBinding,
                searchBinding?.requestId,
                searchBinding?.paused?.handleId,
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
                        VerifiedPageOperation.SEARCH -> searchBinding?.requestUrl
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
                credentialOwnerCurrent = browserRouteOwner,
                onRecognizeBookUrl = if (requireCookieMetadata || cookieReadPreview || nativeRequest || packageInfo.sourcePolicy?.recognizedBookUrls == null) null else { url ->
                    owner.flow.recognizeControlledBrowserBook(packageInfo, url) { browserRouteOwner() && browserSourceOwner() }
                },
                onOpenNativeBook = if (requireCookieMetadata || cookieReadPreview || nativeRequest || packageInfo.sourcePolicy?.recognizedBookUrls == null) null else { url, browserCurrent, saveSession ->
                    if (!browserSourceOwner()) false else owner.openControlledBrowserBook(
                        packageInfo, url, { browserRouteOwner() && browserCurrent() }, saveSession,
                    )
                },
                onCompleted = { renewal, saveSession ->
                    if (renewal) {
                        // Keep the existing owning entry's renewal continuation, but cancel a detached save on disposal.
                        val completion = entry.lifecycleScope.async(Dispatchers.Main.immediate) {
                            owner.completeVerification(entry.id,
                                current = { browserRouteOwner() && browserSourceOwner() }, saveSession = saveSession)
                        }
                        try { completion.await() } finally { if (!completion.isCompleted) completion.cancel() }
                    } else completeInteractive(saveSession)
                },
                onVerifiedPageCompleted = { explicitPageReturn ->
                    if (cookieReadPreview) {
                        if (browserRouteOwner()) owner.completeCookieReadPreview(entry.id)
                    } else if (browserRouteOwner()) {
                        owner.completeVerifiedPage(explicitPageReturn)
                    }
                },
                onCancel = {
                    owner.clearNativeReadVerification(entry.id)
                    if (navController.currentBackStackEntry?.id == entry.id) navController.navigateUp()
                },
                verifiedPageRequestUrl = if (cookieReadPreview) previewUrl else pageRequest.url,
                verifiedPageRequestResolved = cookieReadPreview || pageRequest.resolved,
                requireExactRequest = nativeRequest && nativeCurrent || cookieReadPreview,
                requireCookieMetadata = requireCookieMetadata,
                readPreview = cookieReadPreview,
                onSaveFavoritePreview = if (cookieReadPreview && owner.isFavoriteCookiePreview(entry.id)) ({ revision, current ->
                    owner.saveFavoriteCookiePreview(entry.id, revision) { browserRouteOwner() && current() }
                }) else null,
                automaticRenewal = !requireCookieMetadata && nativeBinding?.automaticRenewal == true,
                onAutomaticRenewalAborted = { owner.abortAutomaticNativeReadRenewal(entry.id) },
                classifyRenewalPage = if (nativeRequest) ({ snapshot -> owner.classifyNativeReadRenewal(entry.id, snapshot) }) else null,
                classifyForegroundPage = searchBinding?.takeIf {
                    !nativeRequest && !requireCookieMetadata && it.foregroundPageEligible
                }?.let { binding -> { snapshot ->
                    browserRouteOwner() && owner.verificationSearchBinding === binding &&
                        binding.owner.canAutoUseForegroundPage(binding, snapshot) &&
                        browserRouteOwner() && owner.verificationSearchBinding === binding
                } },
                admitRequestedPage = when {
                    cookieReadPreview -> ({ owner.admitCookieReadPreviewUrl(entry.id) })
                    nativeRequest -> ({ owner.nativeReadVerificationUrl(entry.id) })
                    else -> null
                },
                previewRequestCurrent = if (cookieReadPreview) ({ url -> browserRouteOwner() && owner.cookieReadPreviewUrl(entry.id) == url }) else null,
                onUseVerifiedPage = if (cookieReadPreview) ({ snapshot, current ->
                    owner.useCookieReadPreview(entry.id, snapshot) { browserRouteOwner() && current?.invoke() == true }
                }) else if (nativeRequest || packageInfo.sourcePolicy != null && operation != VerifiedPageOperation.SEARCH) null else when (operation) {
                    VerifiedPageOperation.NONE -> null
                    VerifiedPageOperation.SEARCH -> searchBinding?.takeIf { it.paused?.automaticResumeAllowed == true }
                        ?.let { binding -> { snapshot, foregroundCurrent ->
                            owner.useSearchVerifiedPage(binding, snapshot, foregroundCurrent, browserRouteOwner)
                        } }
                    VerifiedPageOperation.HOME -> { snapshot, _ -> owner.useHomeVerifiedPage(snapshot) }
                    VerifiedPageOperation.DETAIL -> { snapshot, _ -> owner.useDetailVerifiedPage(snapshot) }
                    VerifiedPageOperation.DIRECTORY -> { snapshot, _ -> owner.useDirectoryVerifiedPage(snapshot) }
                    VerifiedPageOperation.CHAPTER -> { snapshot, _ -> owner.useChapterVerifiedPage(snapshot, chapterVerificationTarget) }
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


@Composable
internal fun <T, R> SourceBookState<T>.toBookScreenState(readVerificationAvailable: Boolean = true, transform: (T) -> R): BookScreenState<R> = when (this) {
    SourceBookState.Loading -> BookScreenState.Loading
    is SourceBookState.Content -> remember(this, transform) { BookScreenState.Content(transform(value)) }
    is SourceBookState.Failure -> {
        val message = if (diagnostic.safeCode == "source-disabled" || diagnostic.safeCode == "favorites-pull-disabled") {
            modernFailureMessage(diagnostic.safeCode)
        } else stringResource(when (org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.entries.firstOrNull { it.wireValue == diagnostic.safeCode }) {
            org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.ACCESS_DENIED -> R.string.source_book_access_denied
            org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.METHOD_REJECTED -> R.string.source_book_method_rejected
            org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.UNSUPPORTED,
            org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.UPGRADE_REQUIRED,
            org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.SERVER_UNAVAILABLE,
            org.tsuyomi.source.extensionmanager.SourceFailureCodeV1.MAINTENANCE -> R.string.source_book_unavailable
            else -> when (code) {
            SourceErrorCode.NETWORK_OFFLINE -> R.string.source_book_network_offline
            SourceErrorCode.NETWORK_TIMEOUT -> R.string.source_book_network_timeout
            SourceErrorCode.NETWORK_REDIRECT_DISALLOWED -> R.string.source_book_network_blocked
            SourceErrorCode.ORIGIN_NOT_GRANTED -> R.string.source_book_origin_not_granted
            SourceErrorCode.NETWORK_RESPONSE_TOO_LARGE -> R.string.source_book_response_invalid
            SourceErrorCode.SESSION_REQUIRED -> R.string.source_book_session_required
            SourceErrorCode.VERIFICATION_REQUIRED -> R.string.source_book_verification_required
            SourceErrorCode.ACCESS_DENIED -> R.string.source_book_access_denied
            SourceErrorCode.EMPTY_SOURCE_RESPONSE -> R.string.source_book_content_missing
            SourceErrorCode.MALFORMED_SOURCE_RESPONSE -> R.string.source_book_parse_failed
            SourceErrorCode.EXTENSION_CANCELLED -> R.string.source_book_cancelled
            SourceErrorCode.RATE_LIMITED -> R.string.source_book_rate_limited
            SourceErrorCode.SEARCH_UPGRADE_REQUIRED, SourceErrorCode.SEARCH_RECOVERY_EXPIRED -> R.string.source_book_unavailable
            else -> R.string.source_book_failed
            }
        })
        remember(this, message, readVerificationAvailable) {
            BookScreenState.Failure(
                message = message,
                verificationRequired = code == SourceErrorCode.SESSION_REQUIRED || code == SourceErrorCode.VERIFICATION_REQUIRED && readVerificationAvailable,
            )
        }
    }
}
