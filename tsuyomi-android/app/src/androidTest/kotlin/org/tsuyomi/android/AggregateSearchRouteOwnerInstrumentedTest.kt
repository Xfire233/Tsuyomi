/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.layout.TsuyomiWindowSize
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.CredentialStorageError
import org.tsuyomi.core.security.CredentialStorageException
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.feature.browse.BrowseUiState
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.feature.search.*
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val SYNTHETIC_POST_SEARCH_URL = "https://www.wenku8.net/modules/article/search.php?fixture=read-only-post"
private const val SYNTHETIC_POST_SEARCH_BODY =
    "searchtype=articlename&searchkey=fixture-post-body&page=1&fixture_token=synthetic-post-only"

@RunWith(AndroidJUnit4::class)
internal class AggregateSearchRouteOwnerInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    private val tagUsage get() = SourceHomeTagUsage(context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE))
    private fun owner(provider: SourceSearchSessionProvider, saved: SavedStateHandle = SavedStateHandle()) =
        SourceSearchRouteOwner(provider, saved, SourceSearchStore(context), tagUsage)
    private fun page(request: SourceSearchRequest, id: String = "100", cursor: String? = null) =
        SourceSearchPage(request.sourceId, request.requestId, listOf(summary(request.sourceId, id, request.value)), cursor)
    private fun additional(pkg: VerifiedHxpPackage, suffix: Int): VerifiedHxpPackage = VerifiedHxpPackage(
        manifest = pkg.manifest.copy(sourceId = SourceId("org.tsuyomi.search$suffix"), displayName = "Source $suffix"),
        packageSha256 = suffix.toString().padStart(64, '0'), publisherFingerprint = pkg.publisherFingerprint,
        publisherTrust = pkg.publisherTrust, archiveBytes = pkg.archiveBytes, entryModuleBytes = pkg.readVerifiedEntryModule())

    private suspend fun installSearchFixture(installer: SourceInstallController, successfulSibling: Boolean = false, snapshotContinuation: Boolean = false, syntheticV2: Boolean = false): VerifiedHxpPackage {
        val id = AggregateSearchFixtureArchive.SourceId + when {
            successfulSibling -> ".sibling"
            syntheticV2 -> ".v2"
            else -> ""
        }
        val archive = AggregateSearchFixtureArchive.assemble(context, id, successfulSibling, snapshotContinuation, syntheticV2)
        try {
            installer.prepare(Uri.fromFile(archive), context.contentResolver)
            check(installer.state is BrowseUiState.Approval)
            installer.approve(allowDowngrade = false, allowUnsignedRisk = true)
            check(installer.state is BrowseUiState.Installed)
            return requireNotNull(installer.activePackage)
        } finally { archive.delete() }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun search_detail_back_keeps_the_same_book_and_query_in_all_standard_layouts() {
        val pkg = runBlocking { withTimeout(15_000) { installFixture().also { fixtureInstaller.restoreInstalled() } } }
        val sourceId = pkg.manifest.sourceId.value
        val books = List(36) { index ->
            val id = (8100 + index).toString()
            summary(sourceId, id, "检索样本$id")
        }
        val anchor = books[12]
        val pages = AggregateSearchTestProvider(listOf(pkg)) { request ->
            SourceSearchPage(request.sourceId, request.requestId, books)
        }
        val application = context.applicationContext as TsuyomiApplication
        val models = ViewModelStore()
        val covers = SourceCoverCache(context, library = library)
        val libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        controller {
            FakeSession(detail = {
                check(it.identity == anchor.identity)
                SourceBookDetail(anchor, "检索详情简介", listOf("样本"), "连载")
            }, directoryResult = { id ->
                check(id == anchor.identity.remoteBookId)
                SourceDirectory(anchor.identity, listOf(SourceChapter("1", "第一章", "https://www.wenku8.net/novel/8/$id/1.htm")))
            })
        }.use { flow ->
            try {
                runComposeUiTest {
                    val localBook = runOnUiThread { LocalBookFlow(application, SavedStateHandle()).also { models.put("local", it) } }
                    val imports = runOnUiThread { PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("imports", it) } }
                    lateinit var nav: NavHostController
                    lateinit var routes: SourceRouteOwner
                    setContent {
                        DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                            nav = rememberNavController()
                            routes = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}, pages) }
                            CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                                TsuyomiWindowSize(412, 892), { _, _ -> }, { _, _, _ -> })) {
                                NavHost(nav, startDestination = Routes.Search,
                                    enterTransition = { org.tsuyomi.core.ui.components.TsuyomiNavigationEnter },
                                    exitTransition = { org.tsuyomi.core.ui.components.TsuyomiNavigationExit },
                                    popEnterTransition = { androidx.compose.animation.EnterTransition.None },
                                    popExitTransition = { androidx.compose.animation.ExitTransition.None }) {
                                    sourceRoutes(nav, routes, libraryFlow, PortableReaderPreferences(flow = "scroll"), {},
                                        { _, _, _, _, _ -> }, { _, _, _ -> }, {}, localBook, imports, sourceHomeList = { false })
                                }
                            }
                        } }
                    }
                    val entry = runOnIdle { requireNotNull(nav.currentBackStackEntry) }
                    val search = runOnUiThread { sourceSearchRouteOwner(entry, routes) }
                    val resultId = runBlocking(Dispatchers.Main) {
                        withTimeout(10_000) {
                            search.initialize()
                            search.handle(SearchAction.SetLayout(SearchLayout.GRID))
                            search.handle(SearchAction.EditQuery("检索样本"))
                            search.submit()
                            requireNotNull(search.uiState.resultSetId)
                        }
                    }
                    for (layout in listOf(SearchLayout.GRID, SearchLayout.LIST, SearchLayout.COMPACT)) {
                        if (layout != SearchLayout.GRID) runBlocking(Dispatchers.Main) { search.handle(SearchAction.SetLayout(layout)) }
                        waitForIdle()
                        val results = onNodeWithTag("search-results-scroll")
                        if (layout == SearchLayout.GRID) results.performScrollToKey("$sourceId:${anchor.identity.remoteBookId}")
                        val target = onNode(hasContentDescription(anchor.title, substring = true) and hasClickAction())
                        fun awaitResults() {
                            waitUntil(timeoutMillis = 10_000) {
                                runOnUiThread {
                                    nav.currentBackStackEntry === entry && search.uiState.phase == SearchPhase.COMPLETE && search.layout.value == layout
                                } && target.isDisplayed()
                            }
                            waitForIdle()
                            results.assertIsDisplayed()
                            target.assertIsDisplayed().assertIsEnabled()
                            runOnUiThread {
                                assertSame(search, sourceSearchRouteOwner(entry, routes))
                                assertEquals(resultId, search.uiState.resultSetId)
                                assertEquals(books, search.uiState.items)
                                assertEquals(1, pages.requests.size)
                            }
                        }
                        awaitResults()
                        val bounds = target.fetchSemanticsNode().boundsInRoot
                        target.performTouchInput { click() }
                        waitUntil(timeoutMillis = 10_000) {
                            runOnUiThread {
                                nav.currentDestination?.route == Routes.Detail && flow.selectedBook?.identity == anchor.identity
                            } && onNodeWithTag("detail-identity-module").isDisplayed() &&
                                onNodeWithTag("detail-chapter-1").isDisplayed()
                        }
                        waitForIdle()
                        androidx.test.espresso.Espresso.pressBack()
                        awaitResults()
                        assertEquals(bounds, target.fetchSemanticsNode().boundsInRoot)
                    }
                }
            } finally {
                runBlocking(Dispatchers.Main.immediate) { models.clear(); covers.clear() }
            }
        }
    }

    @Test fun installed_search_captures_source_revision_before_waiting_for_global_job_slot() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer)
        val second = installSearchFixture(installer, successfulSibling = true)
        val other = second.manifest.sourceId.value
        val installed = InstalledSourceSearchSessionProvider(context, library, installer)
        val twoPages = CompletableDeferred<Unit>()
        val threePages = CompletableDeferred<Unit>()
        val queuedCaptured = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pageCount = AtomicInteger()
        var capturing = false
        var captures = 0
        val provider = object : SourceSearchSessionProvider by installed {
            override suspend fun installed() = listOf(first, second)
            override suspend fun evidence(sourceId: String): UpdateSource? {
                val evidence = installed.evidence(sourceId)
                if (capturing && sourceId == other && ++captures == 2) {
                    checkNotNull(evidence) { "The queued sibling must capture an installed source lease" }
                    // Keep the captured sibling from taking the third slot before the unaffected page does.
                    threePages.await()
                    queuedCaptured.complete(Unit)
                }
                return evidence
            }
            override suspend fun open(source: UpdateSource, admission: suspend (SourceSearchRequest) -> Unit): SourceSearchSession {
                val session = installed.open(source, admission)
                return object : SourceSearchSession by session {
                    override suspend fun page(request: SourceSearchRequest): SourceSearchPage {
                        val page = session.page(request)
                        when (pageCount.incrementAndGet()) {
                            2 -> twoPages.complete(Unit)
                            3 -> threePages.complete(Unit)
                        }
                        withContext(NonCancellable) { release.await() }
                        return page
                    }
                }
            }
        }
        Phase2SourceGateway.resetOperationCounts()
        owner(provider).use { older -> owner(provider).use { newer ->
            older.initialize(); newer.initialize()
            older.handle(SearchAction.EditQuery("fixture")); newer.handle(SearchAction.EditQuery("fixture"))
            capturing = true
            try {
                val firstQuery = async { older.submit() }
                withTimeout(10_000) { twoPages.await() }
                val queuedQuery = async { newer.submit() }
                withTimeout(10_000) { threePages.await(); queuedCaptured.await() }
                library.setSourceEnabled(other, false); library.setSourceEnabled(other, true)
                release.complete(Unit)
                withTimeout(10_000) { firstQuery.await(); queuedQuery.await() }
                assertEquals("The queued old child must never dispatch after source ABA", 3, Phase2SourceGateway.searchRequestCount())
                assertTrue(newer.uiState.items.isNotEmpty())
                assertTrue(newer.uiState.items.all { it.identity.sourceId == first.manifest.sourceId.value })
                assertFalse(newer.uiState.statuses.single { it.sourceId == other }.retryAvailable)
            } finally { release.complete(Unit) }
        } }
    }

    @Test fun installed_source_options_preserve_cache_and_pull_only_search_authority_without_reenable_requests() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer)
        val second = installSearchFixture(installer, successfulSibling = true)
        val id = first.manifest.sourceId.value
        val other = second.manifest.sourceId.value
        val provider = InstalledSourceSearchSessionProvider(context, library, installer)
        val saved = SavedStateHandle()
        val store = SourceSearchStore(context)
        Phase2SourceGateway.resetOperationCounts()
        owner(provider, saved).use { search ->
            search.handle(SearchAction.EditQuery("fixture")); search.submit()
            val original = requireNotNull(provider.evidence(id))
            val key = SourceSearchStore.cacheKey(search.uiState.draft, original)
            assertNotNull(withContext(Dispatchers.IO) { store.read(key) })
            library.setFavoritesPullEnabled(id, false)
            search.revalidateLeases()
            assertTrue(provider.isCurrent(original))
            search.loadMore()
            assertEquals(3, Phase2SourceGateway.searchRequestCount())
            library.setSourceEnabled(id, false)
            search.revalidateLeases()
            assertEquals(2, search.uiState.statuses.single { it.sourceId == id }.itemCount)
            assertFalse(search.uiState.statuses.single { it.sourceId == id }.retryAvailable)
            assertTrue(search.uiState.items.any { it.identity.sourceId == other })
            assertNotNull(withContext(Dispatchers.IO) { store.read(key) })
            owner(provider, saved).use { restored ->
                restored.initialize()
                assertTrue(restored.uiState.items.any { it.identity.sourceId == id })
                assertTrue(restored.uiState.sources.single { it.sourceId == id }.unavailableReason.orEmpty().contains("停用"))
            }
            library.setSourceEnabled(id, true)
            search.revalidateLeases()
            assertEquals("Re-enable and restoration are inert", 3, Phase2SourceGateway.searchRequestCount())
            assertFalse("An off/on cycle cannot renew the captured child", provider.isCurrent(original))
            assertEquals(key, SourceSearchStore.cacheKey(search.uiState.draft, requireNotNull(provider.evidence(id))))
        }
    }

    @Test fun disabled_installed_search_has_zero_transport_until_explicit_submission_after_reenable() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val pkg = installSearchFixture(installer)
        val id = pkg.manifest.sourceId.value
        library.setSourceEnabled(id, false)
        Phase2SourceGateway.resetOperationCounts()
        owner(InstalledSourceSearchSessionProvider(context, library, installer)).use { search ->
            search.initialize(); search.handle(SearchAction.EditQuery("fixture")); search.submit()
            assertEquals(SearchPhase.ZERO_ELIGIBLE, search.uiState.phase)
            assertTrue(search.uiState.items.isEmpty())
            assertEquals(0, Phase2SourceGateway.searchRequestCount())
            library.setSourceEnabled(id, true)
            search.revalidateLeases()
            assertEquals(0, Phase2SourceGateway.searchRequestCount())
            search.submit()
            assertEquals(1, Phase2SourceGateway.searchRequestCount())
            assertTrue(search.uiState.items.isNotEmpty())
        }
    }

    @Test fun installed_source_aba_rejects_suspended_and_final_cache_commit_without_retiring_sibling() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer)
        val second = installSearchFixture(installer, successfulSibling = true)
        val id = first.manifest.sourceId.value
        val other = second.manifest.sourceId.value
        val installed = InstalledSourceSearchSessionProvider(context, library, installer)
        for (lateCommit in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val sibling = CompletableDeferred<Unit>()
            val retireAtCommit = java.util.concurrent.atomic.AtomicBoolean()
            val retiredAfterCurrentCheck = java.util.concurrent.atomic.AtomicBoolean()
            val baseline = if (lateCommit) listOf(summary(id, "retained-before-aba", "Previously admitted result")) else null
            val provider = object : SourceSearchSessionProvider by installed {
                override suspend fun open(source: UpdateSource, admission: suspend (SourceSearchRequest) -> Unit): SourceSearchSession {
                    val session = installed.open(source, admission)
                    return object : SourceSearchSession by session {
                        override suspend fun page(request: SourceSearchRequest): SourceSearchPage {
                            val result = session.page(request)
                            if (request.sourceId == id && !lateCommit) {
                                entered.complete(Unit)
                                withContext(NonCancellable) { release.await() }
                            }
                            if (request.sourceId == other) sibling.complete(Unit)
                            return result
                        }
                    }
                }
                override suspend fun cacheAuthorityMatches(source: UpdateSource): Boolean {
                    val current = installed.cacheAuthorityMatches(source)
                    if (source.lease.sourceId == id && retireAtCommit.compareAndSet(true, false)) {
                        assertTrue("Retirement must happen after a successful installed authority check", current)
                        library.setSourceEnabled(id, false); library.setSourceEnabled(id, true)
                        retiredAfterCurrentCheck.set(true)
                    }
                    return current
                }
            }
            val saved = SavedStateHandle()
            val store = SourceSearchStore(context)
            owner(provider, saved).use { search ->
                search.handle(SearchAction.EditQuery(if (lateCommit) "late-cache-option" else "late-page-option"))
                val captured = requireNotNull(installed.evidence(id))
                val key = SourceSearchStore.cacheKey(search.uiState.draft, captured)
                if (baseline != null) {
                    withContext(Dispatchers.IO) { store.write(key, baseline) }
                    assertEquals(baseline, withContext(Dispatchers.IO) { store.read(key) })
                    retireAtCommit.set(true)
                }
                val pending = async { search.submit() }
                if (!lateCommit) {
                    withTimeout(10_000) { entered.await(); sibling.await() }
                    library.setSourceEnabled(id, false); library.setSourceEnabled(id, true)
                    release.complete(Unit)
                }
                withTimeout(10_000) { pending.await() }
                assertTrue(search.uiState.items.any { it.identity.sourceId == other })
                assertEquals("Only retirement before page admission may reject the visible page", lateCommit,
                    search.uiState.items.any { it.identity.sourceId == id })
                assertFalse(search.uiState.statuses.single { it.sourceId == id }.retryAvailable)
                assertEquals(lateCommit, retiredAfterCurrentCheck.get())
                assertEquals("ABA after the current check must preserve the original disk partition", baseline,
                    withContext(Dispatchers.IO) { store.read(key) })
                assertEquals(key, SourceSearchStore.cacheKey(search.uiState.draft, requireNotNull(installed.evidence(id))))
            }
            owner(provider, saved).use { restored ->
                restored.initialize()
                assertTrue(restored.uiState.items.isNotEmpty())
                assertTrue(restored.uiState.items.any { it.identity.sourceId == other })
                assertTrue("An older cache is not an admitted result of this invocation",
                    restored.uiState.items.none { it.identity.sourceId == id })
            }
        }
    }

    @Test fun admitted_search_cache_move_serializes_source_aba_through_the_actual_route() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer)
        val second = installSearchFixture(installer, successfulSibling = true)
        val id = first.manifest.sourceId.value
        val other = second.manifest.sourceId.value
        val installed = InstalledSourceSearchSessionProvider(context, library, installer)
        val captured = requireNotNull(installed.evidence(id))
        val produced = CompletableDeferred<List<SourceBookSummary>>()
        val publicationEntered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val pause = java.util.concurrent.atomic.AtomicBoolean(true)
        val provider = object : SourceSearchSessionProvider by installed {
            override suspend fun open(source: UpdateSource, admission: suspend (SourceSearchRequest) -> Unit): SourceSearchSession {
                val session = installed.open(source, admission)
                return object : SourceSearchSession by session {
                    override suspend fun page(request: SourceSearchRequest): SourceSearchPage {
                        val page = session.page(request)
                        if (request.sourceId == id) produced.complete(page.items)
                        return page
                    }
                }
            }
            override suspend fun publishCache(source: UpdateSource, commit: () -> Unit) {
                installed.publishCache(source) {
                    assertNotSame("Final cache replacement must not run on Main", android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                    if (source.lease.sourceId == id && pause.compareAndSet(true, false)) {
                        // The production publisher has completed its real preflight and entered
                        // its final publication scope. The original route/move closure follows.
                        publicationEntered.complete(Unit)
                        check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    commit()
                }
            }
        }
        val store = SourceSearchStore(context)
        val saved = SavedStateHandle()
        try {
            owner(provider, saved).use { search ->
                search.handle(SearchAction.EditQuery("serialized-cache-option"))
                val key = SourceSearchStore.cacheKey(search.uiState.draft, captured)
                val baseline = listOf(summary(id, "retained-before-admission", "Previously admitted result"))
                withContext(Dispatchers.IO) { store.write(key, baseline) }
                assertEquals(baseline, withContext(Dispatchers.IO) { store.read(key) })
                coroutineScope {
                    // This coordinator never needs Main while the actual commit callback is held.
                    val observation = async(Dispatchers.IO) {
                        try {
                            withTimeout(10_000) { publicationEntered.await() }
                            val setters = async(start = CoroutineStart.UNDISPATCHED) {
                                requireNotNull(library.setSourceEnabled(id, false))
                                requireNotNull(library.setSourceEnabled(id, true))
                            }
                            val completedBeforeMove = try {
                                withTimeoutOrNull(500) { setters.await(); true } == true
                            } finally {
                                release.countDown()
                            }
                            withTimeout(10_000) { setters.await() }
                            completedBeforeMove
                        } finally {
                            release.countDown()
                        }
                    }
                    val publication = async { search.submit() }
                    try {
                        val completedBeforeMove = withTimeout(30_000) { observation.await() }
                        withTimeout(30_000) { publication.await() }
                        assertFalse("Source-option setters must wait for the actual cache move and transaction", completedBeforeMove)
                    } finally {
                        release.countDown()
                        publication.cancel(); observation.cancel()
                    }
                }
                val expected = withTimeout(10_000) { produced.await() }
                assertTrue(expected.isNotEmpty())
                assertNotEquals(baseline, expected)
                assertEquals(expected, withContext(Dispatchers.IO) { store.read(key) })
                val current = requireNotNull(installed.evidence(id))
                assertEquals(captured.lease.sourceEnabledRevision + 2, current.lease.sourceEnabledRevision)
                assertEquals(key, SourceSearchStore.cacheKey(search.uiState.draft, current))
                assertTrue(search.uiState.items.any { it.identity.sourceId == other })
                owner(provider, saved).use { restored ->
                    restored.initialize()
                    assertEquals(expected, restored.uiState.items.filter { it.identity.sourceId == id })
                    assertTrue(restored.uiState.items.any { it.identity.sourceId == other })
                }
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun same_cookie_names_changed_account_values_retire_only_affected_search_authority() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer)
        val second = installSearchFixture(installer, successfulSibling = true)
        val firstId = first.manifest.sourceId.value; val secondId = second.manifest.sourceId.value
        val sessions = VerifiedBrowserSessionStore(context)
        val partition = SourceCredentialPartition(firstId, HttpsOrigin("https://www.wenku8.net"))
        sessions.put(partition, VerifiedBrowserSession("fixture_session=account-a", "search-fixture-agent"))
        val cookiePartition = requireNotNull(sessions.getSnapshot(partition)).cachePartitionId
        val provider = InstalledSourceSearchSessionProvider(context, library, installer)
        val before = requireNotNull(provider.evidence(firstId))
        val saved = SavedStateHandle(); val store = SourceSearchStore(context)
        Phase2SourceGateway.resetOperationCounts()
        SourceSearchRouteOwner(provider, saved, store, tagUsage).use { search ->
            search.handle(SearchAction.EditQuery("fixture")); search.submit()
            val beforeKey = SourceSearchStore.cacheKey(search.uiState.draft, before)
            assertNotNull(withContext(Dispatchers.IO) { store.read(beforeKey) })
            sessions.put(partition, VerifiedBrowserSession("fixture_session=account-b", "search-fixture-agent"))
            assertEquals(cookiePartition, requireNotNull(sessions.getSnapshot(partition)).cachePartitionId)
            val after = requireNotNull(provider.evidence(firstId))
            assertFalse(before.lease.credentialRevision == after.lease.credentialRevision)
            assertFalse(beforeKey == SourceSearchStore.cacheKey(search.uiState.draft, after))
            search.revalidateLeases()
            assertEquals(SearchPhase.EXPIRED, search.uiState.phase)
            assertTrue(search.uiState.statuses.single { it.sourceId == firstId }.message.orEmpty().contains("失效"))
            assertEquals(2, search.uiState.statuses.single { it.sourceId == secondId }.itemCount)
            assertEquals(2, Phase2SourceGateway.searchRequestCount())
            search.loadMore()
            assertEquals(3, Phase2SourceGateway.searchRequestCount())
            assertEquals(second.packageSha256, installer.activePackage?.packageSha256)
        }
        SourceSearchRouteOwner(provider, saved, store, tagUsage).use { restored ->
            restored.initialize()
            assertTrue(restored.uiState.items.isNotEmpty())
            assertTrue(restored.uiState.items.all { it.identity.sourceId == secondId })
        }
    }

    @Test fun search_authority_memo_authenticates_same_iv_corruption_and_observes_deletion() = runBlocking(Dispatchers.Main) {
        val pkg = installSearchFixture(SourceInstallController(context, library))
        val origin = pkg.manifest.capabilities.cookies.origins.sortedBy { it.canonical }.first()
        val partition = SourceCredentialPartition(pkg.manifest.sourceId.value, origin)
        val credentials = (context.applicationContext as TsuyomiApplication).sourceCredentials
        val sessions = VerifiedBrowserSessionStore(credentials)
        sessions.put(partition, VerifiedBrowserSession("fixture_session=account-a", "search-fixture-agent"))
        val revision = SourceGatewayFactory.credentialStorageRevision(context, pkg)
        val authority = SourceGatewayFactory.searchCredentialAuthority(context, pkg)
        assertNotEquals("anonymous", authority)
        assertEquals(authority, SourceGatewayFactory.searchCredentialAuthority(context, pkg))
        val recordName = SourceSearchStore.digest("${partition.sourceId}\u0000${partition.origin.value}") + ".record"
        val record = java.io.File(credentials.noBackupDirectory(), recordName)
        credentials.withExclusiveAccess {
            val changed = record.readBytes().apply { val index = size - 17; this[index] = (this[index].toInt() xor 1).toByte() }
            record.writeBytes(changed)
            credentials.invalidateMemoryCache(partition)
        }

        assertNotEquals(revision, SourceGatewayFactory.credentialStorageRevision(context, pkg))
        assertTrue("An unauthenticated revision probe must not delete a record", record.exists())
        val failure = try {
            SourceGatewayFactory.searchCredentialAuthority(context, pkg)
            throw AssertionError("Changed ciphertext must not reuse the authenticated authority memo")
        } catch (failure: CredentialStorageException) { failure }
        assertEquals(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED, failure.error)
        assertFalse(record.exists())
        assertNull(sessions.recordRevision(partition))
        assertEquals("anonymous", SourceGatewayFactory.searchCredentialAuthority(context, pkg))

        sessions.put(partition, VerifiedBrowserSession("fixture_session=account-b", "search-fixture-agent"))
        val replacement = SourceGatewayFactory.searchCredentialAuthority(context, pkg)
        assertNotEquals("anonymous", replacement)
        assertNotEquals(authority, replacement)
        assertTrue(sessions.delete(partition))
        assertEquals("anonymous", SourceGatewayFactory.searchCredentialAuthority(context, pkg))
    }

    @Test fun no_cookie_snapshot_later_native_pages_never_persist_captured_lineage() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val pkg = installSearchFixture(installer, snapshotContinuation = true)
        val provider = InstalledSourceSearchSessionProvider(context, library, installer)
        val source = requireNotNull(provider.evidence(pkg.manifest.sourceId.value))
        val store = SourceSearchStore(context); val saved = SavedStateHandle()
        Phase2SourceGateway.resetOperationCounts()
        SourceSearchRouteOwner(provider, saved, store, tagUsage).use { search ->
            search.handle(SearchAction.EditQuery("login")); search.submit()
            val binding = requireNotNull(search.verification(pkg.manifest.sourceId.value))
            val paused = requireNotNull(binding.paused)
            val html = context.assets.open("search.html").bufferedReader().use { it.readText() }
            assertTrue(search.resume(binding, CapturedVerifiedPage(paused.networkRequest.url, paused.networkRequest.url, html)).accepted)
            assertTrue(search.uiState.canLoadMore)
            search.loadMore()
            assertEquals(2, Phase2SourceGateway.searchRequestCount())
            assertEquals(SearchPhase.COMPLETE, search.uiState.phase)
            assertNull(withContext(Dispatchers.IO) { store.read(SourceSearchStore.cacheKey(search.uiState.draft, source)) })
        }
        SourceSearchRouteOwner(provider, saved, store, tagUsage).use { restored ->
            restored.initialize()
            assertTrue(restored.uiState.items.isEmpty())
            assertEquals(2, Phase2SourceGateway.searchRequestCount())
        }
    }

    @Test fun installed_v1_no_cookie_snapshot_consumes_once_without_transport_or_anonymous_cache() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val pkg = installSearchFixture(installer)
        val provider = InstalledSourceSearchSessionProvider(context, library, installer)
        val store = SourceSearchStore(context)
        Phase2SourceGateway.resetOperationCounts()
        SourceSearchRouteOwner(provider, SavedStateHandle(), store, tagUsage).use { search ->
            search.handle(SearchAction.EditQuery("login")); search.submit()
            val source = requireNotNull(provider.evidence(pkg.manifest.sourceId.value))
            val binding = requireNotNull(search.verification(pkg.manifest.sourceId.value))
            val paused = requireNotNull(binding.paused)
            assertEquals(0, paused.step)
            val html = context.assets.open("search.html").bufferedReader().use { it.readText() }
            val captured = CapturedVerifiedPage(paused.networkRequest.url, paused.networkRequest.url, html)
            assertTrue(search.resume(binding, captured).accepted)
            search.revalidateLeases()
            assertEquals(SearchPhase.COMPLETE, search.uiState.phase)
            assertEquals(2, search.uiState.items.size)
            assertEquals(1, Phase2SourceGateway.searchRequestCount())
            assertFalse(search.resume(binding, captured).accepted)
            assertEquals(1, Phase2SourceGateway.searchRequestCount())
            assertNotNull(search.packageFor(search.uiState.items.first()))
            val key = SourceSearchStore.cacheKey(search.uiState.draft, source)
            assertNull(withContext(Dispatchers.IO) { store.read(key) })
        }
    }

    @Test fun snapshot_cookie_save_retires_only_affected_child_preserving_other_page_and_canonical_detail() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer)
        val second = installSearchFixture(installer, successfulSibling = true)
        val firstId = first.manifest.sourceId.value; val secondId = second.manifest.sourceId.value
        val provider = InstalledSourceSearchSessionProvider(context, library, installer)
        val store = SourceSearchStore(context); val saved = SavedStateHandle()
        Phase2SourceGateway.resetOperationCounts()
        SourceSearchRouteOwner(provider, saved, store, tagUsage).use { search ->
            search.handle(SearchAction.EditQuery("login")); search.submit()
            val before = requireNotNull(provider.evidence(firstId))
            val binding = requireNotNull(search.verification(firstId)); val paused = requireNotNull(binding.paused)
            val html = context.assets.open("search.html").bufferedReader().use { it.readText() }
            assertTrue(search.resume(binding, CapturedVerifiedPage(paused.networkRequest.url, paused.networkRequest.url, html)).accepted)
            assertEquals(2, Phase2SourceGateway.searchRequestCount())
            VerifiedBrowserSessionStore(context).put(SourceCredentialPartition(firstId, HttpsOrigin("https://www.wenku8.net")),
                VerifiedBrowserSession("fixture_session=accepted", "search-fixture-agent"))
            search.revalidateLeases()
            assertEquals(SearchPhase.EXPIRED, search.uiState.phase)
            assertEquals(2, search.uiState.statuses.single { it.sourceId == secondId }.itemCount)
            assertTrue(search.uiState.canLoadMore)
            assertTrue(search.uiState.canResearch)
            assertNotNull(search.packageFor(search.uiState.items.first { it.identity.sourceId == firstId }))
            assertEquals(second.packageSha256, installer.activePackage?.packageSha256)
            assertNull(withContext(Dispatchers.IO) { store.read(SourceSearchStore.cacheKey(search.uiState.draft, before)) })
            search.loadMore()
            assertEquals(3, Phase2SourceGateway.searchRequestCount())
            assertEquals("已完成", search.uiState.statuses.single { it.sourceId == secondId }.message)
            assertTrue(search.uiState.statuses.single { it.sourceId == firstId }.message.orEmpty().contains("失效"))
            assertEquals(4, search.uiState.items.size)
        }
        SourceSearchRouteOwner(provider, saved, store, tagUsage).use { restored ->
            restored.initialize()
            assertEquals(2, restored.uiState.items.size)
            assertTrue(restored.uiState.items.all { it.identity.sourceId == secondId })
            assertEquals(3, Phase2SourceGateway.searchRequestCount())
        }
    }

    @Test fun installed_first_step_login_reacquires_only_failed_child_and_requires_explicit_retry() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer)
        val second = installSearchFixture(installer, successfulSibling = true)
        val firstId = first.manifest.sourceId.value
        val provider = InstalledSourceSearchSessionProvider(context, library, installer)
        Phase2SourceGateway.resetOperationCounts()
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("fixture-login-session")); search.submit()
            assertEquals("Successful sibling must be admitted before login recovery", 2,
                search.uiState.statuses.single { it.sourceId == second.manifest.sourceId.value }.itemCount)
            val binding = requireNotNull(search.verification(firstId))
            assertEquals(0, requireNotNull(binding.paused).step)
            VerifiedBrowserSessionStore(context).put(SourceCredentialPartition(firstId, HttpsOrigin("https://www.wenku8.net")),
                VerifiedBrowserSession("fixture_session=accepted", "search-fixture-agent"))
            search.credentialsReturned(binding)
            assertEquals(2, Phase2SourceGateway.searchRequestCount())
            assertTrue(search.uiState.statuses.single { it.sourceId == firstId }.retryAvailable)
            val returned = search.uiState.statuses.single { it.sourceId == firstId }
            assertNull(returned.failureReason)
            assertFalse(returned.verificationAvailable)
            assertTrue(returned.message.orEmpty().contains("登录已返回"))
            assertEquals(2, search.uiState.statuses.single { it.sourceId == second.manifest.sourceId.value }.itemCount)
            assertNull(search.verification(firstId)?.paused)
            search.retry(firstId)
            assertEquals(3, Phase2SourceGateway.searchRequestCount())
            assertEquals(4, search.uiState.items.size)
            assertTrue(search.uiState.canLoadMore)
            search.retry(firstId); assertEquals(3, Phase2SourceGateway.searchRequestCount())
            assertEquals(second.packageSha256, installer.activePackage?.packageSha256)
        }
    }

    @Test fun installed_v2_post_challenge_rejects_browser_snapshot_without_get_or_sibling_loss() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer, syntheticV2 = true)
        val second = installSearchFixture(installer, successfulSibling = true)
        val id = first.manifest.sourceId.value
        val other = second.manifest.sourceId.value
        assertEquals("Negotiation must not broaden origin, cookie, browser or write permissions",
            second.manifest.capabilities, first.manifest.capabilities)
        Phase2SourceGateway.resetOperationCounts()
        owner(InstalledSourceSearchSessionProvider(context, library, installer)).use { search ->
            search.handle(SearchAction.EditQuery("fixture-post-body")); search.submit()
            assertEquals(2, search.uiState.sources.single { it.sourceId == id }.descriptor?.schemaVersion)
            assertEquals(1, search.uiState.sources.single { it.sourceId == other }.descriptor?.schemaVersion)
            val sibling = search.uiState.items.toList()
            assertEquals(2, sibling.size)
            assertTrue(sibling.all { it.identity.sourceId == other })
            val binding = requireNotNull(search.verification(id))
            val paused = requireNotNull(binding.paused)
            assertEquals(0, paused.step)
            assertEquals(NetworkMethod.POST, paused.networkRequest.method)
            assertEquals(SYNTHETIC_POST_SEARCH_BODY, paused.networkRequest.utf8Body)
            assertNull("No bodyless browser GET may be bound to the challenged POST", binding.requestUrl)
            val transported = Phase2SourceGateway.syntheticPostSearchRequests()
            assertEquals(listOf(Phase2SourceGateway.SyntheticPostSearchRequest(id, SYNTHETIC_POST_SEARCH_URL,
                NetworkMethod.POST, SYNTHETIC_POST_SEARCH_BODY)), transported)

            // Exercise the actual installed session and SDK, not only the route's URL guard.
            // Even an apparently successful browser page cannot stand in for this POST response.
            val html = context.assets.open("search.html").bufferedReader().use { it.readText() }
            val result = search.resume(binding, CapturedVerifiedPage(paused.networkRequest.url, paused.networkRequest.url, html))
            assertFalse(result.accepted)
            assertEquals("post-requires-explicit-retry", result.diagnostic?.safeCode)
            assertEquals(transported, Phase2SourceGateway.syntheticPostSearchRequests())
            assertEquals(2, Phase2SourceGateway.searchRequestCount())
            assertEquals(sibling, search.uiState.items)
            assertEquals(2, search.uiState.statuses.single { it.sourceId == other }.itemCount)
            assertNull(search.verification(id))
            assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
            assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        }
    }

    @Test fun installed_v2_post_login_return_requires_explicit_exact_child_retry_and_preserves_sibling() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val first = installSearchFixture(installer, syntheticV2 = true)
        val second = installSearchFixture(installer, successfulSibling = true)
        val id = first.manifest.sourceId.value
        val other = second.manifest.sourceId.value
        Phase2SourceGateway.resetOperationCounts()
        owner(InstalledSourceSearchSessionProvider(context, library, installer)).use { search ->
            search.handle(SearchAction.EditQuery("fixture-post-body")); search.submit()
            val binding = requireNotNull(search.verification(id))
            val challenged = requireNotNull(binding.paused)
            assertEquals(NetworkMethod.POST, challenged.networkRequest.method)
            val sibling = search.uiState.items.toList()
            assertEquals(2, sibling.size)
            assertTrue(sibling.all { it.identity.sourceId == other })
            val firstRequests = Phase2SourceGateway.syntheticPostSearchRequests()
            assertEquals(listOf(Phase2SourceGateway.SyntheticPostSearchRequest(id, SYNTHETIC_POST_SEARCH_URL,
                NetworkMethod.POST, SYNTHETIC_POST_SEARCH_BODY)), firstRequests)

            putCredential(id) // Synthetic login-only return; no browser result is supplied.
            search.credentialsReturned(binding)
            search.revalidateLeases()
            assertEquals("Login return must not replay either child", 2, Phase2SourceGateway.searchRequestCount())
            assertEquals(firstRequests, Phase2SourceGateway.syntheticPostSearchRequests())
            assertEquals(sibling, search.uiState.items)
            val returned = search.uiState.statuses.single { it.sourceId == id }
            assertTrue(returned.retryAvailable)
            assertFalse(returned.verificationAvailable)
            assertNull(returned.failureReason)
            assertTrue(returned.message.orEmpty().contains("登录已返回"))
            assertNull(search.verification(id))

            // Changing only the draft cannot change the failed child's applied POST body.
            search.handle(SearchAction.EditQuery("not-the-applied-post"))
            search.handle(SearchAction.Retry(id))
            assertEquals(3, Phase2SourceGateway.searchRequestCount())
            assertEquals(firstRequests + firstRequests, Phase2SourceGateway.syntheticPostSearchRequests())
            assertEquals(sibling, search.uiState.items.filter { it.identity.sourceId == other })
            assertEquals(2, search.uiState.items.count { it.identity.sourceId == id })
            assertEquals(4, search.uiState.items.size)
            assertEquals("已完成", search.uiState.statuses.single { it.sourceId == id }.message)
            assertTrue(search.uiState.canLoadMore) // The untouched V1 sibling retains its next page.
            search.handle(SearchAction.Retry(id))
            assertEquals(3, Phase2SourceGateway.searchRequestCount())
            assertEquals(firstRequests + firstRequests, Phase2SourceGateway.syntheticPostSearchRequests())
            assertEquals(second.packageSha256, installer.activePackage?.packageSha256)
            assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
            assertEquals(0, Phase2SourceGateway.websiteMutationCount())
        }
    }

    @Test fun trusted_search_discovery_reads_all_installed_archives_after_browse_controller_recreation() = runBlocking(Dispatchers.Main) {
        val retained = SourceInstallController(context, library)
        val first = installSearchFixture(retained)
        retained.restoreInstalled()
        val provider = InstalledSourceSearchSessionProvider(context, library, retained)
        assertEquals(setOf(first.manifest.sourceId.value), provider.installed().map { it.manifest.sourceId.value }.toSet())
        val recreated = SourceInstallController(context, library)
        recreated.restoreInstalled()
        val second = installSearchFixture(recreated, successfulSibling = true)
        assertEquals(setOf(first.manifest.sourceId.value, second.manifest.sourceId.value),
            provider.installed().map { it.manifest.sourceId.value }.toSet())
        assertEquals(second.packageSha256, recreated.activePackage?.packageSha256)
        assertEquals(first.packageSha256, retained.activePackage?.packageSha256)
    }

    @Test fun scoped_search_reports_a_missing_source_only_after_discovery() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val provider = AggregateSearchTestProvider(listOf(pkg)) { page(it) }
        for (sourceId in listOf(pkg.manifest.sourceId.value, "org.tsuyomi.removed")) {
            owner(provider).use { search ->
                search.enterSource(sourceId)
                assertTrue(search.uiState.sources.none { it.unavailableReason != null })
                search.initialize()
                val option = search.uiState.sources.single { it.sourceId == sourceId }
                assertEquals(sourceId != pkg.manifest.sourceId.value, option.unavailableReason != null)
                assertEquals(setOf(sourceId), search.uiState.draft.selectedSourceIds)
            }
        }
        assertTrue(provider.requests.isEmpty())
    }

    @Test fun search_draft_is_route_scoped_and_never_queries_before_explicit_submit() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val provider = AggregateSearchTestProvider(listOf(pkg)) { page(it) }
        val saved = SavedStateHandle()
        owner(provider, saved).use { search ->
            search.initialize()
            search.handle(SearchAction.EditQuery("Wenku8"))
            assertTrue(provider.requests.isEmpty())
            assertEquals(SearchPhase.IDLE, search.uiState.phase)
            search.submit()
            assertEquals(1, provider.requests.size)
            search.handle(SearchAction.EditQuery("changed draft"))
            assertEquals("Wenku8", search.uiState.items.single().title)
            assertTrue(search.uiState.draftChanged)
            search.handle(SearchAction.SetLayout(SearchLayout.COMPACT))
        }
        owner(provider, saved).use { restored ->
            restored.initialize()
            assertEquals("changed draft", restored.uiState.draft.query)
            assertEquals(SearchLayout.COMPACT, restored.uiState.layout)
            assertEquals("Wenku8", restored.uiState.items.single().title)
            assertEquals(SearchPhase.EXPIRED, restored.uiState.phase)
            assertTrue(restored.uiState.canResearch)
            assertFalse(restored.uiState.canLoadMore)
            assertEquals(1, provider.requests.size)
        }
    }

    @Test fun serialized_search_state_restores_full_draft_and_history_without_replaying_retired_authority() = runBlocking(Dispatchers.Main) {
        val first = installFixture(); val second = additional(first, 2)
        val id = first.manifest.sourceId.value
        val period = SourceSearchFilter("period", "期间", SourceSearchFilterScope.COMMON,
            listOf("all", "day", "week", "month", "year").map { SourceSearchFilterOption(it, it) }, "all")
        val sort = SourceSearchFilter("sort", "排序", SourceSearchFilterScope.SOURCE,
            listOf("new", "old").map { SourceSearchFilterOption(it, it) }, "new")
        val packages = listOf(first, second)
        val descriptors = packages.associate { pkg -> pkg.manifest.sourceId.value to
            AggregateSearchTestProvider.descriptor(pkg.manifest.sourceId.value, listOf(period, sort)) }
        val original = AggregateSearchTestProvider(packages, descriptors) { page(it, id = "old-authority", cursor = "old-cursor") }
        val saved = SavedStateHandle()
        val applied = SearchDraft(query = "夜航 café 🌙", kind = SourceSearchKind.TITLE,
            selectedSourceIds = setOf(id), commonFilters = mapOf("period" to "week"),
            sourceFilters = mapOf(id to mapOf("sort" to "old")))
        val draft = applied.copy(query = "未提交草稿 Ω 🌙", commonFilters = mapOf("period" to "month"),
            sourceFilters = mapOf(id to mapOf("sort" to "new")))
        val history = owner(original, saved).use { search ->
            search.initialize(); search.enterSource(id)
            search.handle(SearchAction.SelectKind(SourceSearchKind.TITLE))
            search.handle(SearchAction.EditQuery(applied.query))
            search.handle(SearchAction.SetCommonFilter("period", "week"))
            search.handle(SearchAction.SetSourceFilter(id, "sort", "old"))
            assertTrue(original.requests.isEmpty())
            search.submit()
            assertEquals(applied, search.uiState.history.single().draft)
            assertTrue(search.uiState.canLoadMore)
            search.handle(SearchAction.EditQuery(draft.query))
            search.handle(SearchAction.SetCommonFilter("period", "month"))
            search.handle(SearchAction.SetSourceFilter(id, "sort", "new"))
            search.handle(SearchAction.SetLayout(SearchLayout.COMPACT))
            search.uiState.history
        }
        // Round-trip the owner-written values through bytes, not the original handle/object graph.
        // This is controller reconstruction, not SavedStateRegistry or OS process-death evidence.
        val snapshot = Bundle().apply {
            saved.keys().forEach { key -> putSerializable(key, saved.get<java.io.Serializable>(key)) }
        }
        val output = Parcel.obtain()
        val bytes = try { output.writeBundle(snapshot); output.marshall() } finally { output.recycle() }
        val input = Parcel.obtain()
        val restoredState = try {
            input.unmarshall(bytes, 0, bytes.size); input.setDataPosition(0)
            val bundle = requireNotNull(input.readBundle(SearchLayout::class.java.classLoader))
            @Suppress("DEPRECATION")
            SavedStateHandle(bundle.keySet().associateWith { bundle.get(it) })
        } finally { input.recycle() }
        val current = AggregateSearchTestProvider(packages, descriptors) { request ->
            SourceSearchPage(request.sourceId, request.requestId, listOf(summary(id, "current-authority", "当前权限结果")))
        }
        val oldAuthority = requireNotNull(original.leases[id])
        val currentAuthority = oldAuthority.copy(lease = oldAuthority.lease.copy(
            sourceGeneration = oldAuthority.lease.sourceGeneration + 1, credentialRevision = "reconstructed-account"))
        current.leases[id] = currentAuthority
        val store = SourceSearchStore(context)
        val oldKey = SourceSearchStore.cacheKey(applied, oldAuthority)
        val currentKey = SourceSearchStore.cacheKey(applied, currentAuthority)
        assertNotEquals(oldKey, currentKey)
        assertEquals("old-authority", withContext(Dispatchers.IO) { store.read(oldKey) }?.single()?.identity?.remoteBookId)
        owner(current, restoredState).use { restored ->
            assertEquals(draft, restored.uiState.draft)
            restored.initialize(); restored.initialize(); restored.revalidateLeases()
            assertEquals(draft, restored.uiState.draft)
            assertEquals(SearchLayout.COMPACT, restored.uiState.layout)
            assertEquals(history, restored.uiState.history)
            assertTrue(restored.uiState.items.isEmpty())
            assertFalse(restored.uiState.canLoadMore)
            restored.loadMore()
            assertTrue(current.requests.isEmpty())
            restored.handle(SearchAction.RestoreHistory(history.single().id))
            assertEquals(applied, restored.uiState.draft)
            assertTrue(current.requests.isEmpty())
            assertNull(withContext(Dispatchers.IO) { store.read(currentKey) })
            restored.handle(SearchAction.Submit)
            val request = current.requests.single()
            assertEquals(id, request.sourceId); assertEquals(applied.kind, request.kind)
            assertEquals(applied.query, request.value)
            assertEquals(mapOf("period" to "week", "sort" to "old"), request.filters)
            assertNull(request.cursor)
            assertEquals("当前权限结果", restored.uiState.items.single().title)
            assertEquals("current-authority", restored.uiState.items.single().identity.remoteBookId)
            assertEquals(restored.uiState.items, withContext(Dispatchers.IO) { store.read(currentKey) })
            assertEquals("old-authority", withContext(Dispatchers.IO) { store.read(oldKey) }?.single()?.identity?.remoteBookId)
            assertEquals(1, original.requests.size)
        }
    }

    @Test fun tag_shortcuts_and_explicit_tag_submit_share_usage_without_restore_or_retry_counts() = runBlocking(Dispatchers.Main) {
        val first = installFixture(); val second = additional(first, 2)
        val sourceId = first.manifest.sourceId.value
        val otherId = second.manifest.sourceId.value
        val provider = AggregateSearchTestProvider(listOf(first, second)) { page(it) }
        val preferences = context.getSharedPreferences("tag-search-test-${java.util.UUID.randomUUID()}", android.content.Context.MODE_PRIVATE)
        val usage = SourceHomeTagUsage(preferences)
        val tags = listOf(org.tsuyomi.source.extensionmanager.SourceTagReferenceV1("a", "甲"),
            org.tsuyomi.source.extensionmanager.SourceTagReferenceV1("b", "乙"))
        val saved = SavedStateHandle(); val store = SourceSearchStore(context)
        try {
            usage.recordSelection(sourceId, "甲")
            val beforeDraft = preferences.all
            SourceSearchRouteOwner(provider, saved, store, usage).use { search ->
                search.initialize()
                search.handle(SearchAction.SelectKind(SourceSearchKind.TAG))
                search.handle(SearchAction.EditQuery("乙"))
                assertEquals(beforeDraft, preferences.all)
                search.submitTag(BookIdentity.Remote(sourceId, "selected-book"), "乙")
                assertEquals(tags, usage.orderedReferences(sourceId, tags)) // Both counts are one; source order wins.
                assertEquals(tags, usage.orderedReferences(otherId, tags))
                assertEquals(setOf(sourceId), search.uiState.draft.selectedSourceIds)
                assertEquals(SourceSearchKind.TAG, provider.requests.single().kind)
                assertEquals("乙", provider.requests.single().value)
                val beforeReplay = preferences.all
                search.handle(SearchAction.Research)
                search.retry(sourceId)
                search.loadMore()
                assertEquals(beforeReplay, preferences.all)
            }
            val beforeRestore = preferences.all
            SourceSearchRouteOwner(provider, saved, store, usage).use { restored ->
                restored.initialize()
                assertEquals(beforeRestore, preferences.all)
                restored.handle(SearchAction.Submit)
                assertEquals(listOf(tags[1], tags[0]), usage.orderedReferences(sourceId, tags))
                assertEquals(tags, usage.orderedReferences(otherId, tags))
            }
        } finally {
            preferences.edit().clear().commit()
        }
    }

    @Test fun repeated_submit_while_search_is_running_issues_one_source_request() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val provider = AggregateSearchTestProvider(listOf(pkg)) { entered.complete(Unit); release.await(); page(it) }
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("same"))
            val first = async { search.submit() }
            entered.await()
            search.submit()
            assertEquals(1, provider.requests.size)
            release.complete(Unit); first.await()
            search.submit()
            assertEquals(1, provider.requests.size)
            assertEquals("same", search.uiState.items.single().title)
        }
    }

    @Test fun cancelled_route_search_settles_without_late_admission_or_restore_replay() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val provider = AggregateSearchTestProvider(listOf(pkg)) {
            entered.complete(Unit); withContext(NonCancellable) { release.await() }; page(it)
        }
        val saved = SavedStateHandle()
        owner(provider, saved).use { search ->
            search.handle(SearchAction.EditQuery("cancel"))
            val pending = async { search.submit() }
            entered.await(); search.cancel(); release.complete(Unit); pending.join()
            assertEquals(SearchPhase.CANCELLED, search.uiState.phase)
            assertTrue(search.uiState.items.isEmpty())
            assertTrue(search.uiState.canResearch)
        }
        owner(provider, saved).use { restored ->
            restored.initialize(); assertTrue(restored.uiState.items.isEmpty()); assertEquals(1, provider.requests.size)
        }

        val pages = AggregateSearchTestProvider(listOf(pkg)) { page(it, cursor = "retired continuation") }
        val cacheEntered = CompletableDeferred<Unit>()
        val releaseCache = CompletableDeferred<Unit>()
        val commitReached = CompletableDeferred<Unit>()
        val lateCache = object : SourceSearchSessionProvider by pages {
            override suspend fun publishCache(source: UpdateSource, commit: () -> Unit) = withContext(NonCancellable) {
                cacheEntered.complete(Unit)
                releaseCache.await()
                try { commit() } finally { commitReached.complete(Unit) }
            }
        }
        val duringCache = SavedStateHandle()
        owner(lateCache, duringCache).use { search ->
            search.handle(SearchAction.EditQuery("cancel after admission"))
            val pending = async { search.submit() }
            try {
                withTimeout(10_000) { cacheEntered.await() }
                assertEquals(1, search.uiState.items.size)
                search.cancel()
            } finally { releaseCache.complete(Unit) }
            withTimeout(10_000) { commitReached.await(); pending.join() }
            assertEquals(SearchPhase.CANCELLED, search.uiState.phase)
            assertEquals(1, search.uiState.items.size)
            assertFalse(search.uiState.canLoadMore)
            val key = SourceSearchStore.cacheKey(search.uiState.draft, requireNotNull(pages.evidence(pkg.manifest.sourceId.value)))
            assertNull(withContext(Dispatchers.IO) { SourceSearchStore(context).read(key) })
        }
        owner(lateCache, duringCache).use { restored ->
            restored.initialize()
            assertTrue(restored.uiState.items.isEmpty())
            assertEquals(1, pages.requests.size)
        }
    }

    @Test fun partial_success_targeted_retry_and_incremental_identity_merge_preserve_other_sources() = runBlocking(Dispatchers.Main) {
        val first = installFixture(); val second = additional(first, 2)
        var secondAttempts = 0
        val retryEntered = CompletableDeferred<Unit>(); val retryRelease = CompletableDeferred<Unit>()
        val provider = AggregateSearchTestProvider(listOf(first, second)) { request ->
            if (request.sourceId == second.manifest.sourceId.value) {
                if (++secondAttempts == 1) throw SourceException(SourceErrorCode.RATE_LIMITED,
                    SourceDiagnostic("rate-limited", "search", "private-response-must-not-be-visible"))
                retryEntered.complete(Unit); retryRelease.await()
            }
            page(request, "same-id")
        }
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("partial")); search.submit()
            assertEquals(SearchPhase.PARTIAL, search.uiState.phase)
            assertEquals(1, search.uiState.items.size)
            assertTrue(search.uiState.statuses.single { it.sourceId == second.manifest.sourceId.value }.retryAvailable)
            val limited = search.uiState.statuses.single { it.sourceId == second.manifest.sourceId.value }
            assertEquals(second.manifest.displayName, limited.name)
            assertEquals("来源限制请求，请稍后明确重试", limited.failureReason)
            assertEquals(limited.message, limited.failureReason)
            assertFalse(limited.failureReason.orEmpty().contains("private-response"))
            assertNull(search.uiState.statuses.single { it.sourceId == first.manifest.sourceId.value }.failureReason)
            assertEquals(2, provider.requests.size)
            val retry = async { search.retry(second.manifest.sourceId.value) }
            retryEntered.await()
            assertNull(search.uiState.statuses.single { it.sourceId == second.manifest.sourceId.value }.failureReason)
            assertEquals(1, search.uiState.items.size)
            retryRelease.complete(Unit); retry.await()
            assertEquals(2, search.uiState.items.size)
            assertEquals(1, provider.requests.count { it.sourceId == first.manifest.sourceId.value })
            assertEquals(2, provider.requests.count { it.sourceId == second.manifest.sourceId.value })
            assertEquals(2, search.uiState.items.map { it.identity }.distinct().size)
            assertTrue(search.uiState.statuses.all { it.failureReason == null })
        }
        val siblingEntered = CompletableDeferred<Unit>(); val siblingRelease = CompletableDeferred<Unit>()
        val unavailableReturned = CompletableDeferred<Unit>()
        val disappearing = AggregateSearchTestProvider(listOf(first, second)) { request ->
            siblingEntered.complete(Unit); siblingRelease.await(); page(request)
        }
        var submitting = false
        val discovery = object : SourceSearchSessionProvider by disappearing {
            override suspend fun evidence(sourceId: String): UpdateSource? {
                if (submitting && sourceId == second.manifest.sourceId.value) {
                    siblingEntered.await(); unavailableReturned.complete(Unit); return null
                }
                return disappearing.evidence(sourceId)
            }
        }
        owner(discovery).use { search ->
            search.initialize(); search.handle(SearchAction.EditQuery("disappearing")); submitting = true
            val pending = async { search.submit() }
            unavailableReturned.await()
            val missing = search.uiState.statuses.single { it.sourceId == second.manifest.sourceId.value }
            assertEquals(second.manifest.displayName, missing.name)
            assertNotNull(missing.failureReason)
            assertTrue(search.uiState.statuses.single { it.sourceId == first.manifest.sourceId.value }.actionPending)
            assertEquals(1, disappearing.requests.size)
            siblingRelease.complete(Unit); pending.await()
            assertEquals(1, search.uiState.items.size)
            assertEquals(SearchPhase.PARTIAL, search.uiState.phase)
        }
    }

    @Test fun childless_missing_source_requires_explicit_same_query_submit_after_evidence_returns() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); val sourceId = pkg.manifest.sourceId.value
        var missing = false
        val provider = AggregateSearchTestProvider(listOf(pkg)) { request ->
            SourceSearchPage(request.sourceId, request.requestId,
                listOf(summary(request.sourceId, "91827", "来源恢复后的结果")), null)
        }
        val discovery = object : SourceSearchSessionProvider by provider {
            override suspend fun evidence(sourceId: String): UpdateSource? =
                if (missing) null else provider.evidence(sourceId)
        }
        owner(discovery).use { search ->
            search.initialize()
            search.handle(SearchAction.EditQuery("source-availability"))
            missing = true
            search.handle(SearchAction.Submit)
            assertTrue(provider.requests.isEmpty())
            assertEquals(SearchPhase.FAILED, search.uiState.phase)
            assertTrue(search.uiState.items.isEmpty())
            val failure = search.uiState.statuses.single()
            assertEquals(sourceId, failure.sourceId)
            assertEquals("来源已不可用，请重新搜索", failure.failureReason)
            assertFalse(failure.retryAvailable)
            assertTrue(search.uiState.submitEnabled)
            assertNull(search.uiState.submitDisabledReason)

            missing = false
            search.revalidateLeases()
            assertTrue(provider.requests.isEmpty())
            assertTrue(search.uiState.items.isEmpty())
            assertTrue(search.uiState.submitEnabled)
            assertEquals("source-availability", search.uiState.draft.query)

            search.handle(SearchAction.Submit)
            assertEquals(1, provider.requests.size)
            assertEquals(sourceId, provider.requests.single().sourceId)
            assertEquals("source-availability", provider.requests.single().value)
            assertEquals(SearchPhase.COMPLETE, search.uiState.phase)
            assertEquals(BookIdentity.Remote(sourceId, "91827"), search.uiState.items.single().identity)
            assertEquals("来源恢复后的结果", search.uiState.items.single().title)
            assertFalse(search.uiState.submitEnabled)
            search.handle(SearchAction.Submit)
            assertEquals(1, provider.requests.size)
        }
    }

    @Test fun rate_limit_hint_distinguishes_failure_from_empty_and_cannot_return_from_replaced_query() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val oldEntered = CompletableDeferred<Unit>(); val oldRelease = CompletableDeferred<Unit>()
        val replacementEntered = CompletableDeferred<Unit>(); val replacementRelease = CompletableDeferred<Unit>()
        val provider = AggregateSearchTestProvider(listOf(pkg)) { request ->
            when (request.value) {
                "limited" -> throw SourceException(SourceErrorCode.RATE_LIMITED, SourceDiagnostic("rate-limited", "search", "source-limit"))
                "retired" -> withContext(NonCancellable) {
                    oldEntered.complete(Unit); oldRelease.await()
                    throw SourceException(SourceErrorCode.RATE_LIMITED, SourceDiagnostic("retired-rate-limited", "search", "source-limit"))
                }
                else -> {
                    replacementEntered.complete(Unit); replacementRelease.await()
                    SourceSearchPage(request.sourceId, request.requestId, emptyList())
                }
            }
        }
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("limited")); search.submit()
            assertEquals(SearchPhase.FAILED, search.uiState.phase)
            val failed = search.uiState.statuses.single()
            assertEquals(pkg.manifest.sourceId.value, failed.sourceId)
            assertEquals(pkg.manifest.displayName, failed.name)
            assertNotNull(failed.failureReason)
            assertEquals(1, provider.requests.size)
            search.handle(SearchAction.EditQuery("retired"))
            val old = async { search.submit() }
            oldEntered.await()
            assertTrue(search.uiState.statuses.all { it.failureReason == null })
            search.handle(SearchAction.EditQuery("replacement"))
            val replacement = async { search.submit() }
            replacementEntered.await()
            assertTrue(search.uiState.statuses.all { it.failureReason == null })
            replacementRelease.complete(Unit); replacement.await()
            assertEquals(SearchPhase.EMPTY, search.uiState.phase)
            oldRelease.complete(Unit); old.join()
            assertEquals(SearchPhase.EMPTY, search.uiState.phase)
            assertTrue(search.uiState.items.isEmpty())
            assertTrue(search.uiState.statuses.all { it.failureReason == null })
            assertEquals(3, provider.requests.size)
        }
    }

    @Test fun neutral_common_period_does_not_exclude_unsupported_sources_and_draft_conditions_are_inert() = runBlocking(Dispatchers.Main) {
        val first = installFixture(); val second = additional(first, 2)
        val period = SourceSearchFilter("period", "期间", SourceSearchFilterScope.COMMON,
            listOf("all", "day", "week", "month", "year").map { SourceSearchFilterOption(it, it) }, "all")
        val provider = AggregateSearchTestProvider(listOf(first, second), mapOf(
            first.manifest.sourceId.value to AggregateSearchTestProvider.descriptor(first.manifest.sourceId.value),
            second.manifest.sourceId.value to AggregateSearchTestProvider.descriptor(second.manifest.sourceId.value, listOf(period)))) { page(it) }
        owner(provider).use { search ->
            search.initialize(); search.handle(SearchAction.EditQuery("period")); search.handle(SearchAction.SetCommonFilter("period", "all"))
            assertTrue(provider.requests.isEmpty()); search.submit(); assertEquals(2, provider.requests.size)
            search.handle(SearchAction.SetCommonFilter("period", "week"))
            assertEquals(2, search.uiState.items.size); assertEquals(2, provider.requests.size)
            search.submit(); assertEquals(3, provider.requests.size)
            assertEquals(second.manifest.sourceId.value, provider.requests.last().sourceId)
            search.handle(SearchAction.ToggleSource(second.manifest.sourceId.value))
            search.handle(SearchAction.ToggleSource(first.manifest.sourceId.value))
            assertEquals(emptySet<String>(), search.uiState.draft.selectedSourceIds)
            search.submit(); assertEquals(3, provider.requests.size)
        }
    }

    @Test fun author_search_falls_back_to_keyword_only_when_keyword_is_supported_without_name_author() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); val id = pkg.manifest.sourceId.value
        val idOnlyProvider = AggregateSearchTestProvider(listOf(pkg), mapOf(id to AggregateSearchTestProvider.descriptor(id,
            kinds = listOf(SourceSearchKind.BOOK_ID)))) { page(it) }
        owner(idOnlyProvider).use { search ->
            search.submitAuthor(SourceAuthorReference(id, null, "unsupported author"))
            assertTrue(idOnlyProvider.requests.isEmpty()); assertEquals(SearchPhase.ZERO_ELIGIBLE, search.uiState.phase)
            assertNotNull(search.uiState.sources.single().exclusionReason)
        }
        val esjLike = additional(pkg, 2); val yamiboLike = additional(pkg, 3)
        val forumProvider = AggregateSearchTestProvider(listOf(esjLike, yamiboLike), mapOf(
            esjLike.manifest.sourceId.value to AggregateSearchTestProvider.descriptor(esjLike.manifest.sourceId.value,
                kinds = listOf(SourceSearchKind.KEYWORD, SourceSearchKind.TAG)),
            yamiboLike.manifest.sourceId.value to AggregateSearchTestProvider.descriptor(yamiboLike.manifest.sourceId.value,
                kinds = listOf(SourceSearchKind.KEYWORD, SourceSearchKind.AUTHOR), requiresAuthorId = true),
        )) { page(it) }
        owner(forumProvider).use { search ->
            search.initialize()
            search.handle(SearchAction.SelectKind(SourceSearchKind.AUTHOR))
            search.handle(SearchAction.EditQuery("林川"))
            assertTrue(search.uiState.sources.all { it.exclusionReason == null && it.modeNote == AUTHOR_KEYWORD_MODE_NOTE })
            search.submit()
            assertEquals(2, forumProvider.requests.size)
            assertTrue(forumProvider.requests.all { it.kind == SourceSearchKind.KEYWORD && it.authorId == null && it.value == "林川" })
        }
    }

    @Test fun source_bound_author_edit_requires_explicit_mode_and_does_not_reuse_uid() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); val id = pkg.manifest.sourceId.value
        val provider = AggregateSearchTestProvider(listOf(pkg), mapOf(id to AggregateSearchTestProvider.descriptor(id,
            requiresAuthorId = true))) { page(it) }
        owner(provider).use { search ->
            search.submitAuthor(SourceAuthorReference(id, "uid42", "author"))
            assertEquals(listOf(SourceSearchKind.AUTHOR to "uid42", SourceSearchKind.KEYWORD to null),
                provider.requests.map { it.kind to it.authorId })
            assertEquals(listOf("author", "author"), provider.requests.map { it.value })
            search.handle(SearchAction.EditQuery("other author")); search.submit()
            assertEquals(2, provider.requests.size); assertTrue(search.uiState.draft.authorBindingInvalid)
            assertEquals("author", search.uiState.items.single().title)
            search.handle(SearchAction.AuthorNameMode); search.submit()
            assertEquals(3, provider.requests.size)
            assertEquals(SourceSearchKind.KEYWORD, provider.requests.last().kind)
            assertNull(provider.requests.last().authorId)
            assertEquals("other author", provider.requests.last().value)
            assertNull(search.uiState.draft.authorReference)
        }
    }

    @Test fun bound_forum_author_combines_uid_and_keyword_deduplicates_retries_keyword_and_hides_load_more_in_flight() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); val id = pkg.manifest.sourceId.value
        val leg1Entered = CompletableDeferred<Unit>(); val leg1Release = CompletableDeferred<Unit>()
        val retryEntered = CompletableDeferred<Unit>(); val retryRelease = CompletableDeferred<Unit>()
        var keywordAttempts = 0
        val provider = AggregateSearchTestProvider(listOf(pkg), mapOf(id to AggregateSearchTestProvider.descriptor(id,
            kinds = listOf(SourceSearchKind.KEYWORD, SourceSearchKind.TITLE, SourceSearchKind.FULL_TEXT, SourceSearchKind.AUTHOR),
            requiresAuthorId = true))) { request ->
            if (request.kind == SourceSearchKind.AUTHOR) {
                leg1Entered.complete(Unit); leg1Release.await()
                SourceSearchPage(request.sourceId, request.requestId, listOf(summary(id, "1", "shared"), summary(id, "2", "by-uid")), "a2")
            } else if (++keywordAttempts == 1) {
                throw SourceException(SourceErrorCode.RATE_LIMITED, SourceDiagnostic("forum-rate-limit", "search-v1-classify", "rate-limited"))
            } else {
                retryEntered.complete(Unit); retryRelease.await()
                SourceSearchPage(request.sourceId, request.requestId, listOf(summary(id, "1", "shared"), summary(id, "3", "by-name")), null)
            }
        }
        owner(provider).use { search ->
            search.initialize()
            val job = async { search.submitAuthor(SourceAuthorReference(id, "uid42", "原创作者")) }
            withTimeout(5_000) { leg1Entered.await() }
            assertEquals(SearchPhase.WORKING, search.uiState.phase)
            assertFalse(search.uiState.canLoadMore)
            leg1Release.complete(Unit); job.await()
            assertEquals(listOf("1", "2"), search.uiState.items.map { it.identity.remoteBookId })
            assertEquals(SearchPhase.PARTIAL, search.uiState.phase)
            val partial = search.uiState.statuses.single()
            assertTrue("status=$partial requests=${provider.requests.map { it.kind to it.authorId }}",
                partial.message.orEmpty().contains("已加载发帖者结果"))
            val retryJob = async { search.retry(id) }
            withTimeout(5_000) { retryEntered.await() }
            assertFalse(search.uiState.canLoadMore)
            retryRelease.complete(Unit); retryJob.await()
            assertEquals(
                listOf(SourceSearchKind.AUTHOR to "uid42", SourceSearchKind.KEYWORD to null, SourceSearchKind.KEYWORD to null),
                provider.requests.map { it.kind to it.authorId },
            )
            assertEquals(listOf("1", "2", "3"), search.uiState.items.map { it.identity.remoteBookId })
            assertEquals(SearchPhase.PARTIAL, search.uiState.phase)
            assertTrue(search.uiState.canLoadMore)
        }
    }

    @Test fun direct_scope_and_invalid_input_preserve_admitted_results() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val provider = AggregateSearchTestProvider(listOf(pkg)) {
            if (it.kind == SourceSearchKind.BOOK_ID) throw SourceException(SourceErrorCode.INVALID_SEARCH_INPUT,
                SourceDiagnostic("invalid-search", "search", "invalid-search-input"))
            page(it)
        }
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("previous")); search.submit()
            search.handle(SearchAction.SelectKind(SourceSearchKind.BOOK_ID)); search.handle(SearchAction.EditQuery("bad"))
            search.submit(); assertEquals(1, provider.requests.size)
            assertEquals("previous", search.uiState.items.single().title)
            val previousAuthority = requireNotNull(provider.leases[pkg.manifest.sourceId.value])
            provider.leases[pkg.manifest.sourceId.value] = previousAuthority.copy(
                lease = previousAuthority.lease.copy(credentialRevision = "invalid-attempt-authority"))
            search.enterSource(pkg.manifest.sourceId.value); search.submit()
            assertEquals(2, provider.requests.size); assertEquals("previous", search.uiState.items.single().title)
            assertTrue(search.uiState.draftChanged)
            assertEquals(SearchPhase.EXPIRED, search.uiState.phase)
            assertFalse(search.uiState.canLoadMore)
            val attempted = search.uiState.statuses.single()
            assertEquals(pkg.manifest.sourceId.value, attempted.sourceId)
            assertEquals(pkg.manifest.displayName, attempted.name)
            assertEquals(1, attempted.itemCount)
            assertNotNull(attempted.failureReason)
            assertEquals(attempted.message, attempted.failureReason)
            assertFalse(attempted.retryAvailable)
            // Restored results use an older lease; the failed attempt has its own still-current authority.
            search.revalidateLeases()
            assertEquals(attempted.failureReason, search.uiState.statuses.single().failureReason)
            assertEquals("previous", search.uiState.items.single().title)
            assertEquals(2, provider.requests.size)
            val failedAuthority = requireNotNull(provider.leases[pkg.manifest.sourceId.value])
            provider.leases[pkg.manifest.sourceId.value] = failedAuthority.copy(
                lease = failedAuthority.lease.copy(credentialRevision = "replacement-authority"))
            search.revalidateLeases()
            assertTrue(search.uiState.statuses.all { it.failureReason == null })
            assertEquals("previous", search.uiState.items.single().title)
            assertEquals(SearchPhase.EXPIRED, search.uiState.phase)
            assertFalse(search.uiState.canLoadMore)
            assertEquals(2, provider.requests.size)
            search.cancel(); assertTrue(search.uiState.statuses.all { it.failureReason == null })
        }
        owner(provider).use { search ->
            search.enterSource(pkg.manifest.sourceId.value)
            search.handle(SearchAction.SelectKind(SourceSearchKind.BOOK_ID)); search.handle(SearchAction.EditQuery("bad")); search.submit()
            assertEquals(SearchPhase.FAILED, search.uiState.phase)
            assertTrue(search.uiState.items.isEmpty())
            val attempted = search.uiState.statuses.single()
            assertEquals(pkg.manifest.sourceId.value, attempted.sourceId)
            assertEquals(pkg.manifest.displayName, attempted.name)
            assertNotNull(attempted.failureReason)
            assertEquals(attempted.message, attempted.failureReason)
            assertEquals(3, provider.requests.size)
            search.revalidateLeases()
            assertEquals(attempted.failureReason, search.uiState.statuses.single().failureReason)
            val failedAuthority = requireNotNull(provider.leases[pkg.manifest.sourceId.value])
            provider.leases[pkg.manifest.sourceId.value] = failedAuthority.copy(
                lease = failedAuthority.lease.copy(sourceGeneration = failedAuthority.lease.sourceGeneration + 1))
            search.revalidateLeases()
            assertTrue(search.uiState.statuses.all { it.failureReason == null })
            assertTrue(search.uiState.items.isEmpty())
            assertEquals(3, provider.requests.size)
            search.handle(SearchAction.SelectKind(SourceSearchKind.KEYWORD)); search.handle(SearchAction.EditQuery("replacement")); search.submit()
            assertEquals("replacement", search.uiState.items.single().title)
            assertTrue(search.uiState.statuses.all { it.failureReason == null })
            assertEquals(4, provider.requests.size)
        }
    }

    @Test fun cursor_cycles_stop_and_empty_distinct_pages_remain_loadable() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); var count = 0
        val provider = AggregateSearchTestProvider(listOf(pkg)) { request -> when (++count) {
            1 -> page(request, cursor = "c1")
            2 -> SourceSearchPage(request.sourceId, request.requestId, emptyList(), "c2")
            else -> page(request, "200", "c2")
        } }
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("cursor")); search.submit(); assertTrue(search.uiState.canLoadMore)
            search.loadMore(); assertTrue(search.uiState.canLoadMore); assertEquals(1, search.uiState.items.size)
            search.loadMore(); assertFalse(search.uiState.canLoadMore); assertTrue(search.uiState.canResearch)
            assertEquals(SearchPhase.EXPIRED, search.uiState.phase); assertEquals(2, search.uiState.items.size)
            search.loadMore(); assertEquals(3, provider.requests.size)
        }
    }

    @Test fun distinct_empty_continuations_cap_without_false_exhaustion_and_research_replaces_query() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); var pageNumber = 0
        val provider = AggregateSearchTestProvider(listOf(pkg)) { request ->
            val number = ++pageNumber
            SourceSearchPage(request.sourceId, request.requestId,
                if (number == 1) listOf(summary(request.sourceId, "first", "retained")) else emptyList(), "cursor-$number")
        }
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("bounded cursors")); search.submit()
            repeat(SourceSearchRouteOwner.MaxContinuationCursors - 1) { search.loadMore() }
            assertTrue(search.uiState.canLoadMore)
            assertEquals(SourceSearchRouteOwner.MaxContinuationCursors, provider.requests.size)
            search.loadMore()
            assertEquals(SearchPhase.CAPPED, search.uiState.phase)
            assertFalse(search.uiState.canLoadMore)
            assertTrue(search.uiState.canResearch)
            assertEquals("retained", search.uiState.items.single().title)
            assertTrue(search.uiState.statuses.single().message.orEmpty().contains("分页上限"))
            search.loadMore(); assertEquals(SourceSearchRouteOwner.MaxContinuationCursors + 1, provider.requests.size)
            search.handle(SearchAction.EditQuery("unsubmitted draft"))
            search.handle(SearchAction.Research)
            assertEquals("bounded cursors", search.uiState.draft.query)
            assertEquals("bounded cursors", provider.requests.last().value)
            assertEquals(null, provider.requests.last().cursor)
            assertTrue(search.uiState.canLoadMore)
            assertTrue(search.uiState.items.isEmpty())
        }
    }

    @Test fun credential_reopen_requires_exact_child_explicit_retry_and_never_replays() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); val id = pkg.manifest.sourceId.value; var loggedIn = false
        val provider = AggregateSearchTestProvider(listOf(pkg)) {
            if (!loggedIn) throw SourceException(SourceErrorCode.SESSION_REQUIRED, SourceDiagnostic("fixture-login", "search", "session-required"))
            page(it)
        }
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("login")); search.submit()
            val binding = requireNotNull(search.verification(id))
            loggedIn = true
            val old = requireNotNull(provider.leases[id]); provider.leases[id] = old.copy(lease = old.lease.copy(credentialRevision = "renewed"))
            search.credentialsReturned(binding); assertEquals(1, provider.requests.size)
            assertTrue(search.uiState.statuses.single().retryAvailable)
            search.retry(id); assertEquals(2, provider.requests.size); assertEquals("login", search.uiState.items.single().title)
        }
    }

    @Test fun package_retirement_fences_suspended_result_cursor_and_normalized_cache() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture(); val id = pkg.manifest.sourceId.value
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val provider = AggregateSearchTestProvider(listOf(pkg)) { entered.complete(Unit); release.await(); page(it, cursor = "secret") }
        val saved = SavedStateHandle()
        owner(provider, saved).use { search ->
            search.handle(SearchAction.EditQuery("retire")); val pending = async { search.submit() }; entered.await()
            val old = requireNotNull(provider.leases[id]); provider.leases[id] = old.copy(lease = old.lease.copy(sourceGeneration = 2))
            release.complete(Unit); pending.await()
            assertTrue(search.uiState.items.isEmpty()); assertFalse(search.uiState.canLoadMore)
        }
        owner(provider, saved).use { restored -> restored.initialize(); assertTrue(restored.uiState.items.isEmpty()) }
        assertEquals(1, provider.requests.size)
        val sibling = additional(pkg, 2)
        val failureEntered = CompletableDeferred<Unit>(); val failureRelease = CompletableDeferred<Unit>()
        val siblingCompleted = CompletableDeferred<Unit>()
        val failing = AggregateSearchTestProvider(listOf(pkg, sibling)) { request ->
            if (request.sourceId == id) {
                failureEntered.complete(Unit); failureRelease.await()
                throw SourceException(SourceErrorCode.RATE_LIMITED, SourceDiagnostic("retired-rate-limit", "search", "source-limit"))
            }
            page(request).also { siblingCompleted.complete(Unit) }
        }
        owner(failing).use { search ->
            search.handle(SearchAction.EditQuery("retired failure"))
            val pending = async { search.submit() }
            failureEntered.await(); siblingCompleted.await()
            val old = requireNotNull(failing.leases[id])
            failing.leases[id] = old.copy(lease = old.lease.copy(credentialRevision = "replaced"))
            failureRelease.complete(Unit); pending.await()
            val expired = search.uiState.statuses.single { it.sourceId == id }
            assertNull(expired.failureReason)
            assertFalse(expired.retryAvailable)
            assertFalse(expired.verificationAvailable)
            assertEquals(SearchPhase.EXPIRED, search.uiState.phase)
            assertEquals(sibling.manifest.sourceId.value, search.uiState.items.single().identity.sourceId)
            assertEquals(2, failing.requests.size)
        }
    }

    @Test fun global_three_child_jobs_and_safe_twenty_history_drafts() = runBlocking(Dispatchers.Main) {
        val base = installFixture(); val packages = listOf(base) + (2..5).map { additional(base, it) }
        val entered = AtomicInteger(); val max = AtomicInteger(); val release = CompletableDeferred<Unit>()
        val provider = AggregateSearchTestProvider(packages) {
            val concurrent = entered.incrementAndGet(); max.updateAndGet { old -> maxOf(old, concurrent) }
            release.await(); entered.decrementAndGet(); page(it)
        }
        owner(provider).use { search ->
            search.handle(SearchAction.EditQuery("bounded")); val pending = async { search.submit() }
            withTimeout(5_000) { while (entered.get() < 3) yield() }
            assertEquals(3, max.get()); release.complete(Unit); pending.await(); assertEquals(5, search.uiState.items.size)
            for (index in 1..21) { search.handle(SearchAction.EditQuery("history $index")); search.submit() }
            assertEquals(20, search.uiState.history.size)
            val requestCount = provider.requests.size
            search.handle(SearchAction.RestoreHistory(search.uiState.history.last().id)); assertEquals(requestCount, provider.requests.size)
            search.handle(SearchAction.EditQuery("https://example.com/book?token=secret")); search.submit()
            assertEquals(20, search.uiState.history.size)
            assertTrue(search.uiState.history.none { it.draft.query.contains("secret") })
        }
    }

    @Test fun unavailable_storage_constructors_do_not_prevent_online_search_or_page_continuation() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val provider = AggregateSearchTestProvider(listOf(pkg)) { request ->
            if (request.cursor == null) page(request, "first", "next") else page(request, "second")
        }
        val cache = File(context.cacheDir, "normalized-aggregate-search")
        val history = File(context.noBackupFilesDir, "aggregate-search-history")
        withContext(Dispatchers.IO) {
            check(cache.createNewFile())
            check(history.createNewFile())
        }
        try {
            val saved = SavedStateHandle()
            owner(provider, saved).use { search ->
                search.initialize()
                assertEquals(SearchHistoryIssue.READ, search.uiState.historyIssue)
                search.handle(SearchAction.EditQuery("storage unavailable")); search.submit()
                assertEquals(SearchHistoryIssue.SAVE, search.uiState.historyIssue)
                assertTrue(search.uiState.history.isEmpty())
                assertTrue(search.uiState.statuses.single().cacheSaveFailed)
                assertNull(search.uiState.statuses.single().failureReason)
                assertFalse(search.uiState.statuses.single().retryAvailable)
                assertTrue(search.uiState.canLoadMore)
                search.loadMore()
                assertEquals(SearchPhase.COMPLETE, search.uiState.phase)
                assertEquals(listOf("first", "second"), search.uiState.items.map { it.identity.remoteBookId })
                assertTrue(search.uiState.statuses.single().cacheSaveFailed)
                assertEquals(listOf(null, "next"), provider.requests.map { it.cursor })
            }
            owner(provider, saved).use { restored ->
                restored.initialize()
                assertTrue(restored.uiState.items.isEmpty())
                assertEquals(SearchPhase.EXPIRED, restored.uiState.phase)
                assertEquals(2, provider.requests.size)
            }
        } finally { withContext(Dispatchers.IO) { cache.delete(); history.delete() } }
    }

    @Test fun failed_delete_and_clear_keep_durable_history_and_remain_explicitly_retryable() = runBlocking(Dispatchers.Main) {
        val provider = AggregateSearchTestProvider(listOf(installFixture())) { page(it) }
        val store = SourceSearchStore(context)
        SourceSearchRouteOwner(provider, SavedStateHandle(), store, tagUsage).use { search ->
            search.handle(SearchAction.EditQuery("keep history")); search.submit()
            val original = search.uiState.history.single()
            val blocker = File(context.noBackupFilesDir, "aggregate-search-history/quota-blocker")
            withContext(Dispatchers.IO) { check(blocker.createNewFile()) }
            try {
                search.handle(SearchAction.DeleteHistory(original.id))
                assertEquals(SearchHistoryIssue.DELETE, search.uiState.historyIssue)
                assertEquals(listOf(original), search.uiState.history)
                search.handle(SearchAction.ClearHistory)
                assertEquals(SearchHistoryIssue.CLEAR, search.uiState.historyIssue)
                assertEquals(listOf(original), search.uiState.history)
                assertEquals(listOf(original), store.readHistory())
            } finally { withContext(Dispatchers.IO) { blocker.delete() } }
            search.handle(SearchAction.ClearHistory)
            assertNull(search.uiState.historyIssue)
            assertTrue(search.uiState.history.isEmpty())
            assertEquals(emptyList<SearchHistoryEntry>(), store.readHistory())
            assertEquals(1, provider.requests.size)
        }
    }

    @Test fun append_publishes_while_cache_is_suspended_and_failed_append_cannot_restore_an_older_snapshot() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val sourceId = pkg.manifest.sourceId.value
        val pages = AggregateSearchTestProvider(listOf(pkg)) { request -> when (request.cursor) {
            null -> page(request, "first", "next")
            "next" -> page(request, "second", "last")
            else -> page(request, "third")
        } }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writes = AtomicInteger()
        val provider = object : SourceSearchSessionProvider by pages {
            override suspend fun publishCache(source: UpdateSource, commit: () -> Unit) {
                if (writes.incrementAndGet() == 2) {
                    entered.complete(Unit)
                    release.await()
                    throw IOException("fixture append storage failure")
                }
                pages.publishCache(source, commit)
            }
        }
        val saved = SavedStateHandle()
        owner(provider, saved).use { search ->
            search.handle(SearchAction.EditQuery("append persistence")); search.submit()
            val resultSet = search.uiState.resultSetId
            val key = SourceSearchStore.cacheKey(search.uiState.draft, requireNotNull(pages.evidence(sourceId)))
            val store = SourceSearchStore(context)
            val append = async { search.loadMore() }
            try {
                withTimeout(10_000) { entered.await() }
                assertEquals(listOf("first", "second"), search.uiState.items.map { it.identity.remoteBookId })
                assertTrue(search.uiState.canLoadMore)
                assertFalse(search.uiState.loadingMore)
                assertFalse(search.uiState.statuses.single().retryAvailable)
            } finally { release.complete(Unit) }
            withTimeout(10_000) { append.await() }
            assertTrue(search.uiState.statuses.single().cacheSaveFailed)
            assertNull(search.uiState.statuses.single().failureReason)
            assertNotNull(search.packageFor(search.uiState.items.last()))
            assertTrue(search.uiState.statuses.single().offlineAvailable)
            assertEquals(BookIdentity.Remote(sourceId, "first"), withContext(Dispatchers.IO) { store.read(key) }?.single()?.identity)
            owner(provider, saved).use { restored ->
                restored.initialize()
                assertEquals(resultSet, restored.uiState.resultSetId)
                assertTrue(restored.uiState.items.isEmpty())
                assertEquals(SearchPhase.EXPIRED, restored.uiState.phase)
                assertFalse(restored.uiState.canLoadMore)
                assertEquals(2, pages.requests.size)
            }
            search.handle(SearchAction.EditQuery("unsubmitted draft"))
            search.loadMore()
            assertEquals(listOf("first", "second", "third"), search.uiState.items.map { it.identity.remoteBookId })
            assertEquals(listOf(null, "next", "last"), pages.requests.map { it.cursor })
            assertTrue(pages.requests.all { it.value == "append persistence" })
            assertFalse(search.uiState.statuses.single().cacheSaveFailed)
            assertEquals(SearchPhase.COMPLETE, search.uiState.phase)
            owner(provider, saved).use { restored ->
                restored.initialize()
                assertEquals(listOf("first", "second", "third"), restored.uiState.items.map { it.identity.remoteBookId })
                assertEquals(3, pages.requests.size)
            }
        }
    }

    @Test fun exact_mixed_source_result_detail_back_preserves_browse_preference_and_metadata_capability() = runBlocking(Dispatchers.Main) {
        val first = installFixture(); val installer = SourceInstallController(context, library); installer.restoreInstalled()
        val second = installSignedSwitchOverlay(installer, "source-switch-search")
        installer.activateInstalledSource(first.manifest.sourceId.value)
        val loginRequired = additional(first, 3); val verificationRequired = additional(first, 4)
        val failures = mapOf(loginRequired.manifest.sourceId.value to SourceErrorCode.SESSION_REQUIRED,
            verificationRequired.manifest.sourceId.value to SourceErrorCode.VERIFICATION_REQUIRED)
        val releaseFailures = CompletableDeferred<Unit>()
        val sourceId = second.manifest.sourceId.value
        val author = SourceAuthorReference(sourceId, "42", "bound author")
        val book = summary(sourceId, "mixed", "mixed result").copy(authorReference = author)
        val firstBook = summary(first.manifest.sourceId.value, "mixed", "first")
        val provider = AggregateSearchTestProvider(listOf(first, second, loginRequired, verificationRequired)) { request ->
            failures[request.sourceId]?.let { code ->
                releaseFailures.await()
                throw SourceException(code, SourceDiagnostic("mixed-result-failure", "search", code.name))
            }
            SourceSearchPage(request.sourceId, request.requestId, if (request.sourceId == sourceId) listOf(book) else listOf(firstBook))
        }
        val viewModels = androidx.lifecycle.ViewModelStore()
        try {
            val navigation = NavHostController(context).apply {
                setViewModelStore(viewModels); navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Search) { composable(Routes.Search) {}; composable(Routes.Detail) {} }
            }
            var directoryCalls = 0
            controller { FakeSession(detail = { SourceBookDetail(book, "real metadata", listOf("tag"), "complete", directoryAvailable = false) },
                directoryResult = { directoryCalls++; error("Metadata-only detail must not call directory") }) }.use { flow ->
                val routes = SourceRouteOwner(installer, flow, SourceCoverCache(context), navigation, {}, library, {}, provider, SourceSearchStore(context))
                val searchEntry = requireNotNull(navigation.currentBackStackEntry)
                val search = sourceSearchRouteOwner(searchEntry, routes)
                val authority = requireNotNull(provider.evidence(sourceId))
                search.handle(SearchAction.EditQuery("mixed"))
                val pending = async { search.submit() }
                try {
                    withTimeout(5_000) { while (search.uiState.items.toSet() != setOf(firstBook, book)) yield() }
                    assertEquals(second.packageSha256, search.packageFor(book)?.packageSha256)
                    assertTrue(provider.isCurrent(authority))
                } finally { releaseFailures.complete(Unit) }
                pending.await()
                assertEquals(SearchPhase.PARTIAL, search.uiState.phase)
                assertEquals(4, search.uiState.statuses.size)
                assertEquals(setOf(firstBook, book), search.uiState.items.toSet())
                val login = search.uiState.statuses.single { it.sourceId == loginRequired.manifest.sourceId.value }
                assertTrue(login.retryAvailable); assertEquals(0, login.itemCount)
                val verification = search.uiState.statuses.single { it.sourceId == verificationRequired.manifest.sourceId.value }
                assertTrue(verification.retryAvailable); assertEquals(0, verification.itemCount)
                assertNull(search.uiState.statuses.single { it.sourceId == sourceId }.failureReason)
                assertNull(search.uiState.statuses.single { it.sourceId == first.manifest.sourceId.value }.failureReason)
                val admittedPackage = search.packageFor(book)
                assertNotNull(admittedPackage)
                assertEquals(sourceId, admittedPackage?.manifest?.sourceId?.value)
                assertEquals(second.packageSha256, admittedPackage?.packageSha256)
                assertTrue(provider.isCurrent(authority))
                val beforeDetail = search.uiState
                assertTrue(routes.openSearchBook(search, search.uiState.items.single { it.identity.sourceId == sourceId }))
                assertEquals(Routes.Detail, navigation.currentDestination?.route)
                assertEquals(first.packageSha256, installer.activePackage?.packageSha256)
                val detailEntry = requireNotNull(navigation.currentBackStackEntry)
                assertEquals(sourceId, detailEntry.savedStateHandle.get<String>(DetailSourceIdKey))
                assertEquals(second.packageSha256, detailEntry.savedStateHandle.get<String>(DetailPackageShaKey))
                val detail = SourceDetailRouteOwner(flow, detailEntry.savedStateHandle) {}
                try {
                    detail.restore(second)
                    assertEquals(book, (detail.state as SourceBookState.Content).value.summary)
                    assertFalse((detail.state as SourceBookState.Content).value.directoryAvailable)
                    assertEquals(author, (detail.state as SourceBookState.Content).value.summary.authorReference)
                    assertEquals(0, directoryCalls)
                } finally { detail.dispose() }
                assertTrue(navigation.navigateUp()); assertEquals(Routes.Search, navigation.currentDestination?.route)
                assertSame(searchEntry, navigation.currentBackStackEntry)
                val returned = sourceSearchRouteOwner(requireNotNull(navigation.currentBackStackEntry), routes)
                assertSame(search, returned)
                assertEquals("mixed", returned.uiState.draft.query)
                assertEquals(beforeDetail.draft, returned.uiState.draft)
                assertEquals(beforeDetail.items, returned.uiState.items)
                assertEquals(beforeDetail.statuses, returned.uiState.statuses)
                assertEquals(SearchPhase.PARTIAL, returned.uiState.phase)
                assertEquals(first.packageSha256, installer.activePackage?.packageSha256)
                assertEquals(second.packageSha256, returned.packageFor(book)?.packageSha256)
                assertTrue(provider.isCurrent(authority))
                assertEquals(2, returned.uiState.items.size); assertEquals(4, provider.requests.size)
                assertEquals(mapOf(first.manifest.sourceId.value to 1, sourceId to 1,
                    loginRequired.manifest.sourceId.value to 1, verificationRequired.manifest.sourceId.value to 1),
                    provider.requests.groupingBy { it.sourceId }.eachCount())
            }
        } finally { releaseFailures.complete(Unit); viewModels.clear() }
    }

    @Test fun submit_history_clear_ordering_and_prewarm_revision_mismatch_are_enforced() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val pkg = installSearchFixture(installer)
        val sourceId = pkg.manifest.sourceId.value
        val installed = InstalledSourceSearchSessionProvider(context, library, installer)
        val store = SourceSearchStore(context)
        val openedCount = AtomicInteger()
        val closedCount = AtomicInteger()
        val pageEntered = CompletableDeferred<Unit>()
        val releasePage = CompletableDeferred<Unit>()
        var blockFirstPage = true
        val provider = object : SourceSearchSessionProvider by installed {
            override suspend fun installed() = listOf(pkg)
            override suspend fun open(source: UpdateSource, admission: suspend (SourceSearchRequest) -> Unit): SourceSearchSession {
                openedCount.incrementAndGet()
                val session = installed.open(source, admission)
                return object : SourceSearchSession by session {
                    override suspend fun page(request: SourceSearchRequest): SourceSearchPage {
                        if (blockFirstPage) {
                            pageEntered.complete(Unit)
                            withContext(NonCancellable) { releasePage.await() }
                        }
                        return session.page(request)
                    }
                    override fun close() {
                        closedCount.incrementAndGet()
                        session.close()
                    }
                    override suspend fun closeAndAwait() {
                        closedCount.incrementAndGet()
                        session.closeAndAwait()
                    }
                }
            }
        }
        owner(provider).use { search ->
            try {
                search.initialize()
                withTimeout(5_000) { while (openedCount.get() < 1) yield() }
                // Mutate sourceEnabledRevision after prewarm captured the earlier revision.
                library.setSourceEnabled(sourceId, false)
                library.setSourceEnabled(sourceId, true)

                search.handle(SearchAction.EditQuery("ordered-clear"))
                val pendingSubmit = async { search.submit() }
                withTimeout(5_000) { pageEntered.await() }
                // Trigger ClearHistory while submit is in flight; cleared entry must never resurrect.
                val pendingClear = async { search.handle(SearchAction.ClearHistory) }
                releasePage.complete(Unit)
                withTimeout(10_000) {
                    pendingSubmit.await()
                    pendingClear.await()
                }
                assertTrue("Cleared history must stay empty after concurrent submit", search.uiState.history.isEmpty())
                assertEquals(emptyList<SearchHistoryEntry>(), withContext(Dispatchers.IO) { store.readHistory() })
                assertTrue("Stale prewarmed session with mismatched sourceEnabledRevision must be rejected and closed", closedCount.get() >= 1)
                assertTrue("Search must open a fresh session with current revision", openedCount.get() >= 2)
                assertTrue(search.uiState.items.isNotEmpty())
                blockFirstPage = false
            } finally {
                releasePage.complete(Unit)
            }
        }
    }

    @Test
    fun cancelled_claim_of_prewarmed_session_closes_exact_opened_session_in_both_windows() = runBlocking(Dispatchers.Main) {
        val installer = SourceInstallController(context, library)
        val pkg = installSearchFixture(installer)
        val installed = InstalledSourceSearchSessionProvider(context, library, installer)
        val openSessions = java.util.Collections.synchronizedSet(mutableSetOf<SourceSearchSession>())
        var descriptorEntered = CompletableDeferred<Unit>()
        var releaseDescriptor = CompletableDeferred<Unit>()
        var gateDescriptor = false
        var trackSubmitIsCurrent = false
        var submitValidIsCurrentDone = CompletableDeferred<Unit>()
        var gateIsCurrentInClaim = false
        var isCurrentInClaimEntered = CompletableDeferred<Unit>()
        var releaseIsCurrentInClaim = CompletableDeferred<Unit>()

        fun trackSession(delegate: SourceSearchSession): SourceSearchSession = object : SourceSearchSession by delegate {
            override suspend fun descriptor(): SourceSearchDescriptor? {
                if (gateDescriptor) {
                    descriptorEntered.complete(Unit)
                    withContext(NonCancellable) { releaseDescriptor.await() }
                }
                return delegate.descriptor()
            }
            override fun close() {
                openSessions.remove(this)
                delegate.close()
            }
            override suspend fun closeAndAwait() {
                openSessions.remove(this)
                delegate.closeAndAwait()
            }
        }.also { openSessions += it }

        val provider = object : SourceSearchSessionProvider by installed {
            override suspend fun installed() = listOf(pkg)
            override suspend fun open(source: UpdateSource, admission: suspend (SourceSearchRequest) -> Unit): SourceSearchSession =
                trackSession(installed.open(source, admission))
            override suspend fun isCurrent(source: UpdateSource): Boolean {
                val result = installed.isCurrent(source)
                if (trackSubmitIsCurrent) {
                    if (!submitValidIsCurrentDone.isCompleted) {
                        submitValidIsCurrentDone.complete(Unit)
                    } else if (gateIsCurrentInClaim && !isCurrentInClaimEntered.isCompleted) {
                        isCurrentInClaimEntered.complete(Unit)
                        withContext(NonCancellable) { releaseIsCurrentInClaim.await() }
                    }
                }
                return result
            }
        }

        // Window 1: cancelled while suspended in slot.task.await() inside claimPrewarmedSession.
        owner(provider).use { search ->
            try {
                search.initialize()
                withTimeout(5_000) { while (openSessions.isEmpty()) yield() }
                gateDescriptor = true
                search.handle(SearchAction.ToggleSource(pkg.manifest.sourceId.value))
                search.handle(SearchAction.ToggleSource(pkg.manifest.sourceId.value))
                withTimeout(5_000) { descriptorEntered.await() }

                search.handle(SearchAction.EditQuery("cancel-await-window"))
                trackSubmitIsCurrent = true
                val submitJob = launch { search.submit() }
                withTimeout(5_000) { while (search.uiState.statuses.none { it.actionPending }) yield() }
                withTimeout(5_000) { submitValidIsCurrentDone.await() }
                yield()
                submitJob.cancelAndJoin()
                releaseDescriptor.complete(Unit)
                withTimeout(5_000) { while (openSessions.isNotEmpty()) yield() }
                assertTrue("Exact prewarmed session cancelled during slot.task.await() must be closed", openSessions.isEmpty())
            } finally {
                trackSubmitIsCurrent = false
                releaseDescriptor.complete(Unit)
            }
        }

        // Window 2: prewarm completed, cancelled while suspended in provider.isCurrent() inside claimPrewarmedSession.
        gateDescriptor = false
        submitValidIsCurrentDone = CompletableDeferred()
        owner(provider).use { search ->
            try {
                search.initialize()
                withTimeout(5_000) { while (openSessions.isEmpty()) yield() }
                search.handle(SearchAction.EditQuery("cancel-iscurrent-window"))
                gateIsCurrentInClaim = true
                trackSubmitIsCurrent = true
                val submitJob = launch { search.submit() }
                withTimeout(5_000) { isCurrentInClaimEntered.await() }
                submitJob.cancel()
                releaseIsCurrentInClaim.complete(Unit)
                submitJob.join()
                withTimeout(5_000) { while (openSessions.isNotEmpty()) yield() }
                assertTrue("Exact prewarmed session cancelled during provider.isCurrent() must be closed", openSessions.isEmpty())
            } finally {
                trackSubmitIsCurrent = false
                gateIsCurrentInClaim = false
                releaseIsCurrentInClaim.complete(Unit)
            }
        }
    }
}
