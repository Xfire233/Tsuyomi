/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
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
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.lifecycle.repeatOnLifecycle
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
import kotlinx.coroutines.CoroutineScope
import org.tsuyomi.core.database.libraryMirrorSummary
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.ui.unit.dp
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.core.display.DisplayController
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayEnvironmentResolver
import org.tsuyomi.core.display.displayRedrawLayer
import org.tsuyomi.core.display.displayGrayscaleLayer
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.components.TsuyomiNavigation
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.core.ui.components.TsuyomiTopBarAction
import org.tsuyomi.core.ui.components.TsuyomiTopBarTitleMenu
import org.tsuyomi.core.ui.components.TsuyomiOverflowAction
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.layout.TsuyomiNavigationLayout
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
import org.tsuyomi.feature.library.libraryTagRouteHeader
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.core.ui.components.TsuyomiInstantEnter
import org.tsuyomi.core.ui.components.TsuyomiInstantExit
import org.tsuyomi.core.ui.components.TsuyomiNavigationEnter
import org.tsuyomi.core.ui.components.TsuyomiNavigationExit
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.feature.backup.TransferScreen
import org.tsuyomi.feature.backup.TransferUiState
import org.tsuyomi.feature.book.BookDetailScreen
import org.tsuyomi.feature.book.BookDetailTopBar
import org.tsuyomi.feature.browse.BrowseScreen
import org.tsuyomi.feature.browse.BrowseTopBar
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
    internal var freshLibraryLaunch = false
        private set
    private var updateNavigationSignal by mutableIntStateOf(0)
    private val publicationImports by viewModels<PublicationImportCoordinator> {
        PublicationOwnerFactory(application as TsuyomiApplication)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as TsuyomiApplication
        val controller = app.displayController
        // Start the one display subscription at START, seeded by pre-warmed initial preferences.
        var displayPreferences by mutableStateOf(app.initialDisplayPreferences)
        var windowInsetsReady by mutableStateOf(window.decorView.rootWindowInsets != null)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.preferences.collect {
                    app.initialDisplayPreferences = it
                    displayPreferences = it
                }
            }
        }
        freshLibraryLaunch = savedInstanceState == null &&
            (intent?.action == null || intent?.action == android.content.Intent.ACTION_MAIN) &&
            intent?.data == null && intent?.extras?.isEmpty != false
        if (savedInstanceState == null) handleIntent(intent)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { view, insets ->
            windowInsetsReady = true
            androidx.core.view.ViewCompat.onApplyWindowInsets(view, insets)
        }
        androidx.core.view.ViewCompat.requestApplyInsets(window.decorView)
        setContent {
            TsuyomiApplicationRoot(
                controller = controller,
                currentPreferences = displayPreferences,
                updateNavigationSignal = updateNavigationSignal,
                insetsReady = windowInsetsReady,
            )
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        freshLibraryLaunch = false
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: android.content.Intent?) {
        if (intent?.action == UpdateNotificationOpenAction) updateNavigationSignal++
        val uris = publicationIntentUris(intent)
        if (uris.isNotEmpty()) publicationImports.enqueue(uris)
    }
}




