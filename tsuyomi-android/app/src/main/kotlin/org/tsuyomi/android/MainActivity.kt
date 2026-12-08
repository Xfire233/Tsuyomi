/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.viewModels
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import java.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.core.display.DisplayController
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayEnvironmentResolver
import org.tsuyomi.core.display.displayRedrawLayer
import org.tsuyomi.core.display.displayGrayscaleLayer
import org.tsuyomi.core.ui.components.TsuyomiNavigation
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.core.ui.components.TsuyomiTopBarAction
import org.tsuyomi.core.ui.components.TsuyomiTopBarTitleMenu
import org.tsuyomi.core.ui.components.TsuyomiOverflowAction
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.layout.TsuyomiWindowSize
import org.tsuyomi.core.ui.theme.TsuyomiBootScreen
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.feature.library.LibrarySelectionDialog
import org.tsuyomi.feature.library.LibrarySelectionKind
import org.tsuyomi.feature.library.LibraryTopBar
import org.tsuyomi.feature.library.LibraryTagsTopBar
import org.tsuyomi.feature.library.SystemLibraryFilter
import org.tsuyomi.feature.library.projectedEntries
import org.tsuyomi.feature.library.libraryNodeRouteTitle
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.core.ui.components.TsuyomiInstantEnter
import org.tsuyomi.core.ui.components.TsuyomiInstantExit
import org.tsuyomi.core.ui.components.TsuyomiNavigationEnter
import org.tsuyomi.core.ui.components.TsuyomiNavigationExit
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.feature.backup.TransferScreen
import org.tsuyomi.feature.book.BookDetailScreen
import org.tsuyomi.feature.book.BookDetailTopBar
import org.tsuyomi.feature.browse.BrowseScreen
import org.tsuyomi.feature.browse.BrowseTopBar
import org.tsuyomi.feature.settings.FeatureIntroductionDialog
import org.tsuyomi.feature.settings.featureIntroductionDefinition
import org.tsuyomi.feature.browse.SourceHomeViewState
import org.tsuyomi.feature.reader.ReaderScreen
import org.tsuyomi.feature.search.SearchAction
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.feature.search.SearchTopBar
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.source.extensionmanager.RemoteOperation
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.UpdateSnapshot

class MainActivity : ComponentActivity() {
    private var updateNavigationSignal by mutableIntStateOf(0)
    private val publicationImports by viewModels<PublicationImportCoordinator> {
        PublicationOwnerFactory(application as TsuyomiApplication)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            TsuyomiApplicationRoot(
                controller = (application as TsuyomiApplication).displayController,
                updateNavigationSignal = updateNavigationSignal,
            )
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: android.content.Intent?) {
        if (intent?.action == UpdateNotificationOpenAction) updateNavigationSignal++
        publicationImports.enqueue(publicationIntentUris(intent))
    }
}




