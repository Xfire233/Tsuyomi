/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.navigation.compose.NavHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CopyOnWriteArrayList
import androidx.navigation.NavHostController
import androidx.navigation.createGraph
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.feature.browse.BrowseUiState
import org.tsuyomi.feature.browse.SourceHomeViewState

@RunWith(AndroidJUnit4::class)
internal class SourceHomeSwitchInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun mounted_home_cannot_observe_target_before_persistence_and_session_commit() {
        exerciseMountedPersistenceSwitch(cancelDuringPersistence = false)
    }

    @Test
    fun cancellation_during_persistence_keeps_mounted_home_and_durable_previous_source() {
        exerciseMountedPersistenceSwitch(cancelDuringPersistence = true)
    }

    @Test
    fun persistence_failure_after_write_rolls_back_mounted_and_durable_source_selection() {
        exerciseMountedPersistenceSwitch(cancelDuringPersistence = false, failAfterWrite = true)
    }

    private fun exerciseMountedPersistenceSwitch(cancelDuringPersistence: Boolean, failAfterWrite: Boolean = false) {
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        val application = context.applicationContext as TsuyomiApplication
        val persistence = SelectionPersistenceGate(application.preferencesDataStore)
        val installer = SourceInstallController(context, library, preferencesDataStore = persistence)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val opened = CopyOnWriteArrayList<String>()
        val mounted = mutableStateOf(true)
        lateinit var first: org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
        lateinit var target: org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
        lateinit var flow: SourceFlowController
        lateinit var nav: NavHostController
        lateinit var owner: SourceRouteOwner
        var switching: Deferred<SourceHomeSwitchResult>? = null
        var testFailure: Throwable? = null
        main {
            first = installFixture()
            installer.restoreInstalled()
            target = installSignedSwitchOverlay(installer, "source-switch-home")
            check(installer.activateInstalledSource(first.manifest.sourceId.value) != null)
            flow = controller { candidate -> opened += candidate.manifest.sourceId.value; FakeSession() }
            flow.open(first)
            nav = NavHostController(context).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                navigatorProvider.addNavigator(androidx.navigation.compose.DialogNavigator())
            }
            owner = routeOwner(installer, flow, nav)
        }
        try {
            composeRule.setContent {
                if (mounted.value) DisplayEnvironmentProvider(standardEnvironment()) {
                    TsuyomiTheme {
                        NavHost(nav, startDestination = Routes.Browse) {
                            composable(Routes.Browse) {}
                            composable(Routes.Search) {}
                            composable(Routes.SourceHome) { entry ->
                                installer.activePackage?.let { ModernSourceHome(owner, nav, it, entry, list = false) }
                            }
                        }
                    }
                }
            }
            main { nav.navigate(Routes.SourceHome) }
            composeRule.waitForIdle()
            persistence.targetSourceId = target.manifest.sourceId.value
            persistence.failAfterWrite = failAfterWrite
            persistence.armed.set(true)
            main { switching = scope.async { owner.switchSourceHome(target.manifest.sourceId.value) } }
            runBlocking { withTimeout(10_000) { persistence.entered.await() } }
            composeRule.waitForIdle()
            main {
                assertEquals(first.packageSha256, installer.activePackage?.packageSha256)
                assertEquals(first.packageSha256, flow.operationPackage?.packageSha256)
                assertEquals(Routes.SourceHome, nav.currentDestination?.route)
                if (cancelDuringPersistence) requireNotNull(switching).cancel()
            }
            persistence.release.complete(Unit)
            if (cancelDuringPersistence) {
                runBlocking { requireNotNull(switching).cancelAndJoin() }
            } else {
                assertEquals(if (failAfterWrite) SourceHomeSwitchResult.UNAVAILABLE else SourceHomeSwitchResult.OPENED_HOME,
                    runBlocking { withTimeout(10_000) { requireNotNull(switching).await() } })
            }
            composeRule.waitForIdle()
            main {
                val expected = if (cancelDuringPersistence || failAfterWrite) first else target
                assertEquals(expected.packageSha256, installer.activePackage?.packageSha256)
                assertEquals(expected.packageSha256, flow.operationPackage?.packageSha256)
                assertEquals("The mounted Home must reuse the prepared session, not supersede it", 1,
                    opened.count { it == target.manifest.sourceId.value })
                val recreated = SourceInstallController(context, library)
                recreated.restoreInstalled()
                assertEquals(expected.packageSha256, recreated.activePackage?.packageSha256)
                assertEquals(Routes.SourceHome, nav.currentDestination?.route)
            }
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            persistence.release.complete(Unit)
            runBlocking { switching?.cancelAndJoin() }
            try {
                main { mounted.value = false }
                composeRule.waitForIdle()
            } catch (cleanupFailure: Throwable) {
                val original = testFailure
                if (original == null) throw cleanupFailure
                original.addSuppressed(cleanupFailure)
            } finally {
                scope.cancel()
                main { flow.close() }
            }
        }
    }

    @Test
    fun mounted_retry_consumption_clears_the_same_observed_token_flow_without_replay() {
        fun main(block: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        val mounted = mutableStateOf(true)
        lateinit var installed: org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
        lateinit var flow: SourceFlowController
        lateinit var nav: NavHostController
        lateinit var owner: SourceRouteOwner
        var replays = 0
        var testFailure: Throwable? = null
        main {
            installed = installFixture()
            fixtureInstaller.restoreInstalled()
            flow = controller { FakeSession() }
            flow.open(installed)
            nav = NavHostController(context).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                navigatorProvider.addNavigator(androidx.navigation.compose.DialogNavigator())
            }
            owner = routeOwner(fixtureInstaller, flow, nav)
        }
        try {
            composeRule.setContent {
                if (mounted.value) NavHost(nav, startDestination = Routes.Browse) {
                    composable(Routes.Browse) {}
                    composable(Routes.SourceHome) { entry -> NativeReadRenewalRetry(owner, entry, installed) { replays++ } }
                }
            }
            main { nav.navigate(Routes.SourceHome) }
            composeRule.waitForIdle()
            val entry = requireNotNull(nav.currentBackStackEntry)
            val observed = entry.savedStateHandle.getStateFlow(NativeReadRenewalRetryKey, 0L)
            for (token in listOf(41L, 42L)) {
                main { entry.savedStateHandle[NativeReadRenewalRetryKey] = token }
                composeRule.waitUntil(10_000) { observed.value == 0L && entry.savedStateHandle.get<Long>(NativeReadRenewalRetryKey) == 0L }
            }
            assertEquals("An orphan token grants no read replay", 0, replays)
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            try {
                main { mounted.value = false }
                composeRule.waitForIdle()
            } catch (cleanupFailure: Throwable) {
                val original = testFailure
                if (original == null) throw cleanupFailure
                original.addSuppressed(cleanupFailure)
            } finally {
                main { flow.close() }
            }
        }
    }

    private fun standardEnvironment() = DisplayEnvironment(
        preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
        effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
        detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
        effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
    )

    private class SelectionPersistenceGate(private val delegate: DataStore<Preferences>) : DataStore<Preferences> {
        override val data get() = delegate.data
        val armed = AtomicBoolean(false)
        var targetSourceId: String? = null
        var failAfterWrite = false
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            var targetWrite = false
            val saved = delegate.updateData { current ->
                val next = transform(current)
                if (next[stringPreferencesKey("source.active-id")] == targetSourceId && armed.compareAndSet(true, false)) {
                    targetWrite = true
                    entered.complete(Unit)
                    release.await()
                }
                next
            }
            if (targetWrite && failAfterWrite) throw java.io.IOException("Controlled persisted-selection failure")
            return saved
        }
    }

    @Test
    fun nondefault_source_selection_survives_runtime_recreation() {
        val first = runBlocking { installFixture() }
        val installer = SourceInstallController(context, library)
        val other = runBlocking {
            installer.restoreInstalled()
            installSignedSwitchOverlay(installer, "source-switch-home")
        }
        val initial = requireNotNull(installer.activePackage)
        val selected = if (initial.manifest.sourceId == first.manifest.sourceId) other else first

        runBlocking {
            val activated = requireNotNull(installer.activateInstalledSource(selected.manifest.sourceId.value))
            assertEquals(selected.manifest.sourceId, activated.manifest.sourceId)

            val recreatedRuntime = SourceInstallController(context, library)
            recreatedRuntime.restoreInstalled()
            assertEquals(selected.manifest.sourceId, recreatedRuntime.activePackage?.manifest?.sourceId)

            installer.activateInstalledSource(initial.manifest.sourceId.value)
        }
    }

    @Test
    fun uninstallLeavesBrowseWithoutADeadSourceBackEntryAndReinstallCanOpenAgain() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        controller { FakeSession() }.use { flow ->
            flow.open(first)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, navController)
            assertTrue(owner.uninstallSource(first.manifest.sourceId.value, installer.managementRevision))
            assertEquals(Routes.Browse, navController.currentDestination?.route)
            assertEquals(null, installer.activePackage)
            assertTrue(navController.currentBackStack.value.none { it.destination.route == Routes.SourceHome })
            installFixture()
            installer.refreshInstalled()
            owner.navigateToSourceHome()
            assertEquals(Routes.SourceHome, navController.currentDestination?.route)
            assertTrue(navController.popBackStack())
            assertEquals(Routes.Browse, navController.currentDestination?.route)
        }
    }

    @Test
    fun cached_home_survives_library_root_round_trip_without_reopening_source_session() = runBlocking(Dispatchers.Main) {
        val packageInfo = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        val openedSourceIds = mutableListOf<String>()
        controller { candidate ->
            openedSourceIds += candidate.manifest.sourceId.value
            FakeSession()
        }.use { flow ->
            flow.open(packageInfo)
            flow.home.acceptVerifiedPage(
                org.tsuyomi.shared.sourcecontract.SourceHomePage(
                    title = "缓存来源首页",
                    schemaVersion = 1,
                    filters = emptyList(),
                    selectedFilters = emptyMap(),
                    sections = listOf(org.tsuyomi.shared.sourcecontract.SourceHomeSection(
                        "cached", "缓存书籍", (1..10).map { id ->
                            org.tsuyomi.shared.sourcecontract.SourceBookSummary(
                                org.tsuyomi.shared.model.BookIdentity.Remote(packageInfo.manifest.sourceId.value, id.toString()),
                                "书籍 $id", null, null, "https://www.wenku8.net/book/$id.htm",
                            )
                        },
                    )),
                    nextCursor = null,
                    complete = true,
                ),
            )
            val cached = flow.homeState as SourceHomeViewState.Content
            val cachedPage = requireNotNull(cached.activePageState)
            flow.home.updateScrollPosition(cached.selectedPrimary, cachedPage.queryKey, index = 7, offset = 14)

            val navController = navigationController()
            routeOwner(installer, flow, navController).navigateToSourceHome()

            val restored = flow.homeState as SourceHomeViewState.Content
            assertEquals("缓存来源首页", restored.activePage?.title)
            assertEquals(7, restored.activePageState?.firstVisibleItemIndex)
            assertEquals(14, restored.activePageState?.firstVisibleItemScrollOffset)
            assertEquals(listOf(packageInfo.manifest.sourceId.value), openedSourceIds)
            assertEquals(Routes.SourceHome, navController.currentDestination?.route)
            navController.navigate(Routes.Library)
            assertEquals(Routes.Library, navController.currentDestination?.route)
            routeOwner(installer, flow, navController).navigateToSourceHome()
            val reentered = flow.homeState as SourceHomeViewState.Content
            assertEquals("缓存来源首页", reentered.activePage?.title)
            assertEquals(7, reentered.activePageState?.firstVisibleItemIndex)
            assertEquals(14, reentered.activePageState?.firstVisibleItemScrollOffset)
            assertEquals(listOf(packageInfo.manifest.sourceId.value), openedSourceIds)
        }
    }

    @Test
    fun pre_switch_home_cache_restore_cannot_replace_committed_target() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        val target = installSignedSwitchOverlay(installer, "source-switch-home")
        check(installer.activateInstalledSource(first.manifest.sourceId.value) != null)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = object : NormalizedSourceStore(context) {
            override fun readHome(sourceId: String, packageRevision: String, credentialRevision: String,
                selectedFilters: Map<String, String>, cursor: String?,
                onMissingMediaPurpose: (org.tsuyomi.shared.sourcecontract.SourceHomePage) -> Unit,
            ): org.tsuyomi.shared.sourcecontract.SourceHomePage? {
                if (sourceId == first.manifest.sourceId.value) {
                    entered.complete(Unit)
                    runBlocking { withTimeout(10_000) { release.await() } }
                }
                return super.readHome(sourceId, packageRevision, credentialRevision, selectedFilters, cursor, onMissingMediaPurpose)
            }
        }
        val opened = mutableListOf<String>()
        val snapshots = SourceFlowSnapshotStore((context.applicationContext as TsuyomiApplication).preferencesDataStore)
        SourceFlowController(context, library, snapshots, fixtureInstaller::remoteCapabilitySetFingerprint,
            normalizedStore = store, directActionTokens = directActionTokens,
            openSession = { candidate -> opened += candidate.manifest.sourceId.value; FakeSession() }).use { flow ->
            flow.open(first)
            val nav = navigationController()
            nav.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, nav)
            val staleOpen = async { flow.openHome(first) }
            try {
                withTimeout(10_000) { entered.await() }
                assertEquals(SourceHomeSwitchResult.OPENED_HOME, owner.switchSourceHome(target.manifest.sourceId.value))
                release.complete(Unit)
                assertEquals(SourceSessionOpenResult.SUPERSEDED, staleOpen.await())
                assertEquals(target.packageSha256, flow.operationPackage?.packageSha256)
                assertEquals(target.packageSha256, installer.activePackage?.packageSha256)
                assertEquals(listOf(first.manifest.sourceId.value, target.manifest.sourceId.value), opened)
                val recreated = SourceInstallController(context, library)
                recreated.restoreInstalled()
                assertEquals(target.packageSha256, recreated.activePackage?.packageSha256)
            } finally {
                release.complete(Unit)
                staleOpen.cancelAndJoin()
            }
        }
    }

    @Test
    fun home_switch_activates_signed_target_current_choice_is_noop_and_back_has_no_old_source_entry() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        val home = installSignedSwitchOverlay(installer, "source-switch-home")
        check(installer.activateInstalledSource(first.manifest.sourceId.value)?.manifest?.sourceId == first.manifest.sourceId)
        val openedSourceIds = mutableListOf<String>()
        controller { candidate ->
            openedSourceIds += candidate.manifest.sourceId.value
            FakeSession()
        }.use { flow ->
            flow.open(first)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, navController)

            assertEquals(SourceHomeSwitchResult.OPENED_HOME, owner.switchSourceHome(home.manifest.sourceId.value))
            assertEquals(home.manifest.sourceId, installer.activePackage?.manifest?.sourceId)
            assertEquals(Routes.SourceHome, navController.currentDestination?.route)
            assertEquals(listOf(first.manifest.sourceId.value, home.manifest.sourceId.value), openedSourceIds)

            assertEquals(SourceHomeSwitchResult.CURRENT_SOURCE, owner.switchSourceHome(home.manifest.sourceId.value))
            assertEquals(listOf(first.manifest.sourceId.value, home.manifest.sourceId.value), openedSourceIds)

            assertTrue(navController.popBackStack())
            assertEquals(Routes.Browse, navController.currentDestination?.route)
        }
    }

    @Test
    fun search_only_signed_target_replaces_home_with_scoped_search_without_back_accumulation() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        val searchOnly = installSignedSwitchOverlay(installer, "source-switch-search")
        check(installer.activateInstalledSource(first.manifest.sourceId.value)?.manifest?.sourceId == first.manifest.sourceId)
        controller { FakeSession() }.use { flow ->
            flow.open(first)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, navController)

            assertEquals(SourceHomeSwitchResult.OPENED_SEARCH, owner.switchSourceHome(searchOnly.manifest.sourceId.value))
            assertEquals(searchOnly.manifest.sourceId, installer.activePackage?.manifest?.sourceId)
            assertEquals(Routes.Search, navController.currentDestination?.route)
            assertTrue(navController.popBackStack())
            assertEquals(Routes.Browse, navController.currentDestination?.route)
        }
    }
    @Test
    fun concurrent_source_choices_commit_in_order_without_interleaving_sessions_or_back_entries() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        val home = installSignedSwitchOverlay(installer, "source-switch-home")
        val searchOnly = installSignedSwitchOverlay(installer, "source-switch-search")
        check(installer.activateInstalledSource(first.manifest.sourceId.value)?.manifest?.sourceId == first.manifest.sourceId)
        val homeSessionOpening = CompletableDeferred<Unit>()
        val releaseHomeSession = CompletableDeferred<Unit>()
        controller { candidate ->
            if (candidate.manifest.sourceId == home.manifest.sourceId) {
                homeSessionOpening.complete(Unit)
                releaseHomeSession.await()
            }
            FakeSession()
        }.use { flow ->
            flow.open(first)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, navController)
            val chooseHome = async { owner.switchSourceHome(home.manifest.sourceId.value) }
            homeSessionOpening.await()
            val chooseSearch = async { owner.switchSourceHome(searchOnly.manifest.sourceId.value) }

            releaseHomeSession.complete(Unit)

            assertEquals(SourceHomeSwitchResult.OPENED_HOME, chooseHome.await())
            assertEquals(SourceHomeSwitchResult.OPENED_SEARCH, chooseSearch.await())
            assertEquals(searchOnly.manifest.sourceId, installer.activePackage?.manifest?.sourceId)
            assertEquals(Routes.Search, navController.currentDestination?.route)
            assertTrue(navController.popBackStack())
            assertEquals(Routes.Browse, navController.currentDestination?.route)
        }
    }
    @Test
    fun failed_target_session_keeps_the_active_source_usable_during_preparation_and_after_failure() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        val home = installSignedSwitchOverlay(installer, "source-switch-home")
        check(installer.activateInstalledSource(first.manifest.sourceId.value)?.manifest?.sourceId == first.manifest.sourceId)
        val targetOpening = CompletableDeferred<Unit>()
        val failTargetOpen = CompletableDeferred<Unit>()
        val requestedSourceIds = mutableListOf<String>()
        controller { candidate ->
            if (candidate.manifest.sourceId == home.manifest.sourceId) {
                targetOpening.complete(Unit)
                failTargetOpen.await()
                throw IllegalStateException("fixture-target-open-failed")
            }
            FakeSession(detail = { requested ->
                requestedSourceIds += candidate.manifest.sourceId.value
                org.tsuyomi.shared.sourcecontract.SourceBookDetail(requested, null, emptyList(), null)
            })
        }.use { flow ->
            flow.open(first)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, navController)
            val switch = async { owner.switchSourceHome(home.manifest.sourceId.value) }
            targetOpening.await()

            assertTrue(flow.requestDetail(summary(first.manifest.sourceId.value, "kept-active-source", "Foreground")) is org.tsuyomi.feature.book.SourceBookState.Content)
            assertEquals(listOf(first.manifest.sourceId.value), requestedSourceIds)

            failTargetOpen.complete(Unit)
            assertEquals(SourceHomeSwitchResult.UNAVAILABLE, switch.await())
            assertTrue(flow.requestDetail(summary(first.manifest.sourceId.value, "still-active-source", "Foreground")) is org.tsuyomi.feature.book.SourceBookState.Content)
            assertEquals(listOf(first.manifest.sourceId.value, first.manifest.sourceId.value), requestedSourceIds)
            assertEquals(first.manifest.sourceId, installer.activePackage?.manifest?.sourceId)
            assertEquals(Routes.SourceHome, navController.currentDestination?.route)
        }
    }

    @Test
    fun back_during_target_preparation_prevents_activation_or_home_reentry() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        val home = installSignedSwitchOverlay(installer, "source-switch-home")
        check(installer.activateInstalledSource(first.manifest.sourceId.value)?.manifest?.sourceId == first.manifest.sourceId)
        val targetOpening = CompletableDeferred<Unit>()
        val releaseTarget = CompletableDeferred<Unit>()
        controller { candidate ->
            if (candidate.manifest.sourceId == home.manifest.sourceId) {
                targetOpening.complete(Unit)
                releaseTarget.await()
            }
            FakeSession()
        }.use { flow ->
            flow.open(first)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, navController)
            val switch = async { owner.switchSourceHome(home.manifest.sourceId.value) }
            targetOpening.await()

            assertTrue(navController.popBackStack())
            releaseTarget.complete(Unit)

            assertEquals(SourceHomeSwitchResult.UNAVAILABLE, switch.await())
            assertEquals(first.manifest.sourceId, installer.activePackage?.manifest?.sourceId)
            assertEquals(Routes.Browse, navController.currentDestination?.route)
        }
    }

    @Test
    fun pending_approval_blocks_source_switch_without_changing_the_active_source_or_navigation() = runBlocking(Dispatchers.Main) {
        val first = installFixture()
        val installer = SourceInstallController(context, library)
        installer.restoreInstalled()
        val home = installSignedSwitchOverlay(installer, "source-switch-home")
        check(installer.activateInstalledSource(first.manifest.sourceId.value)?.manifest?.sourceId == first.manifest.sourceId)
        val pendingArchive = assemblePendingSourceApproval()
        try {
            installer.prepare(android.net.Uri.fromFile(pendingArchive), context.contentResolver)
        } finally {
            pendingArchive.delete()
        }
        check(installer.state is BrowseUiState.Approval)
        controller { FakeSession() }.use { flow ->
            flow.open(first)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, navController)

            assertEquals(SourceHomeSwitchResult.UNAVAILABLE, owner.switchSourceHome(home.manifest.sourceId.value))
            assertEquals(first.manifest.sourceId, installer.activePackage?.manifest?.sourceId)
            assertEquals(Routes.SourceHome, navController.currentDestination?.route)
            assertTrue(installer.state is BrowseUiState.Approval)
        }
    }

    @Test
    fun removingUnavailableOtherSourceDoesNotPopCurrentSourceNavigation() = runBlocking(Dispatchers.Main) {
        val unavailable = installFixture()
        val installer = fixtureInstaller
        val foreground = installSignedSwitchOverlay(installer, "source-switch-home")
        java.io.File(context.noBackupFilesDir, "extensions/active/${unavailable.manifest.sourceId.value}.hxp").writeText("invalid archive")
        installer.refreshInstalled()
        controller { FakeSession() }.use { flow ->
            flow.open(foreground)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val entryId = navController.currentBackStackEntry?.id
            val owner = routeOwner(installer, flow, navController)
            assertTrue(owner.uninstallSource(unavailable.manifest.sourceId.value, installer.managementRevision))
            assertEquals(entryId, navController.currentBackStackEntry?.id)
            assertEquals(Routes.SourceHome, navController.currentDestination?.route)
            assertEquals(foreground.packageSha256, flow.operationPackage?.packageSha256)
        }
    }

    @Test
    fun navigationAwayDuringCommittedRemovalIsNotPoppedByItsCompletion() = runBlocking(Dispatchers.Main) {
        val installed = installFixture()
        val installer = fixtureInstaller
        val navController = navigationController()
        controller {
            object : SourceFlowSession by FakeSession() {
                override fun close() { navController.navigate(Routes.Library) }
            }
        }.use { flow ->
            flow.open(installed)
            navController.navigate(Routes.SourceHome)
            val owner = routeOwner(installer, flow, navController)
            assertTrue(owner.uninstallSource(installed.manifest.sourceId.value, installer.managementRevision))
            assertEquals(Routes.Library, navController.currentDestination?.route)
            assertEquals(null, flow.operationPackage)
        }
    }

    @Test
    fun staleUninstallConfirmationReportsTargetWithoutRetiringSessionOrNavigation() = runBlocking(Dispatchers.Main) {
        val installed = installFixture()
        val installer = fixtureInstaller
        val staleRevision = installer.managementRevision
        installer.refreshInstalled()
        val sourceId = installed.manifest.sourceId.value
        val availability = library.sourceAvailability(sourceId)
        controller { FakeSession() }.use { flow ->
            flow.open(installed)
            val session = flow.sourceMediaSession(installed)
            val navController = navigationController()
            navController.navigate(Routes.SourceHome)
            val entryId = navController.currentBackStackEntry?.id
            val owner = routeOwner(installer, flow, navController)
            org.junit.Assert.assertFalse(owner.uninstallSource(sourceId, staleRevision))
            assertEquals(sourceId, (installer.state as BrowseUiState.Failure).staleUninstallSourceId)
            assertEquals(availability, library.sourceAvailability(sourceId))
            org.junit.Assert.assertSame(session, flow.sourceMediaSession(installed))
            assertEquals(entryId, navController.currentBackStackEntry?.id)
            assertTrue(java.io.File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp").exists())
            // Dismissal preserves the current projection; a newly requested confirmation can remove it.
            installer.dismissFailure()
            assertTrue(owner.uninstallSource(sourceId, installer.managementRevision))
            assertEquals(Routes.Browse, navController.currentDestination?.route)
            assertEquals(null, flow.operationPackage)
        }
    }

    private fun routeOwner(
        installer: SourceInstallController,
        flow: SourceFlowController,
        navController: NavHostController,
    ) = SourceRouteOwner(
        installer = installer,
        flow = flow,
        coverCache = SourceCoverCache(context),
        navController = navController,
        requestImportAction = {},
        library = library,
        onLibraryChanged = {},
    )

    private fun navigationController(): NavHostController = NavHostController(context).apply {
        navigatorProvider.addNavigator(ComposeNavigator())
        graph = createGraph(startDestination = Routes.Browse) {
            composable(Routes.Browse) {}
            composable(Routes.Library) {}
            composable(Routes.SourceHome) {}
            composable(Routes.Search) {}
        }
    }
}