@Composable
internal fun TsuyomiApp(
    environment: DisplayEnvironment,
    controller: DisplayController,
    updateNavigationSignal: Int = 0,
    insetsReady: Boolean = true,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val application = context.applicationContext as TsuyomiApplication
    var insetsTimedOut by remember { mutableStateOf(false) }
    LaunchedEffect(insetsReady) {
        if (!insetsReady) {
            kotlinx.coroutines.delay(150L)
            insetsTimedOut = true
        }
    }
    val effectiveInsetsReady = insetsReady || insetsTimedOut
    val transferCoordinator = remember(application) { application.transferCoordinator }
    // Ensure Compose attaches WindowInsetsHolder during Frame 1 (BootLoading) so the first shelf frame uses final system bar insets.
    WindowInsets.systemBars
    if (!effectiveInsetsReady || !transferCoordinator.isolationReady) {
        // Before journal discovery completes, Idle is not an interactive backup destination.
        val transferState = transferCoordinator.state
        if (transferState == TransferUiState.Idle) {
            BootLoading()
            return
        }
        TransferScreen(
            state = transferState,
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
    val currentUpdateSnapshot = remember(application) { mutableStateOf<UpdateSnapshot?>(null) }
    val handoverRevision by application.sourceCredentials.handoverChanges.collectAsStateWithLifecycle()
    val initialReaderPreferences = remember(application) {
        application.readerPreferencesRepository.latestValuesOrDefault()
    }
    val readerPreferences by application.readerPreferencesRepository.preferences.collectAsStateWithLifecycle(
        initialReaderPreferences,
    )

    val startupSeed = remember(application, environment.effectiveProfile.name) {
        application.startupSeedOwner.claim()?.takeIf { transferCoordinator.state == TransferUiState.Idle }
    }
    val libraryFlow = rememberLibraryFlowController(
        application.libraryRepository,
        application.libraryPreferencesRepository,
        environment.effectiveProfile.name,
        initialSeed = startupSeed?.initial,
        startupSeedDeferred = startupSeed?.pending,
    )
    libraryFlow.configureUpdateAccess(application)

    suspend fun reloadLibrary() {
        libraryFlow.reload(resources.getString(R.string.library_read_failure_safe))
    }

    val navController = rememberNavController()
    val hostView = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(hostView, navController) {
        androidx.navigation.Navigation.setViewNavController(hostView, navController)
        onDispose { androidx.navigation.Navigation.setViewNavController(hostView, null) }
    }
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
                    libraryFlow.bookChanged(org.tsuyomi.shared.model.BookIdentity.Local(localPublicationId), ShelfChange.Delete)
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
        onLibraryChanged = { withContext(Dispatchers.Main.immediate) { libraryFlow.invalidate() } },
    )
    sourceOwner.RecoverSearchOnlyHome()
    val installer = sourceOwner.installer
    DisposableEffect(localBook, sourceOwner, libraryFlow) {
        localBook.onShelfChange = libraryFlow::bookChanged
        sourceOwner.flow.remoteLibrary.onShelfChange = libraryFlow::bookChanged
        sourceOwner.flow.remoteLibrary.onMirrorPublished = libraryFlow::mirrorPublished
        sourceOwner.flow.modern.onMirrorPublished = libraryFlow::mirrorPublished
        sourceOwner.flow.modern.onShelfChange = libraryFlow::bookChanged
        onDispose {
            localBook.onShelfChange = null
            sourceOwner.flow.remoteLibrary.onShelfChange = null
            sourceOwner.flow.remoteLibrary.onMirrorPublished = null
            sourceOwner.flow.modern.onMirrorPublished = null
            sourceOwner.flow.modern.onShelfChange = null
        }
    }
    SideEffect {
        libraryFlow.retireSourceOpening = sourceOwner::retireLibraryOpening
        libraryFlow.retireSourceOpeningForSources = sourceOwner::retireLibraryOpeningForSources
    }
    val needsSourceList = currentRoute in LibraryProjectionRoutes && currentRoute != Routes.Detail &&
        currentRoute != Routes.LibraryMirror && currentRoute != Routes.LibraryMirrorFolder
    val trustedSourcePackages = remember(needsSourceList, installer.installedPackages, installer.managementRevision, handoverRevision) {
        if (needsSourceList) installer.trustedInstalledPackages else emptyList()
    }
    val targetPackage = sourceOwner.flow.operationPackage
    val handoverGenerations = remember(needsSourceList, trustedSourcePackages, targetPackage, handoverRevision, installer.sourcePolicies, installer.managementRevision) {
        val watched = if (needsSourceList) trustedSourcePackages else listOfNotNull(targetPackage?.takeIf(installer::isCurrentInstallation))
        watched.associate { pkg ->
            val id = pkg.manifest.sourceId.value
            id to if (installer.isSourceEnabled(id)) SourceGatewayFactory.ownerGeneration(application, pkg) else null
        }
    }
    val previousHandoverGenerations = remember(sourceOwner) { mutableMapOf<String, String?>() }
    val completeInventory = needsSourceList && installer.installedLoaded
    SideEffect {
        val watched = if (completeInventory) handoverGenerations.keys + previousHandoverGenerations.keys
            else if (needsSourceList) handoverGenerations.keys
            else setOfNotNull(targetPackage?.manifest?.sourceId?.value)
        val retired = watched.filterTo(linkedSetOf()) { sourceId ->
            sourceId in previousHandoverGenerations && (sourceId !in handoverGenerations ||
                handoverGenerations[sourceId] != previousHandoverGenerations[sourceId])
        }
        if (completeInventory) previousHandoverGenerations.clear()
        else retired.forEach { previousHandoverGenerations.remove(it) }
        previousHandoverGenerations.putAll(handoverGenerations)
        if (retired.isNotEmpty()) {
            retired.forEach(org.tsuyomi.core.media.api.CoverRepositoryFactory::evictSourceMemory)
            retired.forEach(sourceOwner.flow::discardInactiveSource)
            targetPackage?.takeIf { it.manifest.sourceId.value in retired }?.let(sourceOwner.flow::retireHandoverDisplay)
            libraryFlow.retireSourceDisplay(retired)
            sourceOwner.retireLibraryOpeningForSources(retired)
            currentUpdateSnapshot.value = currentUpdateSnapshot.value?.admittedDuringHandover(application)
            libraryFlow.invalidateSources()
        }
    }
    val sourceTagLabels = remember(trustedSourcePackages) {
        trustedSourcePackages.associate { source ->
            source.manifest.sourceId.value to source.manifest.displayName
        }
    }
    SideEffect { libraryFlow.updateSourceTagLabels(sourceTagLabels) }
    val mirrorDestinationAvailability = if (currentRoute == Routes.Library) trustedSourcePackages.associate { packageInfo ->
        packageInfo.manifest.sourceId.value to sourceOwner.remoteDestinationUnavailableReason(packageInfo)?.let {
            application.getString(favoriteWriteUnavailableMessageResource(it))
        }
    } else emptyMap()
    SideEffect {
        libraryFlow.updateMirrorDestinationAvailability(mirrorDestinationAvailability,
            application.getString(R.string.remote_destination_source_missing))
    }
    val ownedMirrorProvider = remember<suspend (String) -> org.tsuyomi.core.database.LibraryMirrorSummary?>(sourceOwner, application) {
        provider@{ sourceId ->
            val pkg = installer.trustedInstalledPackage(sourceId)?.takeIf { installer.isSourceEnabled(sourceId) }
                ?: return@provider null
            try {
                val generation = SourceGatewayFactory.ownerGeneration(application, pkg) ?: return@provider null
                val summary = if (pkg.sourcePolicy != null) sourceOwner.flow.modern.libraryMirrorSummary(pkg)
                else withContext(Dispatchers.IO) {
                    application.libraryRepository.libraryMirrorSummary(sourceId,
                        SourceGatewayFactory.durableOwner(application, pkg), SourceGatewayFactory.mirrorAlignment(application, pkg))
                }
                summary?.takeIf { installer.isCurrentInstallation(pkg) && installer.isSourceEnabled(sourceId) &&
                    generation == SourceGatewayFactory.ownerGeneration(application, pkg) &&
                    it.durableOwner == SourceGatewayFactory.durableOwner(application, pkg) }
            } catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
        }
    }
    SideEffect { libraryFlow.configureMirrorSummaries(ownedMirrorProvider) }
    val ledgerOwnerProvider = remember<suspend (String) -> String?>(sourceOwner, application) {
        { sourceId ->
            installer.trustedInstalledPackage(sourceId)?.takeIf { installer.isSourceEnabled(sourceId) }?.let { installed ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try { SourceGatewayFactory.durableOwner(application, installed) }
                    catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
                }
            }
        }
    }
    SideEffect {
        libraryFlow.configureSourceReconciliationOwners(ledgerOwnerProvider)
        // Never join installer recovery on the local first frame. The installer publishes
        // verified packages as they become available, independently of Browse selection.
        libraryFlow.configureInstalledMirrorRoots {
            trustedSourcePackages.filter { it.hasWebsiteFavorites && installer.isCurrentInstallation(it) }.map {
                org.tsuyomi.feature.library.LibraryMirrorShortcut(it.manifest.sourceId.value, null,
                    it.manifest.displayName, null, false, icon = SourceIconCache.iconFor(it))
            }
        }
    }
    LaunchedEffect(handoverRevision, trustedSourcePackages, sourceOwner.credentialGeneration) {
        val report = libraryFlow.batchUnfavoriteReport ?: return@LaunchedEffect
        val pkg = installer.trustedInstalledPackage(report.sourceId)
        val currentOwner = pkg?.let { installed ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val gen = SourceGatewayFactory.ownerGeneration(application, installed) ?: return@withContext null
                    SourceGatewayFactory.durableOwner(application, installed) to gen
                } catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
            }
        }
        libraryFlow.reconcileBatchUnfavoriteOwner(currentOwner)
    }
    val batchPlan = remember(libraryFlow) { mutableStateOf<BatchUnfavoritePlan?>(null) }
    if (currentRoute == Routes.Library || currentRoute == Routes.LibraryCollection || currentRoute == Routes.LibraryTagBooks) {
        LibraryBatchHost(application, sourceOwner, libraryFlow, currentRoute, currentEntry, batchPlan)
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
    val sourceHomeList = rememberSourceHomeList(application, activeSourcePackage, environment.effectiveProfile.name)
    val credentialGeneration = sourceOwner.credentialGeneration
    // The remote Reader binds its exact media partition itself. Do not replace it from the shell.
    if (currentRoute != Routes.Reader) {
        val coverSourceId = when (currentRoute) {
            Routes.Detail -> sourceOwner.flow.selectedBook?.identity?.sourceId
            Routes.LibraryMirror, Routes.LibraryMirrorFolder -> currentEntry?.arguments?.getString("bindingId")
            else -> activeSourcePackage?.manifest?.sourceId?.value
        }
        val candidate = coverSourceId?.let(installer::trustedInstalledPackage)
        val coverHandoverGeneration = remember(candidate, handoverRevision) {
            candidate?.let { SourceGatewayFactory.ownerGeneration(application, it) }
        }
        val coverSourcePackage = candidate?.takeIf {
            installer.isSourceEnabled(it.manifest.sourceId.value) && coverHandoverGeneration != null
        }
        val mediaSession = coverSourcePackage?.let(sourceOwner.flow::sourceMediaSession)
        LaunchedEffect(sourceOwner, coverSourcePackage?.packageSha256, credentialGeneration, coverHandoverGeneration,
            mediaSession, sourceOwner.flow.mediaOwnerGeneration, sourceOwner.flow.mediaRetirement) {
            sourceOwner.coverCacheState(coverSourcePackage)
        }
    }
    val libraryCoverProvider = remember<(String) -> LibraryCoverLease?>(
        sourceOwner, application,
    ) {
        val trusted = OfficialRepositoryConfiguration.admission(application)
        val provider: (String) -> LibraryCoverLease? = { sourceId ->
            val packageInfo = installer.trustedInstalledPackage(sourceId)?.takeIf { installer.isSourceEnabled(sourceId) }
            if (packageInfo == null) null else {
                var cache: SourceCoverCache? = null
                var acquired = false
                try {
                    val storageRevision = SourceGatewayFactory.credentialStorageRevision(application, packageInfo)
                    val created = SourceCoverCache(
                        application,
                        isPackageTrusted = { candidate ->
                            trusted(candidate) && installer.isSourceEnabled(sourceId) &&
                                installer.isCurrentInstallation(candidate) && try {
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
    DisposableEffect(libraryFlow, libraryCoverProvider, activityLifecycle) {
        fun configure() = libraryFlow.configureCoverRepositories(
            provider = libraryCoverProvider,
            scope = scope,
            localPublications = application.localPublications,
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
    LibraryCoverAuthority(libraryFlow, sourceOwner.flow, installer, credentialGeneration, handoverRevision)
    val appNavigationItems = navigationItems()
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
    val libraryChrome: @Composable (String, androidx.navigation.NavBackStackEntry, org.tsuyomi.feature.library.LibraryUiState?) -> Unit = { chromeRoute, chromeEntry, routeState ->
        val chromeState = routeState ?: if (chromeRoute == Routes.Library) libraryFlow.rootScreenState()
            else libraryFlow.state
        val tagHeader = if (chromeRoute == Routes.LibraryTagBooks) {
            val args = chromeEntry.libraryTagRouteArgs()
            libraryTagRouteHeader(
                ownership = args.ownership,
                sourceId = args.sourceId,
                normalizedTag = args.normalizedTag,
                entries = chromeState.entries,
                sourceLabels = libraryFlow.tagSourceLabels(),
            )
        } else null
        val chromeTitle = when {
            chromeRoute == Routes.LibraryCollection || chromeRoute == Routes.LibrarySystem -> libraryNodeRouteTitle(
                filterName = chromeEntry.arguments?.getString("filter"),
                collectionId = chromeEntry.arguments?.getString("collectionId"),
                collections = libraryFlow.collections,
            ) ?: routeTitle(chromeRoute)
            tagHeader != null -> tagHeader.title ?: routeTitle(chromeRoute)
            else -> routeTitle(chromeRoute)
        }
        LibraryTopBar(
            title = chromeTitle,
            subtitlePrefix = tagHeader?.subtitlePrefix,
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
            onToggleAllSelection = {
                libraryFlow.toggleAllVisibleSelection(
                    chromeState.projectedEntries().mapTo(linkedSetOf()) { it.book.identity },
                )
            },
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
            canRemoveSelection = chromeState.selectionKind == LibrarySelectionKind.COLLECTION ||
                libraryFlow.hasApplicableLocalRemoval(
                    identities = chromeState.selectedBookIds,
                    filter = chromeState.filter,
                    collectionId = chromeEntry.arguments?.getString("collectionId"),
                ),
            removeSelectionLabel = if (chromeState.selectionKind == LibrarySelectionKind.BOOK) {
                libraryFlow.localRemoveSelectionLabel(
                    filter = chromeState.filter,
                    collectionId = chromeEntry.arguments?.getString("collectionId"),
                )
            } else null,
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
        val selectedPackage = routePackage?.takeIf(installer::isCurrentInstallation)
        val updateSnapshot = currentUpdateSnapshot.value
        val detailContent = (detail.state as? org.tsuyomi.feature.book.SourceBookState.Content)?.value
            ?.takeIf {
                it.summary.identity == detail.selectedBook?.identity &&
                    it.summary.identity.sourceId == selectedPackage?.manifest?.sourceId?.value &&
                    it.summary.identity.sourceId == entry.savedStateHandle.get<String>(DetailSourceIdKey) &&
                    entry.savedStateHandle.get<String>(DetailPackageShaKey)?.let { sha ->
                        sha == selectedPackage?.packageSha256
                    } != false
            }
        // Keep the outgoing entry's cache glyph until its whole toolbar leaves, not its command authority.
        val selectedDirectory = (detail.directoryState as? org.tsuyomi.feature.book.SourceBookState.Content)?.value
            ?.takeIf { it.bookIdentity == detailContent?.summary?.identity }
        val directoryAvailable = detailContent?.directoryAvailable == true && selectedDirectory != null
        val selectedBook = detailContent?.summary?.takeIf { navController.currentBackStackEntry === entry }
        val sameRouteSource = selectedBook != null &&
            selectedPackage?.manifest?.sourceId?.value == selectedBook.identity.sourceId
        val remotePolicies = selectedPackage?.manifest?.capabilities?.remoteLibrary?.policies
        val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
        val websiteUrl = selectedBook?.canonicalUrl?.takeIf { value ->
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
            sourceDisplayName = selectedPackage?.manifest?.displayName,
            onNavigateUp = { backDispatcher.onBackPressed() },
            onCacheDetail = {
                if (navController.currentBackStackEntry === entry && !detail.cacheState.working) {
                    issueDetailCommand(SourceDetailRouteOwner.Command.CACHE_DETAIL)
                }
            },
            onRefresh = {
                if (navController.currentBackStackEntry === entry && !detail.cacheState.working) {
                    issueDetailCommand(SourceDetailRouteOwner.Command.REFRESH_DETAIL)
                }
            },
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
            directoryAvailable = selectedBook != null && directoryAvailable,
            cacheAvailable = directoryAvailable && selectedDirectory?.supportsDetailCache(selectedPackage?.sourcePolicy?.forum != null) == true,
            cacheWorking = detail.cacheState.working,
            onOpenWebsite = websiteUrl?.let { url -> { uriHandler.openUri(url) } },
            refreshWebsiteFavorites = refreshWebsiteFavorites.takeIf { sameRouteSource },
        )
    }
    // Only a fresh launcher start has a known destination before graph installation.
    // Start the real, journaled subscription after isolation and source configuration.
    // Restores and external intents must let Navigation establish ownership first.
    val activity = LocalActivity.current as? MainActivity
    val earlyLibrary = remember(navController) { activity?.freshLibraryLaunch == true }
    if (earlyLibrary) {
        LibraryProjectionHost(application, sourceOwner, libraryFlow,
            currentEntry ?: navController.currentBackStackEntry, currentUpdateSnapshot)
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
                LocalDestinationScaffold provides rememberDestinationScaffold(
                    windowSize = windowSize,
                    topBar = { chromeRoute, chromeEntry ->
                    val routeOwnsAppBar = destinationOwnsAppBar(chromeRoute)
                    if (routeOwnsAppBar || chromeRoute in setOf(Routes.Library, Routes.LibraryCollection, Routes.LibraryTagBooks)) {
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
                        Routes.CollectionBookPicker,
                    )) {
                        libraryChrome(chromeRoute, chromeEntry, null)
                    } else if (chromeRoute == Routes.Browse) {
                        BrowseTopBar(
                            installedSourceCount = installer.installedPackages.size.takeIf { installer.installedLoaded },
                            onSearch = { navController.navigate(Routes.Search) },
                            onImport = sourceOwner::requestImport,
                            onRefreshSources = { scope.launch { sourceOwner.refreshInstalledSources() } },
                        )
                    } else if (chromeRoute == Routes.SourceHome) {
                        val sourceHomeContent = sourceOwner.flow.homeState as? SourceHomeViewState.Content
                        val sourceHomeSourceName = activeSourcePackage?.manifest?.displayName.orEmpty()
                        val sourceHomeSources = installer.executableInstalledPackages
                        TsuyomiTopBar(
                            title = sourceOwner.flow.modern.home?.title?.takeIf(String::isNotBlank) ?: sourceHomeContent?.title?.takeIf(String::isNotBlank)
                                ?: sourceHomeSourceName.ifBlank { stringResource(R.string.title_source_home_standard_fallback) },
                            subtitle = if (sourceSwitchUnavailable) {
                                stringResource(R.string.source_home_switch_unavailable)
                            } else {
                                null
                            },
                            titleLeadingIcon = activeSourcePackage?.let(SourceIconCache::iconFor),
                            titleMenu = sourceHomeSources.takeIf { it.size > 1 }?.let { sources ->
                                val showSourceIcons = sources.any { SourceIconCache.iconFor(it) != null }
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
                                            icon = if (showSourceIcons) {
                                                SourceIconCache.iconFor(source) ?: TsuyomiIcons.Mirror
                                            } else {
                                                null
                                            },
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
                                if (navController.currentBackStackEntry === chromeEntry &&
                                    !sourceOwner.navigateBackFromHomeFeature()) navController.navigateUp()
                            },
                            actions = buildList {
                                add(
                                    TsuyomiTopBarAction(
                                        icon = TsuyomiIcons.Search,
                                        label = stringResource(R.string.title_source_home_search),
                                        onClick = sourceOwner::openInstalledSource,
                                    ),
                                )
                                activeSourcePackage?.takeIf { it.hasSourceHomeLayouts }?.let { source ->
                                    add(sourceHomeLayoutAction(application, source, environment.effectiveProfile.name, sourceHomeList(), scope))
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
                    popEnterTransition = { TsuyomiInstantEnter },
                    popExitTransition = {
                        // Navigation 2.9 seeks the pop transition while the outgoing entry still owns
                        // the stack. Ordinary pops have already changed the current entry.
                        if (!instantNavigation && navController.currentBackStackEntry === initialState) {
                            androidx.compose.animation.slideOutHorizontally { it }
                        } else TsuyomiInstantExit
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
                        onIgnoreUpdate = { libraryFlow.ignoreUpdate(application.updateCoordinator, it) },
                        onUndoUpdate = { libraryFlow.undoUpdate(application.updateCoordinator, it) },
                        batchUnfavoriteEligibility = { _, _ -> batchPlan.value?.toEligibility() },
                        onRemoveSelectionWithRemote = { alsoRemote, failureMessage, changedMessage, forceRootScope, onRemoved ->
                            scope.launch(Dispatchers.Main.immediate) {
                                val plan = batchPlan.value
                                if (alsoRemote && (plan == null || plan.books.mapTo(hashSetOf()) { it.identity } != libraryFlow.state.selectedBookIds)) return@launch
                                if (!alsoRemote || plan == null || libraryFlow.deletionPreview != null ||
                                    libraryFlow.state.selectionKind == LibrarySelectionKind.COLLECTION
                                ) {
                                    val removed = libraryFlow.runSingleFlightBatchUnfavorite {
                                        libraryFlow.removeSelection(failureMessage, changedMessage, forceRootScope = forceRootScope)
                                    }
                                    if (removed == true) onRemoved()
                                } else {
                                    val execution = libraryFlow.runSingleFlightBatchUnfavorite {
                                        executeBatchUnfavorite(
                                            plan = plan,
                                            executeLocalRemoval = { items ->
                                                libraryFlow.removeBooksLocally(
                                                    items.mapTo(linkedSetOf()) { it.identity },
                                                    failureMessage,
                                                    forceRootScope = forceRootScope,
                                                )
                                            },
                                            readSession = { sid ->
                                                val currentPkg = installer.trustedInstalledPackage(sid)
                                                    ?: return@executeBatchUnfavorite null
                                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                    try {
                                                        val gen = SourceGatewayFactory.ownerGeneration(application, currentPkg) ?: return@withContext null
                                                        val owner = SourceGatewayFactory.durableOwner(application, currentPkg)
                                                        val rev = SourceGatewayFactory.credentialStorageRevision(application, currentPkg)
                                                        val grant = currentPkg.effectiveGrantFingerprint
                                                            ?: sourceOwner.installer.remoteCapabilitySetFingerprint(currentPkg)
                                                        BatchSessionSnapshot(
                                                            durableOwner = owner,
                                                            ownerGeneration = gen,
                                                            packageSha256 = currentPkg.packageSha256,
                                                            effectiveGrantFingerprint = grant,
                                                            sourceEnabled = sourceOwner.installer.isSourceEnabled(sid),
                                                            sessionRevision = rev,
                                                        )
                                                    } catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
                                                }
                                            },
                                            removeOne = { item, expectedRev ->
                                                val currentPkg = installer.trustedInstalledPackage(plan.sourceId)
                                                    ?: return@executeBatchUnfavorite BatchRemoteRemoveStep.NotAttempted("来源当前不可用。")
                                                if (sourceOwner.flow.open(currentPkg) in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED)) {
                                                    return@executeBatchUnfavorite BatchRemoteRemoveStep.NotAttempted("来源会话不可用。")
                                                }
                                                if (currentPkg.sourcePolicy?.favorites != null) {
                                                    val options = sourceOwner.installer.sourcePolicies[plan.sourceId]
                                                        ?: return@executeBatchUnfavorite BatchRemoteRemoveStep.NotAttempted("来源策略不可用。")
                                                    sourceOwner.flow.modern.removeFavoriteForBatch(currentPkg, item.summary, options, expectedRev)
                                                } else {
                                                    sourceOwner.flow.removeBookForBatch(item.summary, expectedRev)
                                                }
                                            },
                                            classifyCancelled = { item ->
                                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                    val recon = application.libraryRepository.bookReconciliation(
                                                        item.identity.sourceId,
                                                        item.identity.remoteBookId,
                                                        plan.durableOwner,
                                                    )
                                                    recon?.state in setOf(
                                                        org.tsuyomi.shared.librarydomain.RemoteReconciliationState.IN_FLIGHT,
                                                        org.tsuyomi.shared.librarydomain.RemoteReconciliationState.UNRESOLVED,
                                                    )
                                                }
                                            },
                                            onCancelledReport = { partial ->
                                                sourceOwner.notifyLibraryChanged()
                                                if (partial.ownerSwitched) libraryFlow.dismissBatchUnfavoriteReport()
                                                else libraryFlow.publishBatchUnfavoriteReport(partial.report)
                                            },
                                        )
                                    } ?: return@launch
                                    if (!execution.localFailed) {
                                        sourceOwner.notifyLibraryChanged()
                                        if (execution.ownerSwitched) libraryFlow.dismissBatchUnfavoriteReport()
                                        else libraryFlow.publishBatchUnfavoriteReport(execution.report)
                                        onRemoved()
                                    }
                                }
                            }
                        },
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
                                libraryFlow.reconcileCompleted(application.updateCoordinator, identity, chapterId, authority, current)
                            }
                        },
                    )
                    settingsRoutes(
                        navController = navController,
                        dependencies = settingsDependencies,
                        onImportConfirmed = { libraryFlow.invalidate() },
                    )
                    appDestination(Routes.LocalBookImport) {
                        PublicationImportRoute(publicationImports, navController)
                    }
                }
                // NavHost has installed the graph (including any restored stack). Attach
                // on this pass, before the back-stack flow's first recomposition.
                if (!earlyLibrary) {
                    (currentEntry ?: navController.currentBackStackEntry)?.let { entry ->
                        LibraryProjectionHost(application, sourceOwner, libraryFlow, entry, currentUpdateSnapshot)
                    }
                }
            }
        }
        if (currentRoute in LibraryProjectionRoutes) {
            LibraryOpeningNotice(sourceOwner, Modifier.align(androidx.compose.ui.Alignment.TopCenter))
        }
    }
}

@Composable
internal fun LibraryCoverAuthority(
    libraryFlow: LibraryFlowController,
    flow: SourceFlowController,
    installer: SourceInstallController,
    credentialGeneration: Long,
    handoverRevision: Long,
) {
    // Opening retires the previous client before publishing the new one in the same generation.
    LaunchedEffect(libraryFlow, installer.managementRevision, installer.sourcePolicies, credentialGeneration,
        handoverRevision, flow.mediaOwnerGeneration, flow.mediaRetirement, flow.mediaDisplayClient) {
        libraryFlow.refreshCoverAuthority()
    }
}

@Composable
internal fun rememberSourceHomeList(application: TsuyomiApplication, source: VerifiedHxpPackage?, profile: String): () -> Boolean {
    val sourceId = source?.takeIf { it.hasSourceHomeLayouts }?.manifest?.sourceId?.value
    // Observe all contexts once: a warm list must not mount as a grid while restarting a collector.
    val preferences = application.libraryPreferencesRepository.preferences.collectAsStateWithLifecycle(initialValue = null)
    val current = rememberUpdatedState(sourceId?.let { preferences.value?.sourceHomeList(it, profile) } == true)
    return remember { { current.value } }
}

@Composable
internal fun sourceHomeLayoutAction(
    application: TsuyomiApplication, source: VerifiedHxpPackage, profile: String, list: Boolean, scope: CoroutineScope,
): TsuyomiTopBarAction {
    val currentLayout = stringResource(if (list) R.string.source_home_layout_list else R.string.source_home_layout_grid)
    val destinationLayout = stringResource(if (list) R.string.source_home_layout_grid else R.string.source_home_layout_list)
    return TsuyomiTopBarAction(
        icon = if (list) TsuyomiIcons.List else TsuyomiIcons.Grid,
        label = stringResource(R.string.source_home_switch_layout, destinationLayout),
        stateDescription = stringResource(R.string.source_home_current_layout, currentLayout),
        testTag = "source-home-layout",
        onClick = {
            scope.launch {
                application.libraryPreferencesRepository.updateSourceHomeList(source.manifest.sourceId.value, profile, !list)
            }
        },
    )
}

// Replacing this static local invalidates the whole NavHost, including the shelf,
// when the initial back-stack entry arrives. Keep the live composable slots.
@Composable
private fun rememberDestinationScaffold(
    windowSize: TsuyomiWindowSize,
    topBar: @Composable (String, NavBackStackEntry) -> Unit,
    navigation: @Composable (String, NavBackStackEntry, TsuyomiNavigationLayout) -> Unit,
): DestinationScaffold {
    val currentTopBar by rememberUpdatedState(topBar)
    val currentNavigation by rememberUpdatedState(navigation)
    return remember(windowSize) {
        DestinationScaffold(
            windowSize = windowSize,
            topBar = { route, entry -> currentTopBar(route, entry) },
            navigation = { route, entry, layout -> currentNavigation(route, entry, layout) },
        )
    }
}

@Composable
private fun LibraryOpeningNotice(owner: SourceRouteOwner, modifier: Modifier) {
    val title = owner.libraryOpeningTitle ?: return
    Surface(modifier.statusBarsPadding().padding(top = 56.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Text(stringResource(R.string.library_opening_title, title),
            modifier = Modifier.padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
private fun LibraryProjectionHost(
    application: TsuyomiApplication,
    owner: SourceRouteOwner,
    controller: LibraryFlowController,
    entry: NavBackStackEntry?,
    updates: androidx.compose.runtime.MutableState<UpdateSnapshot?>,
) {
    // Keep the first subscription through graph attachment. At the first pause
    // the entry takes over permanently, including normal resume/reload behavior.
    var launching by remember(controller) { mutableStateOf(entry == null) }
    val route = entry?.destination?.route ?: if (launching) Routes.Library else return
    val initialRoot = launching && route == Routes.Library
    val lifecycle = if (initialRoot) LocalLifecycleOwner.current.lifecycle else entry?.lifecycle ?: return
    val attached by rememberUpdatedState(entry)
    if (entry != null && route in setOf(Routes.Library, Routes.LibrarySearch, Routes.LibraryCollection, Routes.LibraryTagBooks)) {
        DisposableEffect(entry, controller) {
            val listener = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) {
                    launching = false
                    controller.retireOpening()
                }
            }
            entry.lifecycle.addObserver(listener)
            onDispose { entry.lifecycle.removeObserver(listener) }
        }
    }
    if (route == Routes.Reader) {
        DisposableEffect(controller, entry) {
            controller.setReaderActive(true)
            onDispose { controller.setReaderActive(false) }
        }
    }
    if (route == Routes.Detail || route !in LibraryProjectionRoutes) {
        LaunchedEffect(entry, controller) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                controller.releaseBookLists(retainCaller = route == Routes.Detail || route == Routes.Reader)
                if (route != Routes.Detail) updates.value = null
            }
        }
    }
    if (route !in LibraryProjectionRoutes) return
    val failure = stringResource(R.string.library_read_failure_safe)
    val installer = owner.installer
    val handover by application.sourceCredentials.handoverChanges.collectAsStateWithLifecycle()
    // Empty inventory discovery also advances managementRevision, but cannot
    // change a package-backed owner. Removal still changes the packages key.
    val revision = if (installer.installedPackages.isEmpty()) null else installer.managementRevision
    val generation = owner.credentialGeneration
    val packages = installer.installedPackages
    val policies = installer.sourcePolicies
    if (route == Routes.Library || route == Routes.LibraryCollection) {
        DisposableEffect(controller, application) {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                    controller.invalidateClock()
                }
            }
            val filter = android.content.IntentFilter(android.content.Intent.ACTION_TIME_CHANGED).apply {
                addAction(android.content.Intent.ACTION_TIMEZONE_CHANGED)
            }
            androidx.core.content.ContextCompat.registerReceiver(application, receiver, filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            onDispose { application.unregisterReceiver(receiver) }
        }
    }
    LaunchedEffect(lifecycle, controller) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            controller.observe(route, entry?.arguments?.getString("collectionId"), failure) {
                lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && (!initialRoot ||
                    (launching && (attached == null || attached?.destination?.route == Routes.Library)))
            }
        }
    }
    // Each new observer already reads all sources. Only changes after attachment
    // should dirty that read; a return to the original values is still a change.
    val sourceRevision = remember(revision, generation, packages, policies, handover) { Any() }
    val initialRevision = remember(lifecycle, controller) { sourceRevision }
    if (sourceRevision !== initialRevision) {
        LaunchedEffect(sourceRevision) { controller.invalidateSources() }
    }
    if (route == Routes.LibraryMirror || route == Routes.LibraryMirrorFolder) return
    LaunchedEffect(lifecycle, handover) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            application.updateCoordinator.snapshots.collect { snapshot ->
                val admitted = snapshot.admittedDuringHandover(application)
                controller.hasUpdateSnapshot = true
                updates.value = admitted
                controller.updateUnresolved(admitted.updates, admitted.session)
            }
        }
    }
}

@Composable
private fun LibraryBatchHost(
    application: TsuyomiApplication,
    sourceOwner: SourceRouteOwner,
    libraryFlow: LibraryFlowController,
    currentRoute: String,
    currentEntry: NavBackStackEntry?,
    batchPlan: androidx.compose.runtime.MutableState<BatchUnfavoritePlan?>,
) {
    val currentCollectionArg = currentEntry?.arguments?.getString("collectionId")
    val handoverRevision by application.sourceCredentials.handoverChanges.collectAsStateWithLifecycle()
    val trustedSourcePackages = sourceOwner.installer.installedPackages
    if (libraryFlow.state.selectionDialog != LibrarySelectionDialog.CONFIRM_REMOVE) {
        SideEffect { batchPlan.value = null }
        return
    }
    val activeBatchUnfavoritePlan by produceState<BatchUnfavoritePlan?>(
        initialValue = null,
        currentRoute,
        currentCollectionArg,
        libraryFlow.state.selectionDialog,
        libraryFlow.state.selectionKind,
        libraryFlow.state.selectedBookIds,
        libraryFlow.state.filter,
        libraryFlow.selectedCollectionId,
        libraryFlow.batchUnfavoriteInFlight,
        libraryFlow.sourceDisplayRevision,
        sourceOwner.installer.managementRevision,
        handoverRevision,
        trustedSourcePackages,
        sourceOwner.credentialGeneration,
        sourceOwner.installer.sourcePolicies,
        sourceOwner.flow.modern.authorityGeneration,
        sourceOwner.flow.modern.authenticated,
        sourceOwner.flow.modern.cookieMetadataRequiredPackage,
    ) {
        value = null
        val uiState = libraryFlow.state
        if (libraryFlow.batchUnfavoriteInFlight ||
            uiState.selectionDialog != LibrarySelectionDialog.CONFIRM_REMOVE ||
            uiState.selectionKind != LibrarySelectionKind.BOOK ||
            libraryFlow.deletionPreview != null ||
            uiState.selectedBookIds.isEmpty()
        ) {
            value = null
            return@produceState
        }
        val forceRootScope = currentRoute == Routes.LibraryTagBooks
        val manualCollectionId = if (forceRootScope) null else (
            if (currentRoute == Routes.LibraryCollection) currentCollectionArg else libraryFlow.selectedCollectionId
            )?.takeIf { id ->
            libraryFlow.collections.firstOrNull { it.collectionId == id }?.kind == CollectionKind.MANUAL
        }
        val effectiveFilter = if (forceRootScope) SystemLibraryFilter.ALL else uiState.filter
        val remoteIds = uiState.selectedBookIds.map { it as? org.tsuyomi.shared.model.BookIdentity.Remote }
        if (remoteIds.any { it == null }) { value = null; return@produceState }
        val nonNullIds = remoteIds.filterNotNull()
        val singleSourceId = nonNullIds.map { it.sourceId }.distinct().singleOrNull()
        if (singleSourceId == null) { value = null; return@produceState }
        val pkg = sourceOwner.installer.trustedInstalledPackage(singleSourceId)
        if (pkg == null || !sourceOwner.installer.isSourceEnabled(singleSourceId)) { value = null; return@produceState }
        val isModern = pkg.sourcePolicy?.favorites != null
        val removeCapable = if (isModern) {
            sourceOwner.flow.modern.canBatchRemoveFromWebsite(pkg)
        } else {
            sourceOwner.flow.remoteLibrary.isLegacyBatchRemoveAuthorized(pkg)
        }
        if (!removeCapable) { value = null; return@produceState }
        val grant = pkg.effectiveGrantFingerprint ?: sourceOwner.installer.remoteCapabilitySetFingerprint(pkg)
        val resolved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val locallyEligibleIds = when {
                manualCollectionId != null -> application.libraryRepository.collectionEntries(manualCollectionId)
                    .mapTo(hashSetOf()) { it.book.identity }
                effectiveFilter == SystemLibraryFilter.READ_LATER -> application.libraryRepository.readLaterEntries()
                    .mapTo(hashSetOf()) { it.book.identity }
                else -> application.libraryRepository.libraryEntries()
                    .mapTo(hashSetOf()) { it.book.identity }
            }
            if (!locallyEligibleIds.containsAll(nonNullIds)) return@withContext null
            val ownerGen = SourceGatewayFactory.ownerGeneration(application, pkg) ?: return@withContext null
            val durableOwner = try { SourceGatewayFactory.durableOwner(application, pkg) }
                catch (_: org.tsuyomi.core.security.CredentialStorageException) { return@withContext null }
            val sessionRev = try { SourceGatewayFactory.credentialStorageRevision(application, pkg) }
                catch (_: org.tsuyomi.core.security.CredentialStorageException) { return@withContext null }
            val alignment = SourceGatewayFactory.mirrorAlignment(application, pkg) ?: return@withContext null
            val binding = application.libraryRepository.remoteMirrorBindings(
                mapOf(singleSourceId to org.tsuyomi.core.database.ReadableMirrorOwner(durableOwner, alignment)),
            ).firstOrNull()?.takeUnless { it.frozen } ?: return@withContext null
            if (binding.frozen) return@withContext null
            val activeMirror = application.libraryRepository.activeMirrorEntries(mapOf(singleSourceId to durableOwner))
                .associateBy { it.book.identity }
            val records = application.libraryRepository.bookReconciliations(singleSourceId,
                nonNullIds.mapTo(linkedSetOf()) { it.remoteBookId }, durableOwner)
            val items = nonNullIds.map { id ->
                val mirrorEntry = activeMirror[id] ?: return@withContext null
                val recon = records[id.remoteBookId]
                if (recon?.state in setOf(
                        org.tsuyomi.shared.librarydomain.RemoteReconciliationState.PENDING_USER_ACTION,
                        org.tsuyomi.shared.librarydomain.RemoteReconciliationState.IN_FLIGHT,
                        org.tsuyomi.shared.librarydomain.RemoteReconciliationState.UNRESOLVED,
                    )
                ) return@withContext null
                val b = mirrorEntry.book
                BatchUnfavoriteItem(
                    identity = id,
                    title = b.title,
                    summary = org.tsuyomi.shared.sourcecontract.SourceBookSummary(
                        identity = id,
                        title = b.title,
                        author = b.author,
                        coverUrl = b.coverUrl,
                        canonicalUrl = b.canonicalUrl ?: return@withContext null,
                        coverPurpose = b.coverPurpose,
                    ),
                )
            }
            val accountLabel = pkg.manifest.capabilities.cookies.origins.firstOrNull()?.let { origin ->
                try { SourceGatewayFactory.displayAccountId(application, pkg, origin) }
                catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }
            }
            BatchUnfavoritePlan(
                sourceId = singleSourceId,
                sourceName = pkg.manifest.displayName.ifBlank { singleSourceId },
                accountLabel = accountLabel,
                durableOwner = durableOwner,
                ownerGeneration = ownerGen,
                packageSha256 = pkg.packageSha256,
                effectiveGrantFingerprint = grant,
                initialSessionRevision = sessionRev,
                books = items,
            )
        }
        value = resolved?.takeIf { plan ->
            sourceOwner.installer.isCurrentInstallation(pkg) && sourceOwner.installer.isSourceEnabled(singleSourceId) &&
                plan.ownerGeneration == SourceGatewayFactory.ownerGeneration(application, pkg)
        }
    }
    SideEffect { batchPlan.value = activeBatchUnfavoritePlan }
    DisposableEffect(currentEntry) { onDispose { batchPlan.value = null } }
}