@Composable
internal fun TsuyomiApp(
    environment: DisplayEnvironment,
    controller: DisplayController,
    updateNavigationSignal: Int = 0,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val application = context.applicationContext as TsuyomiApplication
    val rawUpdateSnapshot by produceState<UpdateSnapshot?>(initialValue = null, application.updateCoordinator) {
        application.updateCoordinator.snapshots.collect { value = it }
    }
    val handoverRevision by application.sourceCredentials.handoverChanges.collectAsStateWithLifecycle()
    val readerPreferences by application.readerPreferencesRepository.preferences.collectAsStateWithLifecycle(
        PortableReaderPreferences(flow = "scroll", fontScale = 1.0, lineHeight = 1.5, theme = "paper"),
    )
    val introductionPreferences: org.tsuyomi.core.preferences.FeatureIntroductionPreferences? by
        application.featureIntroductionPreferencesRepository.preferences.collectAsStateWithLifecycle(initialValue = null)
    val presentationPreferences by application.libraryPreferencesRepository.preferences
        .collectAsStateWithLifecycle(initialValue = org.tsuyomi.core.preferences.LibraryPresentationPreferences())
    val transferCoordinator = remember(application) { application.transferCoordinator }
    if (!transferCoordinator.isolationReady) {
        TransferScreen(
            state = transferCoordinator.state,
            onChooseImport = {},
            onConfirmImport = {},
            onCancelImport = {},
            onExport = {},
            onDismissResult = {},
            onRetryRecovery = transferCoordinator::retryRecoveryFromUi,
            onAbortRecovery = transferCoordinator::abortRecoveryFromUi,
            onResetInterfacePreferences = {},
            modifier = Modifier.fillMaxSize(),
        )
        return
    }

    val libraryFlow = rememberLibraryFlowController(
        application.libraryRepository,
        application.libraryPreferencesRepository,
        environment.effectiveProfile.name,
    )
    libraryFlow.configureUpdateAccess(application)
    suspend fun reloadLibrary() {
        libraryFlow.reload(resources.getString(R.string.library_read_failure_safe))
    }

    val navController = rememberNavController()
    val instantNavigation = environment.instantMotion || rememberSystemReducedMotion()
    val publicationFactory = remember(application) { PublicationOwnerFactory(application) }
    val publicationImports: PublicationImportCoordinator = viewModel(factory = publicationFactory)
    val localBook: LocalBookFlow = viewModel(factory = publicationFactory)
    val activityLifecycle = LocalLifecycleOwner.current.lifecycle
    var localRouteResume by remember { mutableIntStateOf(0) }
    DisposableEffect(activityLifecycle, localBook) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> scope.launch(start = CoroutineStart.UNDISPATCHED) { localBook.close(retainRoute = true) }
                Lifecycle.Event.ON_START -> localRouteResume++
                else -> Unit
            }
        }
        activityLifecycle.addObserver(observer)
        onDispose { activityLifecycle.removeObserver(observer) }
    }
    val importRequest = publicationImports.navigationRequest
    LaunchedEffect(importRequest) {
        if (importRequest > 0L) {
            withContext(Dispatchers.Main.immediate) {
                navController.navigate(Routes.LocalBookImport) { launchSingleTop = true }
                publicationImports.consumeNavigation(importRequest)
            }
        }
    }
    fun requestManualUpdate() {
        application.updateScheduler.enqueueManual()
    }
    val updateSnapshot = remember(rawUpdateSnapshot, handoverRevision) {
        rawUpdateSnapshot?.admittedDuringHandover(application)
    }
    val currentUpdateSnapshot = androidx.compose.runtime.rememberUpdatedState(updateSnapshot)
    LaunchedEffect(updateSnapshot) {
        libraryFlow.updateUnresolved(updateSnapshot?.updates.orEmpty(), updateSnapshot?.session)
    }
    val smartUpdateIdentities = remember(updateSnapshot?.updates) {
        updateSnapshot?.updates.orEmpty().mapTo(hashSetOf()) { it.identity }
    }
    LaunchedEffect(smartUpdateIdentities) {
        if (libraryFlow.collections.any { it.kind == CollectionKind.SMART }) reloadLibrary()
    }
    LaunchedEffect(updateNavigationSignal) {
        if (updateNavigationSignal > 0) {
            withContext(Dispatchers.Main.immediate) {
                libraryFlow.selectTab(SystemLibraryFilter.ALL)
                libraryFlow.setUpdateFilter(org.tsuyomi.feature.library.LibraryUpdateFilter.UPDATES_ONLY)
                navController.navigate(Routes.Library) { launchSingleTop = true }
            }
        }
    }
    val currentEntry by navController.currentBackStackEntryAsState()
    val observedRoute = currentEntry?.destination?.route
    val currentRoute = observedRoute ?: navController.currentDestination?.route ?: Routes.Library
    val localPublicationId = currentEntry?.let { entry ->
        remember(entry) {
            entry.savedStateHandle.getStateFlow<String?>(LocalPublicationKey, null)
        }.collectAsStateWithLifecycle().value
    }
    LaunchedEffect(currentEntry, localPublicationId, localBook.routeInvalidationGeneration, localRouteResume) {
        if (!activityLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            localBook.close(retainRoute = true)
            return@LaunchedEffect
        }
        // Revalidate saved root histories before their local Detail/Reader can become visible.
        val entry = currentEntry ?: return@LaunchedEffect
        if (localPublicationId != null) {
            if (!localBook.admitRoute(entry.id, localPublicationId)) {
                withContext(Dispatchers.Main.immediate) {
                    publicationImports.removeDeletedBookActions(localPublicationId)
                    navController.pruneLocalBookRoutes(localPublicationId)
                }
            }
        } else localBook.close()
    }
    val bookPickerOwner = remember(currentEntry) {
        if (currentRoute == Routes.CollectionBookPicker) {
            navController.previousBackStackEntry?.let { collectionRuleDraftOwner(it, context) }
        } else null
    }
    val sourceOwner = rememberSourceRouteOwner(
        application = application,
        navController = navController,
        onLibraryChanged = { scope.launch { reloadLibrary() } },
    )
    val trustedSourcePackages = sourceOwner.installer.trustedInstalledPackages
    val handoverGenerations = remember(trustedSourcePackages, handoverRevision) {
        trustedSourcePackages.associate { it.manifest.sourceId.value to SourceGatewayFactory.ownerGeneration(application, it) }
    }
    val previousHandoverGenerations = remember(sourceOwner) { mutableMapOf<String, String?>() }
    LaunchedEffect(sourceOwner, handoverGenerations) {
        val retired = (handoverGenerations.keys + previousHandoverGenerations.keys).filterTo(linkedSetOf()) { sourceId ->
            handoverGenerations[sourceId] == null ||
                (sourceId in previousHandoverGenerations && handoverGenerations[sourceId] != previousHandoverGenerations[sourceId])
        }
        previousHandoverGenerations.clear()
        previousHandoverGenerations.putAll(handoverGenerations)
        if (retired.isNotEmpty()) {
            trustedSourcePackages.filter { it.manifest.sourceId.value in retired }.forEach(sourceOwner.flow::retireHandoverDisplay)
            libraryFlow.retireSourceDisplay(retired)
            reloadLibrary()
        }
    }
    val sourceTagLabels = remember(trustedSourcePackages) {
        trustedSourcePackages.associate { source ->
            source.manifest.sourceId.value to source.manifest.displayName
        }
    }
    SideEffect { libraryFlow.updateSourceTagLabels(sourceTagLabels) }
    libraryFlow.configureInstalledMirrorRoots(sourceOwner.installer::installedRemoteLibraryRoots)
    val mirrorDestinationAvailability = trustedSourcePackages.associate { packageInfo ->
        packageInfo.manifest.sourceId.value to sourceOwner.remoteDestinationUnavailableReason(packageInfo)?.let {
            application.getString(favoriteWriteUnavailableMessageResource(it))
        }
    }
    SideEffect {
        libraryFlow.updateMirrorDestinationAvailability(mirrorDestinationAvailability,
            application.getString(R.string.remote_destination_source_missing))
    }
    val ownedMirrorProvider = remember<suspend (String) -> org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot?>(sourceOwner, application.libraryRepository) {
        { sourceId ->
            val installed = sourceOwner.installer.trustedInstalledPackages.firstOrNull { it.manifest.sourceId.value == sourceId }
            try {
                installed?.let { pkg -> sourceOwner.flow.remoteMirrorSnapshot(pkg)?.takeIf {
                    sourceOwner.installer.trustedInstalledPackages.any { current -> current.manifest.sourceId == pkg.manifest.sourceId &&
                        current.packageSha256 == pkg.packageSha256 && current.effectiveGrantFingerprint == pkg.effectiveGrantFingerprint }
                } }
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
        }
    }
    SideEffect { libraryFlow.configureSourceMirrorSnapshots(ownedMirrorProvider) }
    val ledgerOwnerProvider = remember<suspend (String) -> String?>(sourceOwner, application) {
        { sourceId ->
            sourceOwner.installer.trustedInstalledPackages.firstOrNull { it.manifest.sourceId.value == sourceId }?.let { installed ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try { SourceGatewayFactory.durableOwner(application, installed) }
                    catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
                }
            }
        }
    }
    SideEffect { libraryFlow.configureSourceReconciliationOwners(ledgerOwnerProvider) }
    var pendingIntroductionId by rememberSaveable { mutableStateOf<String?>(null) }
    val introductionRouteId = when (currentRoute) {
        Routes.LibraryMirror, Routes.LibraryMirrorFolder -> "website-mirror"
        Routes.CollectionRule -> "smart-collection"
        Routes.RemoteLibrary -> "website-writeback"
        Routes.Transfer -> "data-transfer"
        else -> null
    }
    LaunchedEffect(currentRoute, introductionRouteId, introductionPreferences) {
        val preferences = introductionPreferences ?: return@LaunchedEffect
        pendingIntroductionId = introductionRouteId?.takeIf { id ->
            preferences.enabled && "$id:1" !in preferences.seenVersions
        }
    }
    var detailRemoveConfirmationVisible by rememberSaveable { mutableStateOf(false) }
    fun issueDetailCommand(command: SourceDetailRouteOwner.Command) {
        val entry = currentEntry?.takeIf { it.destination.route == Routes.Detail } ?: return
        val handle = entry.savedStateHandle
        handle[SourceDetailRouteOwner.CommandKey] = command.name
        handle[SourceDetailRouteOwner.CommandSequenceKey] =
            (handle.get<Long>(SourceDetailRouteOwner.CommandSequenceKey) ?: 0L) + 1L
    }
    fun issueDetailRequest(key: String) {
        val entry = currentEntry?.takeIf { it.destination.route == Routes.Detail } ?: return
        val handle = entry.savedStateHandle
        handle[key] = (handle.get<Long>(key) ?: 0L) + 1L
    }
    LaunchedEffect(currentRoute) {
        if (currentRoute != Routes.Detail) detailRemoveConfirmationVisible = false
        libraryFlow.setFilterAndSortPanelExpanded(false)
    }
    val activeSourcePackage = sourceOwner.installer.activePackage
    val sourceHomeList = activeSourcePackage?.takeIf { it.hasSourceHomeLayouts }?.let {
        presentationPreferences.sourceHomeList(it.manifest.sourceId.value, environment.effectiveProfile.name)
    } == true
    val credentialGeneration = sourceOwner.credentialGeneration
    // The remote Reader binds its exact media partition itself. Do not replace it from the shell.
    if (currentRoute != Routes.Reader) {
        val coverSourceId = when (currentRoute) {
            Routes.Detail -> sourceOwner.flow.selectedBook?.identity?.sourceId
            Routes.LibraryMirror, Routes.LibraryMirrorFolder -> currentEntry?.arguments?.getString("bindingId")
            else -> activeSourcePackage?.manifest?.sourceId?.value
        }
        val coverSourcePackage = trustedSourcePackages.firstOrNull {
            it.manifest.sourceId.value == coverSourceId && sourceOwner.installer.isSourceEnabled(it.manifest.sourceId.value) &&
                handoverGenerations[it.manifest.sourceId.value] != null
        }
        val mediaSession = coverSourcePackage?.let(sourceOwner.flow::sourceMediaSession)
        val coverHandoverGeneration = coverSourceId?.let(handoverGenerations::get)
        LaunchedEffect(sourceOwner, coverSourcePackage?.packageSha256, credentialGeneration, coverHandoverGeneration,
            mediaSession, sourceOwner.flow.mediaOwnerGeneration, sourceOwner.flow.mediaRetirement) {
            sourceOwner.coverCacheState(coverSourcePackage)
        }
    }
    val libraryMediaSession = trustedSourcePackages.firstNotNullOfOrNull(sourceOwner.flow::sourceMediaSession)
    val libraryCoverProvider = remember<(String) -> LibraryCoverLease?>(
        sourceOwner, trustedSourcePackages, sourceOwner.installer.sourcePolicies,
        sourceOwner.installer.managementRevision, credentialGeneration, handoverGenerations, libraryMediaSession,
        sourceOwner.flow.mediaOwnerGeneration, sourceOwner.flow.mediaRetirement,
    ) {
        val trusted = OfficialRepositoryConfiguration.admission(application)
        val provider: (String) -> LibraryCoverLease? = { sourceId ->
            val packageInfo = sourceOwner.installer.trustedInstalledPackages.firstOrNull {
                it.manifest.sourceId.value == sourceId && sourceOwner.installer.isSourceEnabled(sourceId)
            }
            if (packageInfo == null) null else {
                var cache: SourceCoverCache? = null
                var acquired = false
                try {
                    val storageRevision = SourceGatewayFactory.credentialStorageRevision(application, packageInfo)
                    val created = SourceCoverCache(
                        application,
                        isPackageTrusted = { candidate ->
                            trusted(candidate) && sourceOwner.installer.isSourceEnabled(sourceId) &&
                                sourceOwner.installer.trustedInstalledPackages.any {
                                    it.manifest.sourceId == candidate.manifest.sourceId &&
                                        it.packageSha256 == candidate.packageSha256 &&
                                        it.effectiveGrantFingerprint == candidate.effectiveGrantFingerprint
                                } && try {
                                    SourceGatewayFactory.canUseOwner(application, candidate) &&
                                        SourceGatewayFactory.credentialStorageRevision(application, candidate) == storageRevision
                                } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                                    false
                                }
                        },
                        credentialAuthority = SourceSearchStore.digest(
                            "${SourceGatewayFactory.searchCredentialAuthority(application, packageInfo)}\u0000$storageRevision"),
                        sourceSession = sourceOwner.flow::sourceMediaSession,
                        sourceLease = sourceOwner.flow::sourceMediaLease,
                        sourceCurrent = sourceOwner.flow::sourceMediaCurrent,
                    )
                    cache = created
                    LibraryCoverLease(created.resolve(packageInfo, ownerGeneration = sourceOwner.flow.mediaOwnerGeneration,
                        retirement = sourceOwner.flow.mediaRetirement), created::clear).also { acquired = true }
                } catch (_: org.tsuyomi.core.security.CredentialStorageException) {
                    null
                } finally {
                    if (!acquired) cache?.clear()
                }
            }
        }
        provider
    }
    val libraryPublicationGeneration = publicationImports.catalogGeneration + localBook.catalogGeneration
    DisposableEffect(libraryFlow, libraryCoverProvider, activityLifecycle, libraryPublicationGeneration) {
        fun configure() = libraryFlow.configureCoverRepositories(
            provider = libraryCoverProvider,
            scope = scope,
            localPublications = application.localPublications,
            publicationGeneration = libraryPublicationGeneration,
        )
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> configure()
                Lifecycle.Event.ON_STOP -> libraryFlow.closeCoverRepositories()
                else -> Unit
            }
        }
        activityLifecycle.addObserver(observer)
        if (activityLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) configure()
        onDispose {
            activityLifecycle.removeObserver(observer)
            libraryFlow.closeCoverRepositories()
        }
    }
    LaunchedEffect(activeSourcePackage?.packageSha256, publicationImports.catalogGeneration, localBook.catalogGeneration) {
        reloadLibrary()
    }
    BackHandler(
        enabled = currentRoute in setOf(
            Routes.Library,
            Routes.LibrarySystem,
            Routes.LibraryCollection,
            Routes.LibraryTagBooks,
        ) && libraryFlow.state.selectionKind != null,
    ) {
        libraryFlow.clearSelection()
    }
    BackHandler(
        enabled = currentRoute == Routes.Library &&
            libraryFlow.state.selectionKind == null &&
            libraryFlow.state.filter != SystemLibraryFilter.ALL,
    ) {
        scope.launch {
            libraryFlow.selectTab(SystemLibraryFilter.ALL)
        }
    }

    val appNavigationItems = navigationItems()
    val sourceHomeContent = sourceOwner.flow.homeState as? SourceHomeViewState.Content
    val sourceHomeSourceName = activeSourcePackage?.manifest?.displayName.orEmpty()
    val sourceHomeSources = sourceOwner.installer.executableInstalledPackages
    var sourceSwitchUnavailable by remember(currentRoute) { mutableStateOf(false) }
    val settingsDependencies = remember(environment, controller, transferCoordinator, readerPreferences, application) {
        SettingsRouteDependencies(
            environment = environment,
            displayController = controller,
            transferCoordinator = transferCoordinator,
            readerPreferences = readerPreferences,
            application = application,
        )
    }

    val metadataRemediation = sourceOwner.flow.modern
    if (metadataRemediation.cookieMetadataPromptVisible && metadataRemediation.cookieMetadataRequiredPackage != null) {
        val unsupported = metadataRemediation.cookieMetadataProviderUnsupported
        val readPreview = unsupported && sourceOwner.cookieReadPreviewAvailable()
        TsuyomiDialog(
            onDismissRequest = metadataRemediation::dismissCookieMetadataPrompt,
            title = stringResource(R.string.cookie_metadata_title),
            text = stringResource(when {
                readPreview -> R.string.cookie_read_preview_instructions
                unsupported -> R.string.cookie_metadata_provider_unsupported
                else -> R.string.cookie_metadata_required
            }),
            confirmLabel = stringResource(when {
                readPreview -> R.string.cookie_read_preview
                unsupported -> R.string.title_verification
                else -> R.string.cookie_metadata_complete
            }),
            dismissLabel = stringResource(R.string.modern_source_cancel),
            onConfirm = {
                if (unsupported) sourceOwner.navigateToCookieReadPreviewOrLogin()
                else sourceOwner.navigateToCookieMetadataCompletion()
            },
        )
    }

    if (detailRemoveConfirmationVisible) {
        TsuyomiDialog(
            onDismissRequest = { detailRemoveConfirmationVisible = false },
            title = stringResource(R.string.detail_remove_confirm_title),
            text = stringResource(R.string.detail_remove_confirm_message),
            confirmLabel = stringResource(R.string.detail_remove_confirm_action),
            dismissLabel = stringResource(R.string.detail_remove_cancel),
            destructive = true,
            onConfirm = {
                detailRemoveConfirmationVisible = false
                issueDetailCommand(SourceDetailRouteOwner.Command.REMOVE_FROM_LIBRARY)
            },
        )
    }
    pendingIntroductionId?.let { id ->
        featureIntroductionDefinition(id)?.let { introduction ->
            FeatureIntroductionDialog(
                introduction = introduction,
                onAcknowledged = {
                    pendingIntroductionId = null
                    scope.launch {
                        application.featureIntroductionPreferencesRepository.markSeen(
                            introduction.id,
                            introduction.version,
                        )
                    }
                },
                onDismiss = { pendingIntroductionId = null },
            )
        }
    }
    val libraryChrome: @Composable (String, androidx.navigation.NavBackStackEntry, org.tsuyomi.feature.library.LibraryUiState?) -> Unit = { chromeRoute, chromeEntry, routeState ->
        val chromeTitle = if (chromeRoute == Routes.LibraryCollection || chromeRoute == Routes.LibrarySystem) {
            libraryNodeRouteTitle(
                filterName = chromeEntry.arguments?.getString("filter"),
                collectionId = chromeEntry.arguments?.getString("collectionId"),
                collections = libraryFlow.collections,
            ) ?: routeTitle(chromeRoute)
        } else routeTitle(chromeRoute)
        val chromeState = routeState ?: if (chromeRoute == Routes.Library) libraryFlow.rootScreenState()
            else libraryFlow.state
        LibraryTopBar(
            title = chromeTitle,
            bookCount = chromeState.projectedEntries().size,
            layout = chromeState.layout,
            sortMode = chromeState.sortMode,
            sortDescending = chromeState.sortDescending,
            root = chromeRoute == Routes.Library && chromeState.filter == SystemLibraryFilter.ALL,
            refreshing = if (
                chromeRoute == Routes.Library && chromeState.filter == SystemLibraryFilter.ALL
            ) {
                chromeState.updateSession?.state in setOf(
                    org.tsuyomi.shared.librarydomain.UpdateSessionStates.QUEUED,
                    org.tsuyomi.shared.librarydomain.UpdateSessionStates.RUNNING,
                )
            } else {
                chromeState.refreshing
            },
            updateFilter = chromeState.updateFilter,
            filterSortPanelExpanded = libraryFlow.filterSortPanelExpanded,
            onFilterSortPanelExpandedChange = libraryFlow::setFilterAndSortPanelExpanded,
            onSetUpdateFilter = { filter -> scope.launch { libraryFlow.setUpdateFilter(filter) } },
            onNavigateUp = if (chromeRoute == Routes.Library) null else ({ navController.navigateUp() }),
            onSearch = { navController.navigate(Routes.LibrarySearch) },
            onCycleLayout = { scope.launch { libraryFlow.cycleLayout() } },
            onCheckUpdates = ::requestManualUpdate,
            onRefresh = { scope.launch { reloadLibrary() } },
            onOpenUpdateSettings = { navController.navigate(Routes.UpdateSettings) },
            onSelectSort = { mode -> scope.launch { libraryFlow.selectSort(mode) } },
            onSelectSortDirection = { descending -> scope.launch {
                libraryFlow.selectSortDirection(descending)
            } },
            onTags = { navController.navigate(Routes.LibraryTags) },
            onCreateCollection = { navController.navigate(Routes.NewCollection) },
            onImportLocalBook = publicationImports::show,
            collectionPage = chromeRoute == Routes.LibraryCollection,
            smartCollection = chromeRoute == Routes.LibraryCollection && libraryFlow.collections.any {
                it.collectionId == chromeEntry.arguments?.getString("collectionId") &&
                    it.kind == org.tsuyomi.shared.librarydomain.CollectionKind.SMART
            },
            onEditRule = {
                chromeEntry.arguments?.getString("collectionId")?.let { id ->
                    navController.navigate(Routes.collectionRule(id))
                }
            },
            onDeleteCollection = {
                chromeEntry.arguments?.getString("collectionId")?.let { id ->
                    scope.launch {
                        libraryFlow.requestCollectionDeletion(
                            setOf(id),
                            resources.getString(R.string.collection_delete_failed),
                        )
                    }
                }
            },
            selectionKind = chromeState.selectionKind,
            selectedCount = if (chromeRoute == Routes.CollectionBookPicker) {
                bookPickerOwner?.draft?.selectedBooks?.size ?: 0
            } else chromeState.selectedBookIds.size + chromeState.selectedCollectionIds.size,
            allVisibleSelected = when (chromeState.selectionKind) {
                LibrarySelectionKind.BOOK -> chromeState.projectedEntries().let { visible ->
                    visible.isNotEmpty() && chromeState.selectedBookIds.containsAll(
                        visible.map { it.book.identity },
                    )
                }
                LibrarySelectionKind.COLLECTION -> libraryFlow.visibleCollectionIds().let { visible ->
                    visible.isNotEmpty() && chromeState.selectedCollectionIds.containsAll(visible)
                }
                null -> false
            },
            onClearSelection = libraryFlow::clearSelection,
            onToggleAllSelection = libraryFlow::toggleAllVisibleSelection,
            onCreateCollectionFromSelection = {
                libraryFlow.requestSelectionDialog(LibrarySelectionDialog.CREATE_COLLECTION)
            },
            onAddSelectionToCollection = {
                libraryFlow.requestSelectionDialog(LibrarySelectionDialog.ADD_TO_COLLECTION)
            },
            onRemoveSelection = {
                if (libraryFlow.state.selectionKind == LibrarySelectionKind.COLLECTION) {
                    scope.launch {
                        libraryFlow.requestCollectionDeletion(
                            libraryFlow.state.selectedCollectionIds,
                            resources.getString(R.string.collection_delete_failed),
                        )
                    }
                } else {
                    libraryFlow.requestSelectionDialog(LibrarySelectionDialog.CONFIRM_REMOVE)
                }
            },
            pickingBooks = chromeRoute == Routes.CollectionBookPicker,
            onCompleteBookPick = {
                bookPickerOwner?.edit { it.copy(booksBeforePick = emptySet()) }
                navController.navigateUp()
            },
            onCancelBookPick = {
                bookPickerOwner?.edit { it.copy(
                    selectedBooks = it.booksBeforePick,
                    booksBeforePick = emptySet(),
                ) }
                navController.navigateUp()
            },
        )
    }
    val detailChrome: @Composable (SourceDetailRouteOwner, VerifiedHxpPackage?, NavBackStackEntry, Boolean?, TsuyomiOverflowAction?) -> Unit = { detail, routePackage, entry, detailBookInRemoteLibrary, refreshWebsiteFavorites ->
        val selectedPackage = routePackage?.takeIf { packageInfo ->
            sourceOwner.installer.trustedInstalledPackages.any {
                it.manifest.sourceId == packageInfo.manifest.sourceId &&
                    it.packageSha256 == packageInfo.packageSha256 &&
                    it.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint
            }
        }
        val detailContent = (detail.state as? org.tsuyomi.feature.book.SourceBookState.Content)?.value
            ?.takeIf {
                navController.currentBackStackEntry === entry &&
                    it.summary.identity == detail.selectedBook?.identity &&
                    it.summary.identity.sourceId == selectedPackage?.manifest?.sourceId?.value &&
                    it.summary.identity.sourceId == entry.savedStateHandle.get<String>(DetailSourceIdKey) &&
                    entry.savedStateHandle.get<String>(DetailPackageShaKey)?.let { sha ->
                        sha == selectedPackage?.packageSha256
                    } != false
            }
        val selectedBook = detailContent?.summary
        val selectedDirectory = (detail.directoryState as? org.tsuyomi.feature.book.SourceBookState.Content)?.value
            ?.takeIf { it.bookIdentity == selectedBook?.identity }
        val directoryAvailable = detailContent?.directoryAvailable == true && selectedDirectory != null
        val sameRouteSource = selectedBook != null &&
            selectedPackage?.manifest?.sourceId?.value == selectedBook.identity.sourceId
        val remotePolicies = selectedPackage?.manifest?.capabilities?.remoteLibrary?.policies
        val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
        val websiteUrl = detailContent?.summary?.canonicalUrl?.takeIf { value ->
            val uri = runCatching { java.net.URI(value) }.getOrNull()
            uri?.scheme == "https" && uri.userInfo == null && selectedPackage?.manifest?.capabilities?.network?.origins
                ?.any { it.canonical == "https://${uri.host}${if (uri.port in 1..65535 && uri.port != 443) ":${uri.port}" else ""}" } == true
        }
        val backDispatcher = checkNotNull(
            androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current,
        ).onBackPressedDispatcher
        BookDetailTopBar(
            title = stringResource(R.string.title_book_detail),
            inLibrary = selectedBook != null && sourceOwner.flow.remoteLibrary.selectedLibraryEntry
                ?.takeIf { it.book.identity == selectedBook.identity }?.localMembership == true,
            onNavigateUp = { backDispatcher.onBackPressed() },
            onCacheDetail = { issueDetailCommand(SourceDetailRouteOwner.Command.CACHE_DETAIL) },
            onRefresh = { issueDetailCommand(SourceDetailRouteOwner.Command.REFRESH_DETAIL) },
            onRemoveFromLibrary = { detailRemoveConfirmationVisible = true },
            remoteRemoveAvailable = detailBookInRemoteLibrary == true && sameRouteSource && selectedPackage?.let { packageInfo ->
                if (packageInfo.sourcePolicy != null) sourceOwner.flow.modern.favoriteWriteUnavailableReason(packageInfo, false) == null
                else remotePolicies?.containsKey(RemoteOperation.REMOVE) == true
            } == true,
            remoteMoveAvailable = detailBookInRemoteLibrary == true && sameRouteSource && selectedPackage?.sourcePolicy == null &&
                selectedBook?.identity?.sourceId?.let(libraryFlow::isWebsiteGroupingEnabled) == true &&
                remotePolicies?.containsKey(RemoteOperation.MOVE) == true,
            onRemoveFromRemote = {
                if (selectedPackage?.sourcePolicy != null && selectedBook != null) {
                    val options = sourceOwner.installer.sourcePolicies[selectedBook.identity.sourceId]
                    val lease = options?.let { sourceOwner.flow.modern.captureFavoriteAction(selectedPackage, selectedBook, false, it) }
                    if (lease != null) {
                        sourceOwner.flow.rememberFavoriteAction(lease)
                        issueDetailRequest(RemoteRemoveRequestKey)
                    }
                } else issueDetailRequest(RemoteRemoveRequestKey)
            },
            onMoveRemote = { issueDetailRequest(RemoteMoveRequestKey) },
            updateChecksExcluded = selectedBook?.identity in updateSnapshot?.excludedBooks.orEmpty(),
            onToggleUpdateChecksExcluded = {
                selectedBook?.identity?.let { identity ->
                    scope.launch {
                        application.updateCoordinator.excludeBook(
                            identity,
                            identity !in updateSnapshot?.excludedBooks.orEmpty(),
                        )
                    }
                }
            },
            directoryAvailable = directoryAvailable,
            cacheAvailable = directoryAvailable && selectedDirectory?.chapters?.isNotEmpty() == true,
            onOpenWebsite = websiteUrl?.let { url -> { uriHandler.openUri(url) } },
            refreshWebsiteFavorites = refreshWebsiteFavorites.takeIf { sameRouteSource },
        )
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val windowSize = TsuyomiWindowSize(
            widthDp = maxWidth.value.toInt(),
            heightDp = maxHeight.value.toInt(),
        )
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .displayRedrawLayer()
                .displayGrayscaleLayer(),
            color = MaterialTheme.colorScheme.background,
        ) {
            CompositionLocalProvider(
                LocalDestinationScaffold provides DestinationScaffold(
                    windowSize = windowSize,
                    instantNavigation = instantNavigation,
                    topBar = { chromeRoute, chromeEntry ->
                    val routeOwnsAppBar = destinationOwnsAppBar(chromeRoute)
                    if (routeOwnsAppBar || chromeRoute in setOf(Routes.Library, Routes.LibraryCollection)) {
                        // These destinations own their chrome and content in one NavHost layer.
                    } else if (chromeRoute == Routes.LibraryTags) {
                        LibraryTagsTopBar(
                            title = routeTitle(chromeRoute),
                            layout = libraryFlow.tagLayout,
                            onNavigateUp = navController::navigateUp,
                            onCycleLayout = libraryFlow::toggleTagLayout,
                        )
                    } else if (chromeRoute in setOf(
                        Routes.LibrarySystem,
                        Routes.LibraryTagBooks,
                        Routes.CollectionBookPicker,
                    )) {
                        libraryChrome(chromeRoute, chromeEntry, null)
                    } else if (chromeRoute == Routes.Browse) {
                        BrowseTopBar(
                            installedSourceCount = sourceOwner.installer.installedPackages.size,
                            onSearch = { navController.navigate(Routes.Search) },
                            onImport = sourceOwner::requestImport,
                            onRefreshSources = { scope.launch { sourceOwner.refreshInstalledSources() } },
                        )
                    } else if (chromeRoute == Routes.SourceHome) {
                        TsuyomiTopBar(
                            title = sourceOwner.flow.modern.home?.title?.takeIf(String::isNotBlank) ?: sourceHomeContent?.title?.takeIf(String::isNotBlank)
                                ?: sourceHomeSourceName.ifBlank { stringResource(R.string.title_source_home_standard_fallback) },
                            subtitle = if (sourceSwitchUnavailable) {
                                stringResource(R.string.source_home_switch_unavailable)
                            } else {
                                null
                            },
                            titleMenu = sourceHomeSources.takeIf { it.size > 1 }?.let { sources ->
                                TsuyomiTopBarTitleMenu(
                                    contentDescription = stringResource(R.string.source_home_switch_sources),
                                    panelTitle = stringResource(R.string.source_home_switch_sources_title),
                                    testTag = "source-home-switcher",
                                    actions = sources.map { source ->
                                        TsuyomiOverflowAction(
                                            label = if (source.hasSourceHome) {
                                                source.manifest.displayName
                                            } else {
                                                stringResource(
                                                    R.string.source_home_switch_search_only,
                                                    source.manifest.displayName,
                                                )
                                            },
                                            selected = source.manifest.sourceId == activeSourcePackage?.manifest?.sourceId,
                                            onClick = {
                                                scope.launch(Dispatchers.Main.immediate) {
                                                    sourceSwitchUnavailable = sourceOwner.switchSourceHome(
                                                        source.manifest.sourceId.value,
                                                    ) == SourceHomeSwitchResult.UNAVAILABLE
                                                }
                                            },
                                        )
                                    },
                                )
                            },
                            onNavigateUp = {
                                if (!sourceOwner.navigateBackFromHomeFeature()) navController.navigateUp()
                            },
                            actions = buildList {
                                add(
                                    TsuyomiTopBarAction(
                                        icon = TsuyomiIcons.Search,
                                        label = stringResource(R.string.title_source_home_search),
                                        onClick = { scope.launch(Dispatchers.Main.immediate) { sourceOwner.openInstalledSource() } },
                                    ),
                                )
                                activeSourcePackage?.takeIf { it.hasSourceHomeLayouts }?.let { source ->
                                    val currentLayout = stringResource(if (sourceHomeList) R.string.source_home_layout_list else R.string.source_home_layout_grid)
                                    val destinationLayout = stringResource(if (sourceHomeList) R.string.source_home_layout_grid else R.string.source_home_layout_list)
                                    val profile = environment.effectiveProfile.name
                                    add(TsuyomiTopBarAction(
                                        icon = if (sourceHomeList) TsuyomiIcons.List else TsuyomiIcons.Grid,
                                        label = stringResource(R.string.source_home_switch_layout, destinationLayout),
                                        stateDescription = stringResource(R.string.source_home_current_layout, currentLayout),
                                        testTag = "source-home-layout",
                                        onClick = {
                                            scope.launch {
                                                application.libraryPreferencesRepository.updateSourceHomeList(
                                                    source.manifest.sourceId.value, profile, !sourceHomeList,
                                                )
                                            }
                                        },
                                    ))
                                }
                            },
                            overflow = buildList {
                                if (activeSourcePackage?.let { sourceOwner.installer.isSourceEnabled(it.manifest.sourceId.value) } == true && "source-account:read" in activeSourcePackage?.effectiveCapabilities.orEmpty()) {
                                    add(TsuyomiOverflowAction(label = stringResource(R.string.modern_source_account), onClick = { navController.navigate(Routes.SourceAccount) }))
                                }
                                if (activeSourcePackage?.let { sourceOwner.installer.isSourceEnabled(it.manifest.sourceId.value) } == true && "source-history:read" in activeSourcePackage?.effectiveCapabilities.orEmpty()) {
                                    add(TsuyomiOverflowAction(label = stringResource(R.string.modern_source_history), onClick = { navController.navigate(Routes.SourceHistory) }))
                                }
                                if (sourceOwner.remoteLibraryAvailable) {
                                    add(
                                        TsuyomiOverflowAction(
                                            label = stringResource(R.string.title_source_home_remote_library),
                                            icon = TsuyomiIcons.Bookmark,
                                            onClick = { scope.launch(Dispatchers.Main.immediate) { sourceOwner.openRemoteLibrary() } },
                                        ),
                                    )
                                }
                                if (activeSourcePackage?.manifest?.capabilities?.webLogin?.enabled == true) {
                                    add(
                                        TsuyomiOverflowAction(
                                            label = stringResource(R.string.title_source_home_verification),
                                            icon = TsuyomiIcons.Verify,
                                            onClick = sourceOwner::navigateToVerification,
                                        ),
                                    )
                                }
                                add(
                                    TsuyomiOverflowAction(
                                        label = stringResource(R.string.title_source_home_refresh),
                                        icon = TsuyomiIcons.Refresh,
                                        onClick = { scope.launch { sourceOwner.refreshSourceHome() } },
                                    ),
                                )
                            },
                        )
                    } else if (chromeRoute == Routes.Search) {
                        val search = rememberSourceSearchRouteOwner(chromeEntry, sourceOwner)
                        val layout by search.layout.collectAsStateWithLifecycle()
                        val state = search.uiState
                        SearchTopBar(
                            layout = layout,
                            loadedCount = state.items.size,
                            sort = state.sort,
                            onCycleLayout = {
                                chromeEntry.lifecycleScope.launch(Dispatchers.Main.immediate) {
                                    search.handle(SearchAction.SetLayout(search.layout.value.next()))
                                }
                            },
                            onSelectSort = { sort ->
                                chromeEntry.lifecycleScope.launch(Dispatchers.Main.immediate) {
                                    search.handle(SearchAction.SetSort(sort))
                                }
                            },
                            onNavigateUp = { navController.navigateUp() },
                        )
                    } else {
                        TsuyomiTopBar(
                            title = routeTitle(chromeRoute),
                            onNavigateUp = if (chromeRoute in setOf(Routes.Library, Routes.Browse, Routes.More)) null else ({
                                if (chromeRoute == Routes.NewCollection || chromeRoute == Routes.CollectionRule) {
                                    chromeEntry.savedStateHandle["collection.rule.up"] = true
                                } else {
                                    navController.navigateUp()
                                }
                            }),
                        )
                    }
                },
                    navigation = { chromeRoute, chromeEntry, layout ->
                    if (destinationShowsPrimaryNavigation(chromeRoute, layout)) {
                        TsuyomiNavigation(
                            layout = layout,
                            items = appNavigationItems,
                            selectedRoute = chromeEntry.savedStateHandle.get<String>(BookCallerRootKey)
                                ?: rootRouteFor(chromeRoute),
                            onSelect = { item ->
                                if (item.route == Routes.Library) {
                                    scope.launch(Dispatchers.Main.immediate) {
                                        libraryFlow.selectTab(SystemLibraryFilter.ALL)
                                        navController.selectRoot(item.route)
                                    }
                                } else {
                                    navController.selectRoot(item.route)
                                }
                            }
                        )
                    }
                },
                ),
            ) {
                NavHost(
                    navController = navController,
                    startDestination = Routes.Library,
                    modifier = Modifier.fillMaxSize(),
                    enterTransition = {
                        if (instantNavigation) TsuyomiInstantEnter else TsuyomiNavigationEnter
                    },
                    exitTransition = {
                        if (instantNavigation) TsuyomiInstantExit else TsuyomiNavigationExit
                    },
                ) {
                    libraryRoutes(
                        navController = navController,
                        controller = libraryFlow,
                        chrome = libraryChrome,
                        coverState = { entry -> libraryFlow.coverState(entry) },
                        openBookDetail = { entry ->
                            val local = entry.book.identity as? org.tsuyomi.shared.model.BookIdentity.Local
                            if (local != null) { navController.openLocalBook(local.publicationId); true }
                            else sourceOwner.openLibraryDetail(entry)
                        },
                        resumeReading = { entry ->
                            val local = entry.book.identity as? org.tsuyomi.shared.model.BookIdentity.Local
                            if (local != null) { navController.openLocalBook(local.publicationId, reader = true); true }
                            else sourceOwner.resumeReading(entry)
                        },
                        onCoverVisibility = libraryFlow::setCoverVisible,
                        prepareRemoteDestination = { entry, destination ->
                            val open = sourceOwner.prepareRemoteDestination(entry, destination)
                            suspend { open()?.let { application.getString(favoriteWriteUnavailableMessageResource(it)) } }
                        },
                        onManualUpdate = { application.updateScheduler.enqueueManual() },
                        onCancelUpdate = { scope.launch { application.updateScheduler.cancel() } },
                        onOpenUpdateSettings = { navController.navigate(Routes.UpdateSettings) },
                        onIgnoreUpdate = application.updateCoordinator::ignore,
                        onUndoUpdate = application.updateCoordinator::undo,
                    )
                    updateSettingsRoute(application, libraryFlow) { currentUpdateSnapshot.value }
                    sourceRoutes(
                        navController = navController,
                        owner = sourceOwner,
                        libraryFlow = libraryFlow,
                        sourceHomeList = sourceHomeList,
                        readerPreferences = readerPreferences,
                        localBook = localBook,
                        publicationImports = publicationImports,
                        onReaderPreferencesChanged = { updated ->
                            scope.launch { context.withImportMutationFeedback { application.readerPreferencesRepository.update(updated) } }
                        },
                        onRequestRemoveFromLibrary = { detailRemoveConfirmationVisible = true },
                        detailChrome = detailChrome,
                        onExactChapterCompleted = { identity, chapterId, current ->
                            val authority = application.updateReadAuthority(identity.sourceId)
                            if (authority != null && current()) {
                                application.updateCoordinator.reconcileCompleted(identity, setOf(chapterId), authority, current)
                            }
                        },
                    )
                    settingsRoutes(
                        navController = navController,
                        dependencies = settingsDependencies,
                        onImportConfirmed = { reloadLibrary() },
                    )
                    appDestination(Routes.LocalBookImport) {
                        PublicationImportRoute(publicationImports, navController)
                    }
                }
            }
        }
    }
}
