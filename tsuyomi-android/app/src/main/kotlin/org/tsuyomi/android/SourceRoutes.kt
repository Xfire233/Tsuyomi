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
import androidx.navigation.compose.currentBackStackEntryAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import org.tsuyomi.feature.book.DetailMutationReason
import org.tsuyomi.feature.book.detailMutationReasonResource
import org.tsuyomi.feature.book.DetailCollectionDestination
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.book.BookDetailContent
import org.tsuyomi.feature.book.BookDirectory
import org.tsuyomi.feature.book.BookScreenState
import org.tsuyomi.feature.book.unavailableChaptersNotice
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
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
    listOf(Routes.LibraryMirror, Routes.LibraryMirrorFolder).forEach { routePattern ->
        appDestination(routePattern) { entry ->
        val scope = rememberCoroutineScope()
        val mirrorBindingId = entry.arguments?.getString("bindingId")
        val mirrorTargetId = entry.arguments?.getString("targetId")
        fun currentMirrorPackage() = mirrorBindingId?.let { sourceId ->
            owner.installer.trustedInstalledPackages.firstOrNull { it.manifest.sourceId.value == sourceId }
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
        val remote = rememberSourceRemoteLibraryRouteOwner(
            entry = entry,
            flow = owner.flow,
            source = mirrorPackage,
            credentialGeneration = owner.credentialGeneration,
            handoverGeneration = handoverGeneration,
            packageProvider = ::currentMirrorPackage,
        )
        val visibleTargetId = mirrorTargetId
        val groupingEnabled = visibleTargetId != null || mirrorBindingId?.let(libraryFlow::isWebsiteGroupingEnabled) == true
        val legacyPullDisabled = mirrorDisabledReason(owner, mirrorBindingId)
        val currentMirrorEntry by navController.currentBackStackEntryAsState()
        LaunchedEffect(remote, visibleTargetId, mirrorPackage, currentMirrorEntry === entry, handoverGeneration, legacyPullDisabled) {
            if (currentMirrorEntry !== entry) return@LaunchedEffect
            mirrorPackage?.let { pkg ->
                owner.flow.open(pkg)
                remote.restore(pkg.manifest.sourceId.value)
                remote.selectTarget(visibleTargetId)
                val hasRetainedCache = remote.hasCurrentMirror() && (remote.books.isNotEmpty() || remote.status == RemoteLibraryRouteStatus.Empty)
                if (hasRetainedCache && legacyPullDisabled == null && handoverGeneration != null &&
                    owner.flow.shouldAutoRefreshLegacyMirror(pkg)
                ) {
                    remote.refresh(intent = SourceRequestIntent.FOLDER_PULL) { navController.currentBackStackEntry === entry }
                    owner.notifyLibraryChanged()
                }
            }
        }
        val mirrorMounted = remote.hasCurrentMirror()
        val mountedBooks = if (mirrorMounted) remote.books else emptyList()
        val mountedCredential = owner.credentialGeneration
        fun mounted() = remote.hasCurrentMirror() && remote.books === mountedBooks &&
            owner.credentialGeneration == mountedCredential && currentMirrorPackage() == mirrorPackage
        val visibleBooks = if (visibleTargetId == null) mountedBooks else mountedBooks.filter { it.remoteTargetId == visibleTargetId }
        val targets = if (mirrorMounted) remote.targets else emptyList()
        val status = when {
            handoverGeneration == null && mirrorPackage != null -> RemoteLibraryRouteStatus.VerificationRequired
            mirrorMounted && visibleTargetId != null && targets.none { it.targetId == visibleTargetId } ->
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
            RemoteLibraryRouteStatus.Empty -> if (targets.isNotEmpty() && groupingEnabled) RemoteLibraryViewState.CONTENT else RemoteLibraryViewState.EMPTY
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
        val selectedMirrorIds = if (mirrorMounted) remote.selectedIds else emptySet()
        BackHandler(enabled = currentMirrorEntry?.id == entry.id && selectedMirrorIds.isNotEmpty()) {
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
            onRequestCopy = if (!mirrorMounted || !remote.canCopyMirror()) null else ({
                scope.launch {
                    if (remote.requestCopy() != null) owner.notifyLibraryChanged()
                }
            }),
            onOpenVerification = owner::navigateToVerification,
            onOpenBook = { book ->
                scope.launch(Dispatchers.Main.immediate) {
                    val expected = mirrorPackage ?: return@launch
                    if (!mounted()) return@launch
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
            onSelectTarget = remote::selectTarget,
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
            onRequestMoveBook = { book ->
                if (groupingEnabled) scope.launch { remote.requestMove(book) }
            },
            moveTargetSelectionBook = remote.moveTargetSelectionBook.takeIf { mirrorMounted },
            onDismissMoveSelection = remote::dismissMove,
            onConfirmMove = { book, targetId, targetName ->
                scope.launch {
                    remote.confirmMove(book, targetId, targetName)
                    owner.notifyLibraryChanged()
                }
            },
            onCheckUpdates = if (!canRefreshBooks || handoverGeneration == null || resolvedSourceId.isBlank()) null else ({
                application.updateScheduler.enqueueManual(resolvedSourceId)
                statusNotice = resources.getString(R.string.source_mirror_updates_enqueued, resolvedSourceName.ifBlank { resolvedSourceId })
            }),
            coverState = { book -> artwork.coverState(owner.flow, book, mirrorPackage, navController, entry,
                foreground = currentMirrorEntry === entry, resolveMissing = canRefreshBooks && !remote.loading && deviceOnline,
                mounted = ::mounted) },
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
    detailChrome: @Composable (SourceDetailRouteOwner, VerifiedHxpPackage?, NavBackStackEntry, Boolean?, org.tsuyomi.core.ui.components.TsuyomiOverflowAction?) -> Unit,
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
        val favoriteSourcePolicy = packageInfo?.manifest?.sourceId?.value?.let(owner.installer.sourcePolicies::get)
        ModernReadRecoveryLifetime(owner, entry)
        DisposableEffect(detail, entry) {
            onDispose {
                if (!owner.hasCurrentNativeReadRecoveryFrom(entry.id, owner.flow.operationPackage)) detail.clearFavoriteReadRecovery()
            }
        }
        var legacyFavoriteFeedback by remember(packageInfo, detail.selectedBook?.identity, owner.credentialGeneration) {
            mutableStateOf<RemoteLibrarySnapshotRefreshResult?>(null)
        }
        var legacyMembership by remember(packageInfo, detail.selectedBook?.identity, owner.credentialGeneration) { mutableStateOf<Boolean?>(null) }
        var legacyFavoriteWorking by remember { mutableStateOf(false) }
        suspend fun refreshDetailFavorites() {
            val book = (detail.state as? SourceBookState.Content)?.value?.summary ?: return
            val expectedPackage = packageInfo ?: return
            if (mirrorDisabledReason(owner, expectedPackage.manifest.sourceId.value) != null) return
            if (navController.currentBackStackEntry !== entry || modern.working || detail.selectedBook?.identity != book.identity ||
                book.identity.sourceId != expectedPackage.manifest.sourceId.value) return
            if (expectedPackage.sourcePolicy != null) {
                owner.beginExplicitNativeRead()
                detail.clearReadVerification()
                detail.refreshFavoriteMembership(expectedPackage, entry.id)
            } else {
                if (legacyFavoriteWorking) return
                val current = owner.flow.controlledBrowserOwner(expectedPackage)
                if (!current()) return
                legacyFavoriteWorking = true
                legacyFavoriteFeedback = null
                try {
                    val feedback = detail.refreshLegacyFavorites(expectedPackage)
                    val result = feedback is RemoteLibrarySnapshotRefreshResult.Success
                    val membership = if (result) owner.flow.remoteLibrary.knownFavoriteMembership(expectedPackage, book.identity) else null
                    if (current() && navController.currentBackStackEntry === entry && detail.selectedBook?.identity == book.identity) {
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
        LaunchedEffect(detail, requestedPackage.first, packageInfo?.packageSha256, verifiedDetailSequence, verifiedDirectorySequence,
            favoriteReadPending, renewalPending, owner.credentialGeneration) {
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
                detail.loadOnEntry(packageInfo, detailEntryToken, offlineOnly = favoriteBookKey != null && !favoriteOpen,
                    favoriteOpen = favoriteOpen)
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
        val modernAddUnavailable = packageInfo?.takeIf { modernFavorites }?.let { modern.favoriteWriteUnavailableReason(it, true) }
        val modernAddUnavailableText = modernAddUnavailable?.let { favoriteWriteUnavailableMessage(it) }
        var modernActionLease by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) {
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
        var readerEntering by remember(summary?.identity) { mutableStateOf(false) }
        var readerEntryFailed by remember(summary?.identity) { mutableStateOf(false) }
        if (readerEntryFailed) TsuyomiDialog(
            title = stringResource(R.string.title_reader),
            text = stringResource(R.string.forum_entry_unavailable),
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
        fun openSourceReading(contentId: String? = null) {
            if (readerEntering) return
            if (!forumReadingAvailable) {
                if (packageInfo?.sourcePolicy?.forum != null && summary != null && detail.state is SourceBookState.Failure) {
                    readerEntryFailed = true
                }
                return
            }
            val capturedPackage = requireNotNull(packageInfo)
            val capturedSummary = requireNotNull(summary)
            readerEntering = true
            scope.launch(Dispatchers.Main.immediate) {
                try { openForumReader(navController, owner.flow, capturedPackage, capturedSummary, contentId) }
                catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (navController.currentBackStackEntry === entry) readerEntryFailed = true
                }
                catch (_: org.tsuyomi.shared.sourcecontract.SourceException) {
                    if (navController.currentBackStackEntry === entry) readerEntryFailed = true
                }
                catch (_: IllegalArgumentException) {
                    if (navController.currentBackStackEntry === entry) readerEntryFailed = true
                }
                finally { readerEntering = false }
            }
        }
        fun openChapter(target: ReaderNavigationTarget) {
            if (packageInfo?.sourcePolicy?.forum != null) {
                openSourceReading(target.contentId)
                return
            }
            if (readerEntering) return
            val capturedPackage = packageInfo ?: run {
                if (requestedPackage.first) readerEntryFailed = true
                return
            }
            val capturedSummary = summary ?: return
            val chapter = (detail.directoryState as? SourceBookState.Content)?.value?.chapters
                ?.firstOrNull { it.chapterId == target.contentId } ?: return
            val current = owner.flow.controlledBrowserOwner(capturedPackage)
            if (!detail.hasCurrentSession || !current() || detail.selectedBook?.identity != capturedSummary.identity) {
                readerEntryFailed = true
                return
            }
            readerEntering = true
            scope.launch(Dispatchers.Main.immediate) {
                try {
                    detail.selectChapter(chapter)
                    if (navController.currentBackStackEntry !== entry) return@launch
                    if (!detail.hasCurrentSession || !current() || !owner.openReader(capturedPackage, capturedSummary, chapter, offlineOnly = false)) {
                        readerEntryFailed = true
                    }
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (navController.currentBackStackEntry === entry) readerEntryFailed = true
                } finally {
                    readerEntering = false
                }
            }
        }
        fun openAuthorSearch(reference: SourceAuthorReference) {
            navController.navigate(Routes.Search)
            val searchEntry = requireNotNull(navController.currentBackStackEntry)
            searchEntry.lifecycleScope.launch(Dispatchers.Main.immediate) {
                sourceSearchRouteOwner(searchEntry, owner).submitAuthor(reference)
            }
        }
        var destinationMenuExpanded by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) { mutableStateOf(false) }
        var destinationTargets by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) { mutableStateOf<List<org.tsuyomi.shared.sourcecontract.RemoteTarget>>(emptyList()) }
        var loadingDestinationTargets by remember { mutableStateOf(false) }
        var selectedDestinationCollections by remember { mutableStateOf<Set<String>>(emptySet()) }
        var remoteRemoveConfirmationVisible by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) { mutableStateOf(false) }
        var remoteMoveTargetSelectionVisible by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration, modern.authorityGeneration) { mutableStateOf(false) }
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
        suspend fun loadRemoteDestinationTargets(expectedSourceId: String): Boolean {
            val expectedPackage = packageInfo
                ?.takeIf { it.manifest.sourceId.value == expectedSourceId }
            if (expectedPackage == null) {
                showDestinationFailure("source-changed")
                return false
            }
            val current = owner.flow.controlledBrowserOwner(expectedPackage)
            if (!current()) {
                showDestinationFailure("source-changed")
                return false
            }
            if (expectedPackage.sourcePolicy != null) {
                destinationTargets = emptyList()
                return true
            }
            val result = owner.flow.listRemoteTargets()
            if (!current()) {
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
                    return true
                }
                RemoteTargetReadResult.Unsupported -> {
                    destinationTargets = emptyList()
                    return true
                }
                RemoteTargetReadResult.LoginRequired -> showDestinationMessage("需要登录")
                RemoteTargetReadResult.VerificationRequired -> showDestinationMessage("需要完成验证")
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
            if (applied) showDestinationMessage("本地位置已更新")
            else destinationFeedback = DestinationFeedback.Resource(R.string.library_read_failure_safe)
        }
        fun selectedWebsiteTarget(targetId: String?): org.tsuyomi.shared.sourcecontract.RemoteTarget? =
            if (websiteGroupingEnabled) {
                destinationTargets.firstOrNull { it.targetId == targetId }
            } else {
                defaultRemoteTarget(destinationTargets)
            }
        val detailResources = LocalResources.current
        var pendingWebsiteAdd by remember(summary?.identity, packageInfo?.packageSha256, owner.credentialGeneration) {
            mutableStateOf<PendingWebsiteAdd?>(null)
        }
        suspend fun applyWebsiteDestination(
            book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            targetId: String?,
            pinLocally: Boolean,
        ) {
            partialMoveTargetName = null
            val target = selectedWebsiteTarget(targetId)
            val defaultTarget = defaultRemoteTarget(destinationTargets)
            if (target == null || defaultTarget == null) {
                showDestinationMessage("网站目标不可用")
                return
            }
            when (val result = owner.flow.addBookToWebsiteTarget(
                book,
                target.targetId,
                target.displayName,
                defaultTarget.targetId,
                pinLocally = pinLocally,
            )) {
                RemoteTargetedAddResult.PinnedPendingRemoteVerify -> {
                    showDestinationMessage(detailResources.getString(R.string.website_add_pinned_pending_verify))
                }
                RemoteTargetedAddResult.Unresolved -> showDestinationMessage("网站结果待确认")
                RemoteTargetedAddResult.Cancelled -> showDestinationMessage("操作已取消")
                is RemoteTargetedAddResult.Failure -> showDestinationFailure(result.safeCode)
            }
            owner.notifyLibraryChanged()
        }
        fun requestLegacyWebsiteAdd(
            book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
            targetId: String?,
        ) {
            if (detail.localState.inLibrary) {
                scope.launch { applyWebsiteDestination(book, targetId, pinLocally = false) }
            } else {
                val target = selectedWebsiteTarget(targetId)
                pendingWebsiteAdd = PendingWebsiteAdd.Legacy(
                    book = book,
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
            detail.addBookToWebsite(book, lease, pinLocalBook = pinLocally)
            if (detail.selectedBook?.identity == book.identity && modern.canPublishFavoriteResult(book.identity) &&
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
            val book = summary ?: return
            val expectedPackage = packageInfo ?: return
            val options = owner.installer.sourcePolicies[book.identity.sourceId]
            val lease = capturedLease ?: options?.let { modern.captureFavoriteAction(expectedPackage, book, true, it) }
            if (lease == null) {
                detail.favoriteActionUnavailable(book, true, modernAddUnavailable ?: "favorite-owner-retired")
                return
            }
            modernActionLease = lease
            if (detail.localState.inLibrary) {
                val selection = owner.flow.favoriteSelectionOwner(book)
                scope.launch { if (selection() && navController.currentBackStackEntry === entry) applyFlatFavorite(book, lease, pinLocally = false) }
            } else {
                pendingWebsiteAdd = PendingWebsiteAdd.Modern(book = book, lease = lease)
            }
        }
        LaunchedEffect(remoteDestinationRequest, requestedPackage.first, packageInfo?.packageSha256) {
            if (remoteDestinationRequest <= 0L || !requestedPackage.first) return@LaunchedEffect
            if (modernFavorites) {
                entry.savedStateHandle[RemoteDestinationRequestKey] = 0L
                val capturedLease = summary?.let { owner.flow.takeFavoriteAction(it.identity, true) }
                if (capturedLease != null) requestFlatFavorite(capturedLease)
                else summary?.let { detail.favoriteActionUnavailable(it, true,
                    modernAddUnavailable ?: "favorite-owner-retired") }
                return@LaunchedEffect
            }
            destinationMenuExpanded = true
            loadingDestinationTargets = true
            val identity = summary?.identity
            val requestedTargetId = entry.savedStateHandle.remove<String>(RemoteDestinationTargetIdKey)
            try {
                if (identity == null) {
                    showDestinationFailure("source-not-open")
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
            val disabledReason = mirrorDisabledReason(owner, packageInfo?.manifest?.sourceId?.value)
            val metadataReady = (detail.state as? SourceBookState.Content)?.value?.directoryAvailable == false ||
                detail.directoryState != SourceBookState.Loading
            val canRefresh = metadataReady && !modern.working && !legacyFavoriteWorking &&
                detail.mutation?.phase != org.tsuyomi.feature.book.DetailMutationPhase.WORKING
            val refreshAction = packageInfo?.takeIf { it.hasWebsiteFavorites && detail.state is SourceBookState.Content && disabledReason == null }
                ?.let { org.tsuyomi.core.ui.components.TsuyomiOverflowAction(
                    label = stringResource(R.string.detail_website_favorites_refresh),
                    onClick = { scope.launch(Dispatchers.Main.immediate) { refreshDetailFavorites() } }, enabled = canRefresh,
                ) }
            detailChrome(detail, packageInfo, entry, if (modernFavorites) remoteMembership else legacyMembership, refreshAction)
            val readFailure = modern.failure?.takeIf { modern.ownsReadFailure("favorites", entry.id) }
            val preview = owner.cookieReadPreviewDisplay(entry.id)
            val routeHeaderBanners: @Composable () -> Unit = {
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
        val directoryRefreshState: SourceBookState<SourceDirectory>? = detail.directoryRefreshFailure
        fun openDetailVerification(detailFailed: Boolean) {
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
            // Pass a lambda instead of ::openChapter; Kotlin's capturing local FunctionReferenceImpl
            // omits closure fields (packageInfo/requestedPackage) from equals(), pinning stale rows.
            onSelectChapter = { openChapter(it) },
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
                            showDestinationFailure("source-not-open")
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
                        summary?.let { book -> requestLegacyWebsiteAdd(book, targetId) }
                    },
                    onDismiss = dismissMenu,
                    onApplyFlatWebsite = if (modernFavorites) ({ requestFlatFavorite() }) else null,
                    flatWebsiteUnavailableReason = modernAddUnavailableText,
                    sourceName = detailSiteName,
                )
            },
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
            onRetry = { owner.flow.retryFailedVisibleCovers(); scope.launch { packageInfo?.let { detail.restore(it) } ?: detail.sourceUnavailable() } },
            onRetryDirectory = { owner.flow.retryFailedVisibleCovers(); scope.launch { detail.loadDirectory(manualRefresh = true) } },
            onOpenDirectoryVerification = { openDetailVerification(detailFailed = false) },
            onUseOfflineCache = { scope.launch { detail.loadAll(offlineOnly = true) } },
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
        if (readerEntering) {
            TsuyomiInlineLoadingIndicator(
                text = stringResource(org.tsuyomi.feature.reader.R.string.reader_loading_chapter),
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
        pendingWebsiteAdd?.let { pending ->
            val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
            var alsoPinLocal by rememberSaveable(
                pending.book.identity.storageKey,
                (pending as? PendingWebsiteAdd.Legacy)?.targetId,
            ) { mutableStateOf(true) }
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
                    if (pending is PendingWebsiteAdd.Modern && modernActionLease === pending.lease) modernActionLease = null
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
                    val pinChoice = alsoPinLocal
                    pendingWebsiteAdd = null
                    when (pending) {
                        is PendingWebsiteAdd.Legacy -> scope.launch {
                            applyWebsiteDestination(pending.book, pending.targetId, pinLocally = pinChoice)
                        }
                        is PendingWebsiteAdd.Modern -> {
                            val selection = owner.flow.favoriteSelectionOwner(pending.book)
                            scope.launch {
                                if (selection() && navController.currentBackStackEntry === entry) {
                                    applyFlatFavorite(pending.book, pending.lease, pinLocally = pinChoice)
                                }
                            }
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
                                    onClick = {
                                        remoteMoveTargetSelectionVisible = false
                                        scope.launch {
                                            detail.moveSelectedBookOnWebsite(target.targetId, target.displayName)
                                            owner.notifyLibraryChanged()
                                        }
                                    },
                                )
                            }
                        }
                    }
                },
                confirmLabel = if (eInk) "确认移动" else null,
                onConfirm = if (eInk) ({
                    val picked = destinationTargets.firstOrNull { it.targetId == pickedMoveTargetId }
                    remoteMoveTargetSelectionVisible = false
                    if (picked != null) {
                        scope.launch {
                            detail.moveSelectedBookOnWebsite(picked.targetId, picked.displayName)
                            owner.notifyLibraryChanged()
                        }
                    }
                }) else null,
                confirmEnabled = eInk && pickedMoveTargetId.isNotEmpty(),
                dismissLabel = "取消",
            )
        }
        if (remoteRemoveConfirmationVisible && summary != null) {
            val unfavoriteLabel = stringResource(R.string.source_mirror_unfavorite_site, detailSiteName)
            TsuyomiDialog(
                onDismissRequest = { remoteRemoveConfirmationVisible = false },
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
                            val selection = owner.flow.favoriteSelectionOwner(summary)
                            scope.launch {
                                if (!selection() || navController.currentBackStackEntry !== entry) return@launch
                                detail.removeSelectedBookFromWebsite(lease)
                                if (detail.selectedBook?.identity == summary.identity && modern.canPublishFavoriteResult(summary.identity) &&
                                    detail.mutation?.operation == org.tsuyomi.feature.book.DetailMutationOperation.REMOVE_FROM_REMOTE &&
                                    detail.mutation?.phase == org.tsuyomi.feature.book.DetailMutationPhase.SUCCESS)
                                    entry.savedStateHandle[RemoteBookMembershipKey] = false
                            }
                            return@TsuyomiDialog
                        }
                        scope.launch {
                            detail.removeSelectedBookFromWebsite()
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

private sealed interface PendingWebsiteAdd {
    val book: org.tsuyomi.shared.sourcecontract.SourceBookSummary

    data class Legacy(
        override val book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
        val targetId: String?,
        val targetName: String?,
    ) : PendingWebsiteAdd

    data class Modern(
        override val book: org.tsuyomi.shared.sourcecontract.SourceBookSummary,
        val lease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease,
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
        val mediaOwner = packageInfo?.let(owner.flow::sourceMediaSession)
        val coverCache = remember(owner, requestedPackage.first, packageInfo, owner.installer.trustedInstalledPackages,
            owner.credentialGeneration, mediaOwner, owner.flow.mediaOwnerGeneration, owner.flow.mediaRetirement,
            owner.flow.modern.authorityGeneration) {
            if (requestedPackage.first) owner.coverCacheState(packageInfo) else SourceCoverCacheState.Empty
        }
        val adjacentPreloadEnabled =
            org.tsuyomi.core.display.LocalDisplayEnvironment.current.effectiveProfile !=
                org.tsuyomi.core.display.DisplayProfile.EINK
        var handledCredentialGeneration by remember(entry) { mutableStateOf(owner.credentialGeneration) }
        LaunchedEffect(reader, requestedPackage.first, packageInfo?.packageSha256, owner.credentialGeneration, verifiedChapterSequence) {
            val credentialsAdvanced = owner.credentialGeneration != handledCredentialGeneration
            if (credentialsAdvanced) handledCredentialGeneration = owner.credentialGeneration
            if (!requestedPackage.first) return@LaunchedEffect
            if (renewalPending) return@LaunchedEffect
            if (packageInfo != null && entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256) {
                reader.requireExplicitRead()
                return@LaunchedEffect
            }
            if (packageInfo == null) { reader.sourceUnavailable(); return@LaunchedEffect }
            val retryAuthFailure = credentialsAdvanced && verifiedChapterSequence == 0L && (
                reader.failure?.code == SourceErrorCode.VERIFICATION_REQUIRED ||
                    reader.failure?.code == SourceErrorCode.SESSION_REQUIRED
                )
            reader.restore(packageInfo)
            if (!reader.sourceReady) return@LaunchedEffect
            if (retryAuthFailure && reader.document != null && reader.pendingChapter == null) {
                reader.load(offlineOnly = false)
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
        LaunchedEffect(reader.sourceReady, reader.loadTargetChapter?.chapterId, reader.chapterSelectionGeneration,
            requestedPackage.first, packageInfo?.packageSha256, verifiedChapterSequence) {
            if (!reader.sourceReady || !requestedPackage.first || packageInfo == null || reader.loadTargetChapter == null) return@LaunchedEffect
            if (renewalPending) return@LaunchedEffect
            if (entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256) return@LaunchedEffect
            if (verifiedChapterSequence == 0L && reader.failure == null && !reader.loading &&
                (reader.document == null || reader.pendingChapter != null)) {
                reader.load()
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
        val explicitReturnOnly = packageInfo != null &&
            entry.savedStateHandle.get<String>(NativeReadSessionOnlyKey) == packageInfo.packageSha256
        ReaderScreen(
            bookIdentity = identity,
            document = document,
            loading = !requestedPackage.first || reader.loading ||
                (!explicitReturnOnly && !renewalPending && verifiedChapterSequence == 0L &&
                    reader.loadTargetChapter != null && (reader.document == null || reader.pendingChapter != null) &&
                    reader.failure == null) ||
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
            navigationCountUnit = when (reader.directoryUnit) {
                SourceDirectoryUnit.CHAPTER -> ReaderNavigationCountUnit.CHAPTER
                SourceDirectoryUnit.PAGE -> ReaderNavigationCountUnit.PAGE
            },
            currentContentId = reader.currentChapter?.chapterId.orEmpty(),
            bookmarks = bookmarks.orEmpty(),
            onToggleBookmark = { locator -> scope.launch { preferenceContext.withImportMutationFeedback { owner.flow.toggleBookmark(locator) } } },
            onSelectBookmark = { locator -> scope.launch { reader.selectBookmark(locator) } },
            onReturnToOrigin = { locator -> scope.launch { reader.selectLocator(locator) } },
            onRemoveBookmark = { locator -> scope.launch { preferenceContext.withImportMutationFeedback { owner.flow.removeBookmark(locator) } } },
            requestedFlow = requestedFlow?.flow ?: readerPreferences.flow ?: "scroll",
            hasFlowOverride = requestedFlow?.overridden == true,
            onFlowOverrideChanged = { requested ->
                identity?.let { book -> scope.launch { preferenceContext.withImportMutationFeedback { preferencesRepository.setFlowOverride(book, requested) } } }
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
                is ReaderLinkTarget.ExternalHttps -> try { uriHandler.openUri(target.url) }
                    catch (_: Exception) { externalLinkFailure = resources.getString(R.string.publication_external_unavailable) }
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
                scope.launch { preferenceContext.withImportMutationFeedback { reader.saveProgress(locator, precision, documentGeneration) } }
            },
            onChapterCompleted = { chapterId ->
                val activeDocument = reader.document ?: return@ReaderScreen
                val identity = activeDocument.identity.book as? BookIdentity.Remote ?: return@ReaderScreen
                val completionOwner = reader.completionOwner(chapterId, documentGeneration) ?: return@ReaderScreen
                scope.launch {
                    preferenceContext.withImportMutationFeedback {
                        if (!completionOwner()) return@withImportMutationFeedback
                        owner.flow.markChapterCompleted(identity, chapterId)
                        if (completionOwner()) onExactChapterCompleted(identity, chapterId, completionOwner)
                    }
                }
            },
            preferences = readerPreferences,
            onPreferencesChanged = onReaderPreferencesChanged,
            onRetry = { packageInfo?.let { captured -> scope.launch { reader.restore(captured); reader.load(offlineOnly = false, refresh = true) } } },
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
        LaunchedEffect(reader, settledDocument, documentGeneration) {
            if (settledDocument != null && reader.recordMountedDocument(settledDocument, documentGeneration)) {
                owner.notifyLibraryChanged()
            }
        }
        val preloadDocument = settledDocument.takeIf { adjacentPreloadEnabled && reader.pendingChapter == null }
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
                owner.installer.trustedInstalledPackages.firstOrNull {
                    it.manifest.sourceId.value == savedVerificationSource && it.packageSha256 == savedVerificationPackage
                }
            else if (operation == VerifiedPageOperation.SEARCH) searchBinding?.packageInfo
            else if (operation in setOf(VerifiedPageOperation.DETAIL, VerifiedPageOperation.DIRECTORY, VerifiedPageOperation.CHAPTER))
                owner.installer.trustedInstalledPackages.firstOrNull { it.manifest.sourceId.value == owner.flow.selectedBook?.identity?.sourceId }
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
                    } else owner.completeInteractiveVerification(entry.id, packageInfo, browserRouteOwner, saveSession)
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
