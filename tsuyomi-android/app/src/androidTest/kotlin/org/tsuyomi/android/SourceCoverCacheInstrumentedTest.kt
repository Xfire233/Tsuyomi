/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.display.DisplayDecisionReason
import org.tsuyomi.core.display.DisplayEnvironment
import org.tsuyomi.core.display.DisplayEnvironmentProvider
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.MotionPolicy
import org.tsuyomi.core.preferences.DisplayPreference
import org.tsuyomi.core.preferences.DisplayPreferences
import org.tsuyomi.core.ui.layout.TsuyomiWindowSize
import org.tsuyomi.core.ui.theme.TsuyomiTheme
import org.tsuyomi.feature.browse.SourceHomeBookCard
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.core.media.api.CoverFailureReason
import org.tsuyomi.core.media.api.CoverRepository
import org.tsuyomi.core.media.api.CoverRequest
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.media.api.MediaKind
import org.tsuyomi.core.media.api.SourceMediaReference
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.MediaPurpose

@RunWith(AndroidJUnit4::class)
internal class SourceCoverCacheInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun continuously_visible_failed_cover_recovers_on_explicit_retry_without_visibility_toggle() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
            val secondStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var observations = 0
            val repository = object : CoverRepository {
                override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                    throw AssertionError("Cover retry must not download Reader resources")
                override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                    throw AssertionError("Cover retry must not read Reader offline resources")
                override fun cached(request: CoverRequest): CoverUiState.Ready? = null
                override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                    observations++
                    if (observations == 1) emit(CoverUiState.Failed(CoverFailureReason.NETWORK, request.fallback))
                    else {
                        secondStarted.complete(Unit)
                        release.await()
                        emit(CoverUiState.Ready(bitmap))
                    }
                }
            }
            val presenter = SourceCoverPresenter()
            val book = summary("fixture.cover", "visible-failure", "可见封面").copy(coverUrl = "https://example.com/visible.png")
            try {
                presenter.configure(repository, book.identity.sourceId, "package", "credential")
                presenter.setVisible(book, true)
                withTimeout(5_000) { while (presenter.state(book) !is CoverUiState.Failed) kotlinx.coroutines.yield() }
                presenter.retryFailedVisible()
                withTimeout(5_000) { secondStarted.await() }
                presenter.retryFailedVisible()
                assertEquals("An active retry must not be duplicated", 2, observations)
                release.complete(Unit)
                withTimeout(5_000) { while (presenter.state(book) !is CoverUiState.Ready) kotlinx.coroutines.yield() }
                assertSame(bitmap, (presenter.state(book) as CoverUiState.Ready).bitmap)
                presenter.retryFailedVisible()
                assertEquals("Ready covers must not be reloaded", 2, observations)
                // One visibility removal must retire the key: retries never add visibility references.
                presenter.setVisible(book, false)
                presenter.configure(null, null, null, null)
                presenter.configure(repository, book.identity.sourceId, "package", "credential")
                presenter.retryFailedVisible()
                assertEquals(2, observations)
            } finally { release.complete(Unit); presenter.close(); bitmap.recycle() }
        }
    }

    @Test
    fun home_preview_remount_keeps_painted_title_during_first_shared_load_but_not_a_cold_reference() {
        val home = summary("fixture.cover", "shared", "首页书名").copy(coverUrl = "https://example.com/shared.png")
        val detail = home.copy(title = "详情书名")
        val replacement = home.copy(coverUrl = "https://example.com/other.png", title = "新引用")
        val mounted = mutableStateOf<org.tsuyomi.shared.sourcecontract.SourceBookSummary?>(home)
        var observations = 0
        val repository = object : CoverRepository {
            override fun cached(request: CoverRequest): CoverUiState.Ready? = null
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                error("Unexpected offline download")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                error("Unexpected offline read")
            override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                observations++
                emit(CoverUiState.Loading(request.fallback))
                awaitCancellation()
            }
        }
        val presenter = SourceCoverPresenter()
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L)
        composeRule.mainClock.autoAdvance = false
        try {
            presenter.configure(repository, home.identity.sourceId, "package", "credential")
            composeRule.setContent {
                DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    Box(Modifier.width(120.dp)) {
                        mounted.value?.let { book ->
                            SourceHomeBookCard(book, true, { presenter.state(it) }, presenter::setVisible, onOpenBook = {})
                        }
                    }
                } }
            }
            fun frame() { composeRule.mainClock.advanceTimeByFrame() }
            frame()
            composeRule.onNodeWithText(home.title, useUnmergedTree = true).assertIsDisplayed()
            composeRule.runOnIdle {
                assertTrue(presenter.state(home) is CoverUiState.Loading)
                presenter.setVisible(detail, true)
            }
            repeat(2) {
                mounted.value = null
                frame()
                composeRule.onNodeWithText(home.title, useUnmergedTree = true).assertDoesNotExist()
                mounted.value = home
                frame()
                composeRule.onNodeWithText(home.title, useUnmergedTree = true).assertIsDisplayed()
                composeRule.runOnIdle { assertEquals(1, observations) }
            }
            // A state lookup and subscription without a draw cannot warm a different reference.
            composeRule.runOnIdle {
                presenter.state(replacement)
                presenter.setVisible(replacement, true)
                mounted.value = replacement
            }
            frame()
            composeRule.onNodeWithText(replacement.title, useUnmergedTree = true).assertDoesNotExist()
            composeRule.mainClock.advanceTimeBy(120L)
            composeRule.onNodeWithText(replacement.title, useUnmergedTree = true).assertIsDisplayed()
            composeRule.runOnIdle { assertEquals(2, observations) }
        } finally {
            composeRule.mainClock.autoAdvance = true
            composeRule.runOnIdle { presenter.close() }
        }
    }

    @Test
    fun shared_cover_keeps_observer_titles_through_retry_replacement_and_last_disposal() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            val detail = summary("fixture.cover", "shared", "唯一").copy(coverUrl = "https://example.com/shared.png")
            val home = detail.copy(title = "绝对")
            val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
            val fail = CompletableDeferred<Unit>()
            val failRejoin = CompletableDeferred<Unit>()
            val succeed = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            var observations = 0
            var authorized = true
            val repository = object : CoverRepository {
                override fun canDisplay() = authorized
                override fun cached(request: CoverRequest): CoverUiState.Ready? = null
                override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                    error("Unexpected offline download")
                override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                    error("Unexpected offline read")
                override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                    emit(CoverUiState.Loading(request.fallback))
                    when (++observations) {
                        1 -> fail.await()
                        2 -> failRejoin.await()
                        3 -> {
                            succeed.await()
                            emit(CoverUiState.Ready(bitmap))
                            return@flow
                        }
                        else -> try { awaitCancellation() } finally { cancelled.complete(Unit) }
                    }
                    emit(CoverUiState.Failed(CoverFailureReason.DECODE_FAILED, request.fallback))
                }
            }
            val presentations = CoverPresentations<SourceCoverPresenter.RequestKey>(48)
            val presenter = SourceCoverPresenter(presentations)
            try {
                presenter.configure(repository, detail.identity.sourceId, "package", "credential")
                val firstJacket = SourceCoverPresenter.initialFallback(detail, presentations).spec
                assertEquals(firstJacket, (presenter.state(detail) as CoverUiState.Fallback).spec)
                presenter.setVisible(detail, true)
                presenter.setVisible(home, true)
                withTimeout(5_000) { while (observations == 0) kotlinx.coroutines.yield() }
                assertEquals(1, observations)
                val cold = presenter.state(detail) as CoverUiState.Loading
                assertTrue(!cold.retryingJacket)
                val first = cold.fallback
                assertEquals(firstJacket, first)
                assertEquals("唯一", first.title)
                assertEquals("绝对", (presenter.state(home) as CoverUiState.Loading).fallback.title)
                fail.complete(Unit)
                withTimeout(5_000) { while (presenter.state(detail) !is CoverUiState.Failed) kotlinx.coroutines.yield() }
                val failed = presenter.state(home) as CoverUiState.Failed
                assertEquals(CoverFailureReason.DECODE_FAILED, failed.reason)
                assertEquals("绝对", failed.fallback.title)
                assertEquals(home.identity.sourceId, failed.fallback.sourceLabel)
                assertEquals(first, (presenter.state(detail) as CoverUiState.Failed).fallback)
                presenter.setVisible(home, false)
                presenter.setVisible(home, true)
                withTimeout(5_000) { while (observations < 2) kotlinx.coroutines.yield() }
                assertEquals(first, (presenter.state(detail) as CoverUiState.Loading).fallback)
                assertTrue((presenter.state(detail) as CoverUiState.Loading).retryingJacket)
                // Cancel a preview, then reopen it before the detail observer's retry completes.
                presenter.setVisible(home, false)
                presenter.setVisible(home, true)
                val preview = presenter.state(home) as CoverUiState.Loading
                assertEquals(failed.fallback, preview.fallback)
                assertTrue(preview.retryingJacket)
                assertEquals(2, observations)
                failRejoin.complete(Unit)
                withTimeout(5_000) { while (presenter.state(home) !is CoverUiState.Failed) kotlinx.coroutines.yield() }
                assertEquals(first, (presenter.state(detail) as CoverUiState.Failed).fallback)
                presenter.retryFailedVisible()
                withTimeout(5_000) { while (observations < 3) kotlinx.coroutines.yield() }
                assertEquals(first, (presenter.state(detail) as CoverUiState.Loading).fallback)
                assertEquals(failed.fallback, (presenter.state(home) as CoverUiState.Loading).fallback)
                presenter.setVisible(home, false)
                succeed.complete(Unit)
                withTimeout(5_000) { while (presenter.state(detail) !is CoverUiState.Ready) kotlinx.coroutines.yield() }
                assertSame(bitmap, (presenter.state(detail) as CoverUiState.Ready).bitmap)
                assertSame(bitmap, (presenter.state(home) as CoverUiState.Ready).bitmap)
                authorized = false
                assertEquals("唯一", (presenter.state(detail) as CoverUiState.Fallback).spec.title)
                authorized = true
                presenter.configure(repository, detail.identity.sourceId, "package", "next-credential")
                withTimeout(5_000) { while (observations < 4) kotlinx.coroutines.yield() }
                val rebound = presenter.state(detail) as CoverUiState.Loading
                assertTrue(!rebound.retryingJacket)
                val next = rebound.fallback
                assertTrue(first.presentationKey != next.presentationKey)
                val changed = detail.copy(canonicalUrl = "https://example.com/another")
                presenter.setVisible(changed, true)
                withTimeout(5_000) { while (observations < 5) kotlinx.coroutines.yield() }
                assertTrue(next.presentationKey != (presenter.state(changed) as CoverUiState.Loading).fallback.presentationKey)
                presenter.setVisible(home, true)
                presenter.setVisible(detail, false)
                assertTrue(!cancelled.isCompleted)
                presenter.setVisible(home, false)
                withTimeout(5_000) { cancelled.await() }
                assertEquals(5, observations)
                assertEquals(next, (presenter.state(detail) as CoverUiState.Fallback).spec)
                presenter.setVisible(detail, true)
                withTimeout(5_000) { while (observations < 6) kotlinx.coroutines.yield() }
                assertEquals(next, (presenter.state(detail) as CoverUiState.Loading).fallback)
                presenter.setVisible(detail, false)
                presenter.setVisible(changed, false)
            } finally {
                presenter.close()
                bitmap.recycle()
            }
        }
    }

    @Test
    fun forum_reader_loading_preserves_shared_covers_and_resolved_absence_retires_them() =
        exerciseReaderCoverLifetime(forum = true)

    @Test
    fun ordinary_reader_loading_preserves_shared_covers_and_resolved_absence_retires_them() =
        exerciseReaderCoverLifetime(forum = false)

    private fun exerciseReaderCoverLifetime(forum: Boolean) {
        fun <T> main(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        clearCoverCaches()
        val pkg = main { installFixture().also { fixtureInstaller.restoreInstalled() } }
        putCredential(pkg.manifest.sourceId.value)
        val book = summary(pkg.manifest.sourceId.value, "1234", "Shared cover lifetime").copy(
            coverUrl = "https://www.wenku8.net/files/article/image/12/1234/1234s.jpg")
        val chapter = SourceChapter("123401", "First chapter", "https://www.wenku8.net/novel/1/1234/123401.htm")
        val flow = main { controller { FakeSession() }.also { it.open(pkg); it.prepareBook(book) } }
        val cache = SourceCoverCache(context, library = library, isPackageTrusted = { it.packageSha256 == pkg.packageSha256 })
        val models = ViewModelStore()
        val application = context.applicationContext as TsuyomiApplication
        val localBook = main { LocalBookFlow(application, SavedStateHandle()).also { models.put("cover-local", it) } }
        val imports = main { PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("cover-imports", it) } }
        val libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
        val mounted = mutableStateOf(true)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L)
        lateinit var nav: NavHostController
        lateinit var routes: SourceRouteOwner
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val initial = main { cache.resolve(pkg, ownerGeneration = flow.mediaOwnerGeneration, retirement = flow.mediaRetirement) }
            val repository = requireNotNull(initial.repository)
            val request = CoverRequest(requireNotNull(initial.sourceId), requireNotNull(initial.packageRevision),
                requireNotNull(initial.credentialRevision), requireNotNull(book.coverUrl), book.canonicalUrl,
                4, 6, FallbackSpec(book.title, null), sourceReference = SourceMediaReference.Cover(
                    book.identity.sourceId, book.identity.remoteBookId, book.coverUrl, book.canonicalUrl, book.coverPurpose))
            main { repository.observe(request).collect {}; flow.setCoverVisible(book, true) }
            composeRule.setContent {
                if (mounted.value) DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                    nav = rememberNavController()
                    routes = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, cache, nav, {}, library, {}) }
                    CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                        TsuyomiWindowSize(412, 892), { _, _ -> }, { _, _, _ -> })) {
                        NavHost(nav, startDestination = "cover-origin",
                            enterTransition = { androidx.compose.animation.EnterTransition.None },
                            exitTransition = { androidx.compose.animation.ExitTransition.None },
                            popEnterTransition = { androidx.compose.animation.EnterTransition.None },
                            popExitTransition = { androidx.compose.animation.ExitTransition.None }) {
                            composable("cover-origin") {}
                            sourceRoutes(nav, routes, libraryFlow, PortableReaderPreferences(), {}, { _, _, _, _, _ -> },
                                { _, _, _ -> }, {}, localBook, imports, sourceHomeList = { false })
                        }
                    }
                } }
            }
            composeRule.waitUntil(5_000) { flow.coverState(book) is CoverUiState.Ready }
            fun enterReader(packageSha: String) = composeRule.runOnIdle {
                nav.navigate(Routes.Reader)
                requireNotNull(nav.currentBackStackEntry).savedStateHandle.apply {
                    // Isolate package/media lifetime: the existing explicit-read barrier prevents body requests.
                    set(NativeReadSessionOnlyKey, pkg.packageSha256)
                    if (forum) {
                        set(ForumReaderSummaryKey, SourceValueCodec.encodeSummary(book).toString())
                        set("source.reader.forum.package", packageSha)
                        set("source.reader.forum.grant", pkg.effectiveGrantFingerprint)
                        set("source.reader.forum.credential", initial.credentialRevision)
                        set("source.reader.forum.owner-generation", flow.mediaOwnerGeneration)
                    } else {
                        set(ReaderSourceIdKey, book.identity.sourceId)
                        set(ReaderPackageShaKey, packageSha)
                        set(ReaderGrantKey, pkg.effectiveGrantFingerprint.orEmpty())
                        set(ReaderSummaryKey, SourceValueCodec.encodeSummary(book).toString())
                        set(ReaderChapterKey, SourceValueCodec.encodeDirectory(SourceDirectory(book.identity, listOf(chapter))))
                    }
                }
            }
            enterReader(pkg.packageSha256)
            composeRule.waitForIdle()
            main {
                // Checking the original instance catches a first-frame close even if resolution recreated a cache.
                assertNotNull("Pending package resolution must not close shared media", repository.cached(request))
                assertSame(repository, routes.coverCacheState(pkg).repository)
            }
            composeRule.runOnIdle { nav.popBackStack() }
            composeRule.waitForIdle()
            main {
                assertNotNull("Reader disposal must not close activity media", repository.cached(request))
                cache.clear()
                assertTrue("Retirement must clear the mounted presenter", flow.coverState(book) is CoverUiState.Fallback)
                assertNull(repository.cached(request))
            }
            val replacement = main {
                requireNotNull(cache.resolve(pkg, ownerGeneration = flow.mediaOwnerGeneration, retirement = flow.mediaRetirement).repository)
            }
            assertNotSame(repository, replacement)
            // No new visibility event: the existing visible cover must restart against the replacement repository.
            composeRule.waitUntil(5_000) { flow.coverState(book) is CoverUiState.Ready }
            enterReader("0".repeat(64))
            composeRule.waitForIdle()
            main {
                assertNull("Resolved package mismatch must still retire shared media", replacement.cached(request))
                assertTrue("Retirement cannot retain a ready cover", flow.coverState(book) is CoverUiState.Fallback)
            }
        } finally {
            main { mounted.value = false }
            try { composeRule.waitForIdle() } finally {
                main { cache.clear(); models.clear(); flow.close() }
                Phase2SourceGateway.clearCredentialCoverFixture()
                clearCoverCaches()
            }
        }
    }

    @Test
    fun mediaPurposeIsPartOfObservedCoverLineageAndPrivateOfflineAdmission() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        putCredential(pkg.manifest.sourceId.value)
        val cache = SourceCoverCache(context, library = library, isPackageTrusted = { true })
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val state = cache.resolve(pkg)
            val repository = requireNotNull(state.repository)
            val url = "https://www.wenku8.net/files/article/image/12/1234/1234s.jpg"
            val request = CoverRequest(requireNotNull(state.sourceId), requireNotNull(state.packageRevision), requireNotNull(state.credentialRevision),
                url, targetWidthPx = 4, targetHeightPx = 6, fallback = FallbackSpec("Private cover", null),
                sourceReference = SourceMediaReference.Cover(requireNotNull(state.sourceId), "1234", url, null))
            repository.cacheForOffline(request) { it() }
            assertTrue(repository.readOffline(request) {} is CoverUiState.Ready)
            val forged = mutableListOf<CoverUiState>()
            repository.observe(request.copy(purpose = MediaPurpose.PUBLIC)).collect { forged += it }
            assertTrue(forged.last() is CoverUiState.Failed)
            val publicRequest = request.copy(purpose = MediaPurpose.PUBLIC,
                sourceReference = (request.sourceReference as SourceMediaReference.Cover).copy(coverPurpose = MediaPurpose.PUBLIC))
            assertNull(repository.readOffline(publicRequest) {})
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            cache.clear(); Phase2SourceGateway.clearCredentialCoverFixture(); clearCoverCaches()
        }
    }

    private enum class Publication { ON_SHELF, IN_DETAIL, AFTER_RETURN }

    @Test fun shelf_client_ready_while_cards_stay_visible() = publishShelfClient(Publication.ON_SHELF)
    @Test fun shelf_client_ready_while_in_detail() = publishShelfClient(Publication.IN_DETAIL)
    @Test fun shelf_client_ready_after_return() = publishShelfClient(Publication.AFTER_RETURN)

    private fun shelfBook(source: String, id: String) = LibraryBook(
        identity = BookIdentity.Remote(source, id), title = "书架 $id",
        canonicalUrl = "https://www.wenku8.net/book/$id.htm",
        coverUrl = "https://www.wenku8.net/files/article/image/12/1234/1234s.jpg?shelf=$id",
        addedAt = Instant.EPOCH, metadataUpdatedAt = Instant.EPOCH,
    )

    private fun publishShelfClient(whenReady: Publication) {
        fun <T> main(block: suspend () -> T) = runBlocking { withContext(Dispatchers.Main.immediate) { block() } }
        clearCoverCaches()
        val pkg = main { installFixture() }
        val source = pkg.manifest.sourceId.value
        putCredential(source)
        val books = listOf(shelfBook(source, "1234"), shelfBook(source, "1235"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val flow = main { controller { entered.complete(Unit); release.await(); FakeSession() } }
        val shelf = LibraryFlowController(library, (context.applicationContext as TsuyomiApplication).libraryPreferencesRepository)
        val parent = SupervisorJob()
        val scope = CoroutineScope(parent + Dispatchers.Main.immediate)
        val mounted = mutableStateOf(true)
        val leases = mutableListOf<SourceFlowSession?>()
        fun visible(value: Boolean) = main { books.forEach { shelf.setCoverVisible(it, value) } }
        fun ready() = composeRule.waitUntil(5_000) {
            composeRule.runOnUiThread { books.all { shelf.coverState(it) is CoverUiState.Ready } }
        }
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val opening = scope.async { flow.open(pkg) }
            runBlocking { withTimeout(5_000) { entered.await() } }
            val generation = flow.mediaOwnerGeneration
            main {
                shelf.configureCoverRepositories({
                    leases += flow.sourceMediaSession(pkg)
                    val cache = SourceCoverCache(context, library = library, sourceSession = flow::sourceMediaSession,
                        sourceLease = flow::sourceMediaLease, sourceCurrent = flow::sourceMediaCurrent)
                    LibraryCoverLease(cache.resolve(pkg, ownerGeneration = flow.mediaOwnerGeneration,
                        retirement = flow.mediaRetirement), cache::clear)
                }, scope, null)
            }
            composeRule.setContent {
                if (mounted.value) LibraryCoverAuthority(shelf, flow, fixtureInstaller, 0L, 0L)
            }
            visible(true)
            ready()
            assertEquals(2, Phase2SourceGateway.acceptedCredentialCoverCount())
            if (whenReady != Publication.ON_SHELF) visible(false)
            if (whenReady == Publication.AFTER_RETURN) visible(true)
            release.complete(Unit)
            runBlocking { withTimeout(5_000) { opening.await() } }
            composeRule.waitForIdle()
            assertEquals(generation, flow.mediaOwnerGeneration)
            if (whenReady == Publication.IN_DETAIL) visible(true)
            ready()
            assertEquals(listOf(null, requireNotNull(flow.sourceMediaSession(pkg))), leases)
            assertEquals(2, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            release.complete(Unit)
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
            main { shelf.closeCoverRepositories(); parent.cancelAndJoin(); flow.close() }
            Phase2SourceGateway.clearCredentialCoverFixture()
            clearCoverCaches()
        }
    }

    @Test
    fun shelf_recovers_memory_only_and_disk_only_but_not_missing_artwork_without_transport() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        val source = pkg.manifest.sourceId.value
        putCredential(source)
        val shelf = LibraryFlowController(library, (context.applicationContext as TsuyomiApplication).libraryPreferencesRepository)
        val book = shelfBook(source, "1234")
        val parent = SupervisorJob()
        val scope = CoroutineScope(coroutineContext + parent)
        suspend fun reopen(): CoverUiState {
            shelf.configureCoverRepositories({
                val cache = SourceCoverCache(context, library = library)
                LibraryCoverLease(cache.resolve(pkg), cache::clear)
            }, scope, null)
            withTimeout(5_000) { parent.children.forEach { it.join() } }
            return shelf.coverState(book).also { shelf.closeCoverRepositories() }
        }
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            shelf.setCoverVisible(book, true)
            val initial = (reopen() as CoverUiState.Ready).bitmap
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            library.setSourceEnabled(source, false)
            val before = Phase2SourceGateway.sourceRequestCount()
            org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(source)
            val disk = (reopen() as CoverUiState.Ready).bitmap
            assertNotSame(initial, disk)
            assertEquals(initial.getPixel(0, 0), disk.getPixel(0, 0))
            val namespace = context.cacheDir.listFiles().orEmpty().single { it.name.startsWith("cover-") }
            assertTrue(namespace.deleteRecursively())
            assertSame(disk, (reopen() as CoverUiState.Ready).bitmap)
            org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(source)
            assertTrue(reopen() is CoverUiState.Fallback)
            assertEquals(before, Phase2SourceGateway.sourceRequestCount())
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            shelf.closeCoverRepositories()
            parent.cancelAndJoin()
            Phase2SourceGateway.clearCredentialCoverFixture()
            clearCoverCaches()
        }
    }

    @Test
    fun ready_covers_are_reused_but_revoked_or_absent_sources_cannot_fetch_through_retained_references() = runBlocking {
        clearCoverCaches()
        val packageInfo = installFixture()
        val encoded = encodedCover()
        val trusted = java.util.concurrent.atomic.AtomicBoolean(true)
        val cache = SourceCoverCache(context, library = library, isPackageTrusted = { trusted.get() })
        putCredential(packageInfo.manifest.sourceId.value)
        Phase2SourceGateway.useCredentialCoverFixture(encoded)
        try {
            val first = cache.resolve(packageInfo)
            val repository = requireNotNull(first.repository)
            val request = CoverRequest(
                sourceId = requireNotNull(first.sourceId),
                packageRevision = requireNotNull(first.packageRevision),
                credentialRevision = requireNotNull(first.credentialRevision),
                transportUrl = "https://www.wenku8.net/files/article/image/12/1234/1234s.jpg",
                targetWidthPx = 4,
                targetHeightPx = 6,
                fallback = FallbackSpec("雾港纪事", "Wenku8"),
            )

            repository.observe(request).collect {}
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())

            val reentered = cache.resolve(packageInfo)
            assertSame(repository, reentered.repository)
            val reentryStates = mutableListOf<CoverUiState>()
            requireNotNull(reentered.repository).observe(request).collect { reentryStates += it }
            assertEquals(1, reentryStates.size)
            assertTrue(reentryStates.single() is CoverUiState.Ready)
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            val requestsBeforeRetirement = Phase2SourceGateway.sourceRequestCount()

            trusted.set(false)
            assertNull("A synchronous memory hit cannot outlive trust", repository.cached(request))
            val revokedStates = mutableListOf<CoverUiState>()
            val revokedFailure = runCatching {
                repository.observe(request.copy(transportUrl = "${request.transportUrl}?revoked=1"))
                    .collect { revokedStates += it }
            }.exceptionOrNull()
            assertTrue("Revoked trust must cancel retained media work", revokedFailure is CancellationException)
            assertTrue(revokedStates.none { it is CoverUiState.Ready })
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            assertEquals(requestsBeforeRetirement, Phase2SourceGateway.sourceRequestCount())
            assertEquals(null, cache.resolve(packageInfo).repository)

            trusted.set(true)
            val reactivated = requireNotNull(cache.resolve(packageInfo).repository)
            assertEquals(null, cache.resolve(null).repository)
            val absentStates = mutableListOf<CoverUiState>()
            reactivated.observe(request.copy(transportUrl = "${request.transportUrl}?absent=1"))
                .collect { absentStates += it }
            assertTrue(absentStates.none { it is CoverUiState.Ready })
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            assertEquals(requestsBeforeRetirement, Phase2SourceGateway.sourceRequestCount())
        } finally {
            Phase2SourceGateway.clearCredentialCoverFixture()
            clearCoverCaches()
        }
    }

    @Test
    fun in_flight_cover_cannot_regain_authority_after_identical_partition_reactivation() = runBlocking {
        clearCoverCaches()
        val packageInfo = installFixture()
        putCredential(packageInfo.manifest.sourceId.value)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val trusted = java.util.concurrent.atomic.AtomicBoolean(true)
        val cache = SourceCoverCache(context, library = library, isPackageTrusted = { trusted.get() })
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover()) {
            started.complete(Unit)
            release.await()
        }
        try {
            val original = cache.resolve(packageInfo)
            val oldRepository = requireNotNull(original.repository)
            val request = CoverRequest(
                sourceId = requireNotNull(original.sourceId),
                packageRevision = requireNotNull(original.packageRevision),
                credentialRevision = requireNotNull(original.credentialRevision),
                transportUrl = "https://www.wenku8.net/files/article/image/12/1234/1234s.jpg",
                targetWidthPx = 4,
                targetHeightPx = 6,
                fallback = FallbackSpec("撤销中的封面", "Wenku8"),
            )
            val oldStates = mutableListOf<CoverUiState>()
            val pending = async { oldRepository.observe(request).collect { oldStates += it } }
            withTimeout(5_000) { started.await() }
            trusted.set(false)
            assertEquals(null, cache.resolve(packageInfo).repository)
            trusted.set(true)
            val currentRepository = requireNotNull(cache.resolve(packageInfo).repository)
            release.complete(Unit)
            val cancellation = runCatching { withTimeout(5_000) { pending.await() } }.exceptionOrNull()
            assertTrue(cancellation is CancellationException)
            assertTrue(oldStates.none { it is CoverUiState.Ready })
            val staleStates = mutableListOf<CoverUiState>()
            oldRepository.observe(request.copy(transportUrl = "${request.transportUrl}?stale=1"))
                .collect { staleStates += it }
            assertTrue(staleStates.none { it is CoverUiState.Ready })
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            val currentStates = mutableListOf<CoverUiState>()
            currentRepository.observe(request).collect { currentStates += it }
            assertTrue(currentStates.last() is CoverUiState.Ready)
            assertEquals(2, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            release.complete(Unit)
            cache.clear()
            Phase2SourceGateway.clearCredentialCoverFixture()
            clearCoverCaches()
        }
    }

    @Test
    fun ancillary_images_keep_original_operation_epoch_without_gating_retained_local_media() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        val sourceId = pkg.manifest.sourceId.value
        putCredential(sourceId)
        val cache = SourceCoverCache(context, library = library, isPackageTrusted = { true })
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val state = cache.resolve(pkg)
            val repository = requireNotNull(state.repository)
            for (forum in listOf(false, true)) {
                val originalRevision = requireNotNull(library.sourceRemotePolicy(sourceId)).sourceEnabledRevision
                var inheritedNetworkUsed = false
                val originalAdmission: suspend () -> Unit = {
                    inheritedNetworkUsed = true
                    val options = requireNotNull(library.sourceRemotePolicy(sourceId))
                    if (!options.sourceEnabled || options.sourceEnabledRevision != originalRevision)
                        throw CancellationException("Original image operation retired")
                }
                val retained = inheritedImageRequest(state, "retained-$forum", forum, originalAdmission)
                val originalReadback = repository.cacheForOffline(retained) { it() }
                assertTrue(originalReadback.verify {})
                val initialTransportCount = Phase2SourceGateway.acceptedCredentialCoverCount()
                inheritedNetworkUsed = false

                library.setSourceEnabled(sourceId, false)
                library.setSourceEnabled(sourceId, true)
                assertTrue(runCatching { originalReadback.verify {} }.exceptionOrNull() is CancellationException)
                assertTrue(inheritedNetworkUsed)
                inheritedNetworkUsed = false
                val retainedStates = mutableListOf<CoverUiState>()
                repository.observe(retained).collect { retainedStates += it }
                assertTrue(retainedStates.last() is CoverUiState.Ready)
                assertTrue(repository.readOffline(retained) {} is CoverUiState.Ready)
                assertTrue(repository.cacheForOffline(retained) { it() }.verify {})
                assertEquals(false, inheritedNetworkUsed)
                assertEquals(initialTransportCount, Phase2SourceGateway.acceptedCredentialCoverCount())

                // Preparation happens after ABA; a fresh media-owner epoch must not replace the old operation.
                val missing = inheritedImageRequest(state, "missing-$forum", forum, originalAdmission)
                val failure = runCatching { repository.cacheForOffline(missing) { it() } }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertTrue(inheritedNetworkUsed)
                assertEquals(initialTransportCount, Phase2SourceGateway.acceptedCredentialCoverCount())
                assertEquals(null, repository.readOffline(missing) {})

                val currentRevision = requireNotNull(library.sourceRemotePolicy(sourceId)).sourceEnabledRevision
                val freshAdmission: suspend () -> Unit = {
                    val options = requireNotNull(library.sourceRemotePolicy(sourceId))
                    if (!options.sourceEnabled || options.sourceEnabledRevision != currentRevision)
                        throw CancellationException("Fresh image operation retired")
                }
                val fresh = inheritedImageRequest(state, "missing-$forum", forum, freshAdmission)
                withTimeout(10_000) {
                    repository.cacheForOffline(fresh) { action ->
                        library.withSourceEnabledRevision(sourceId, currentRevision) {
                            withContext(Dispatchers.Main.immediate) { action() }
                        }
                    }
                }
                assertTrue(repository.readOffline(fresh) {} is CoverUiState.Ready)
                assertEquals(initialTransportCount + 1, Phase2SourceGateway.acceptedCredentialCoverCount())
            }
        } finally {
            cache.clear()
            Phase2SourceGateway.clearCredentialCoverFixture()
            clearCoverCaches()
        }
    }

    private fun inheritedImageRequest(
        state: SourceCoverCacheState,
        scenario: String,
        forum: Boolean,
        networkAdmission: suspend () -> Unit,
    ): CoverRequest {
        val request = optionMediaRequest(state, scenario, MediaKind.READER_ILLUSTRATION)
        val sourceId = requireNotNull(state.sourceId)
        val chapter = SourceChapter("123401", "Illustrations", "https://www.wenku8.net/novel/1/1234/123401.htm")
        val image = ReaderBlock.Image("$scenario-image", ReaderResourceRef.RemoteHttps(request.transportUrl), "Illustration")
        val reference = if (forum) SourceMediaReference.Forum(sourceId, "1234", image, chapter.url,
            networkAdmission = networkAdmission) {} else SourceMediaReference.Chapter(
            ReaderDocument(DocumentIdentity(BookIdentity.Remote(sourceId, "1234"), chapter.chapterId), chapter.title, listOf(image)),
            chapter, networkAdmission = networkAdmission,
        )
        return request.copy(referrerUrl = chapter.url, sourceReference = reference)
    }

    @Test
    fun source_options_keep_cached_covers_and_illustrations_but_prevent_new_media_transport() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        val sourceId = pkg.manifest.sourceId.value
        putCredential(sourceId)
        var cache = SourceCoverCache(context, library = library, isPackageTrusted = { true })
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val initial = cache.resolve(pkg)
            val originalRepository = requireNotNull(initial.repository)
            val retained = listOf(
                optionMediaRequest(initial, "retained-cover", MediaKind.COVER),
                optionMediaRequest(initial, "retained-illustration", MediaKind.READER_ILLUSTRATION),
            )
            for (request in retained) {
                val states = mutableListOf<CoverUiState>()
                originalRepository.observe(request).collect { states += it }
                assertTrue(states.last() is CoverUiState.Ready)
            }
            assertEquals(2, Phase2SourceGateway.acceptedCredentialCoverCount())
            library.setFavoritesPullEnabled(sourceId, false)
            val unrelated = optionMediaRequest(initial, "pull-only-does-not-block-media", MediaKind.READER_ILLUSTRATION)
            val unrelatedStates = mutableListOf<CoverUiState>()
            originalRepository.observe(unrelated).collect { unrelatedStates += it }
            assertTrue(unrelatedStates.last() is CoverUiState.Ready)
            assertEquals(3, Phase2SourceGateway.acceptedCredentialCoverCount())

            library.setSourceEnabled(sourceId, false)
            val beforeDisabled = Phase2SourceGateway.sourceRequestCount()
            assertSame(originalRepository, cache.resolve(pkg).repository)
            for (request in retained) {
                assertTrue(originalRepository.cached(request) is CoverUiState.Ready)
                val states = mutableListOf<CoverUiState>()
                originalRepository.observe(request).collect { states += it }
                assertTrue(states.single() is CoverUiState.Ready)
                assertTrue(originalRepository.readOffline(request) {} is CoverUiState.Ready)
                originalRepository.cacheForOffline(request) { it() }
            }
            cache.clear()
            cache = SourceCoverCache(context, library = library, isPackageTrusted = { true })
            val cold = cache.resolve(pkg)
            assertEquals(initial.credentialRevision, cold.credentialRevision)
            val repository = requireNotNull(cold.repository)
            for (request in retained) {
                val states = mutableListOf<CoverUiState>()
                repository.observe(request).collect { states += it }
                assertTrue("Disabled cold owner must restore durable media", states.last() is CoverUiState.Ready)
            }
            val missing = optionMediaRequest(cold, "disabled-new-illustration", MediaKind.READER_ILLUSTRATION)
            val rejected = mutableListOf<CoverUiState>()
            val failure = runCatching { repository.observe(missing).collect { rejected += it } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(rejected.none { it is CoverUiState.Ready })
            assertEquals(beforeDisabled, Phase2SourceGateway.sourceRequestCount())
            assertEquals(3, Phase2SourceGateway.acceptedCredentialCoverCount())
            library.setSourceEnabled(sourceId, true)
            assertSame(repository, cache.resolve(pkg).repository)
            assertEquals("Re-enable must not submit image requests", beforeDisabled, Phase2SourceGateway.sourceRequestCount())
            val enabled = mutableListOf<CoverUiState>()
            repository.observe(missing).collect { enabled += it }
            assertTrue(enabled.last() is CoverUiState.Ready)
            assertEquals(4, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            cache.clear(); Phase2SourceGateway.clearCredentialCoverFixture(); clearCoverCaches()
        }
    }

    @Test
    fun queued_media_keeps_original_option_epoch_before_loader_dispatch() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        putCredential(pkg.manifest.sourceId.value)
        val cache = SourceCoverCache(context, library = library, isPackageTrusted = { true })
        val loading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val state = cache.resolve(pkg)
            val repository = requireNotNull(state.repository)
            val request = optionMediaRequest(state, "queued-option-aba", MediaKind.COVER)
            val states = mutableListOf<CoverUiState>()
            val before = Phase2SourceGateway.sourceRequestCount()
            val pending = async {
                repository.observe(request).collect {
                    states += it
                    if (it is CoverUiState.Loading) { loading.complete(Unit); release.await() }
                }
            }
            withTimeout(5_000) { loading.await() }
            library.setSourceEnabled(request.sourceId, false)
            library.setSourceEnabled(request.sourceId, true)
            release.complete(Unit)
            val failure = runCatching { withTimeout(5_000) { pending.await() } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(states.none { it is CoverUiState.Ready })
            assertEquals("A queued old request must not regain transport after off/on", before, Phase2SourceGateway.sourceRequestCount())
            val fresh = mutableListOf<CoverUiState>()
            repository.observe(request).collect { fresh += it }
            assertTrue(fresh.last() is CoverUiState.Ready)
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            release.complete(Unit); cache.clear(); Phase2SourceGateway.clearCredentialCoverFixture(); clearCoverCaches()
        }
    }

    @Test
    fun pending_media_response_rejects_source_aba_before_ready_or_durable_cache() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        putCredential(pkg.manifest.sourceId.value)
        val cache = SourceCoverCache(context, library = library, isPackageTrusted = { true })
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover()) { entered.complete(Unit); release.await() }
        try {
            val state = cache.resolve(pkg)
            val repository = requireNotNull(state.repository)
            val request = optionMediaRequest(state, "response-option-aba", MediaKind.READER_ILLUSTRATION)
            val states = mutableListOf<CoverUiState>()
            val pending = async { repository.observe(request).collect { states += it } }
            withTimeout(5_000) { entered.await() }
            library.setSourceEnabled(request.sourceId, false)
            library.setSourceEnabled(request.sourceId, true)
            release.complete(Unit)
            val failure = runCatching { withTimeout(5_000) { pending.await() } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(states.none { it is CoverUiState.Ready })
            assertEquals(null, repository.readOffline(request) {})
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            val fresh = mutableListOf<CoverUiState>()
            repository.observe(request).collect { fresh += it }
            assertTrue(fresh.last() is CoverUiState.Ready)
            assertEquals(2, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            release.complete(Unit); cache.clear(); Phase2SourceGateway.clearCredentialCoverFixture(); clearCoverCaches()
        }
    }

    @Test
    fun fetched_media_rechecks_source_epoch_at_actual_offline_cache_commit() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        putCredential(pkg.manifest.sourceId.value)
        val cache = SourceCoverCache(context, library = library, isPackageTrusted = { true })
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val paused = java.util.concurrent.atomic.AtomicBoolean(false)
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val state = cache.resolve(pkg)
            val repository = requireNotNull(state.repository)
            val request = optionMediaRequest(state, "commit-option-aba", MediaKind.READER_ILLUSTRATION)
            val pending = async {
                repository.cacheForOffline(request) { move ->
                    if (paused.compareAndSet(false, true)) {
                        entered.complete(Unit)
                        check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    move()
                }
            }
            withTimeout(5_000) { entered.await() }
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            library.setSourceEnabled(request.sourceId, false)
            library.setSourceEnabled(request.sourceId, true)
            release.countDown()
            val failure = runCatching { withTimeout(5_000) { pending.await() } }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(null, repository.readOffline(request) {})
            repository.cacheForOffline(request) { it() }
            assertTrue(repository.readOffline(request) {} is CoverUiState.Ready)
            assertEquals(2, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            release.countDown(); cache.clear(); Phase2SourceGateway.clearCredentialCoverFixture(); clearCoverCaches()
        }
    }

    @Test
    fun search_cover_storage_revision_change_before_final_main_move_cannot_commit_old_bytes() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        putCredential(pkg.manifest.sourceId.value)
        val provider = InstalledSourceSearchSessionProvider(context, library, fixtureInstaller)
        val source = requireNotNull(provider.evidence(pkg.manifest.sourceId.value))
        val owner = requireNotNull(provider.covers(source))
        val request = optionMediaRequest(owner.second, "search-final-storage-retirement", MediaKind.COVER)
        val repository = requireNotNull(owner.second.repository)
        val publicationEntered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val paused = java.util.concurrent.atomic.AtomicBoolean()
        var caching: kotlinx.coroutines.Deferred<Throwable?>? = null
        var inspector: SourceCoverCache? = null
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            queryObserver = { sql ->
                if (sql.startsWith("SELECT", ignoreCase = true) && sql.contains("source_remote_policy", ignoreCase = true) &&
                    database.inTransaction() && paused.compareAndSet(false, true)) {
                    publicationEntered.complete(Unit)
                    check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
                }
            }
            caching = async(Dispatchers.IO) {
                runCatching { repository.cacheForOffline(request) { action -> action() } }.exceptionOrNull()
            }
            withTimeout(30_000) { publicationEntered.await() }
            withContext(Dispatchers.IO) { putCredential(request.sourceId, cookieHeader = "fixture_session=replaced") }
            release.countDown()
            assertTrue(withTimeout(30_000) { requireNotNull(caching).await() } is CancellationException)
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            // Inspect the ORIGINAL durable partition, not a new-credential partition whose miss
            // could hide an already committed stale image. This reader performs no transport.
            val probe = SourceCoverCache(context, library = library, credentialAuthority = request.credentialRevision)
            inspector = probe
            val retained = probe.resolve(pkg)
            assertEquals(request.credentialRevision, retained.credentialRevision)
            assertNull(withContext(Dispatchers.IO) { requireNotNull(retained.repository).readOffline(request) {} })
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            release.countDown(); queryObserver = null
            caching?.cancel()
            caching?.join()
            inspector?.clear(); owner.first.clear()
            Phase2SourceGateway.clearCredentialCoverFixture(); clearCoverCaches()
        }
    }

    private fun optionMediaRequest(state: SourceCoverCacheState, scenario: String, kind: MediaKind) = CoverRequest(
        sourceId = requireNotNull(state.sourceId), packageRevision = requireNotNull(state.packageRevision),
        credentialRevision = requireNotNull(state.credentialRevision),
        transportUrl = "https://www.wenku8.net/files/article/image/12/1234/1234s.jpg?e11=$scenario",
        targetWidthPx = 4, targetHeightPx = 6, mediaKind = kind,
        fallback = FallbackSpec("Retained source media", "Wenku8"),
    )

    @Test
    fun aggregate_cover_owner_keeps_retained_media_without_reviving_search_lease() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        putCredential(pkg.manifest.sourceId.value)
        val provider = InstalledSourceSearchSessionProvider(context, library, fixtureInstaller)
        val source = requireNotNull(provider.evidence(pkg.manifest.sourceId.value))
        val initial = requireNotNull(provider.covers(source))
        var retained: Pair<SourceCoverCache, SourceCoverCacheState>? = null
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val request = optionMediaRequest(initial.second, "aggregate-retained-cover", MediaKind.COVER)
            val original = requireNotNull(initial.second.repository)
            val warm = mutableListOf<CoverUiState>()
            original.observe(request).collect { warm += it }
            assertTrue(warm.last() is CoverUiState.Ready)
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            library.setSourceEnabled(request.sourceId, false)
            assertTrue(!provider.isCurrent(source))
            val retainedOwner = requireNotNull(provider.covers(source))
            retained = retainedOwner
            assertEquals(initial.second.credentialRevision, retainedOwner.second.credentialRevision)
            val repository = requireNotNull(retainedOwner.second.repository)
            val cached = mutableListOf<CoverUiState>()
            repository.observe(request).collect { cached += it }
            assertTrue(cached.last() is CoverUiState.Ready)
            val missing = optionMediaRequest(retainedOwner.second, "aggregate-disabled-missing", MediaKind.COVER)
            val before = Phase2SourceGateway.sourceRequestCount()
            val failure = runCatching { repository.observe(missing).collect {} }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(before, Phase2SourceGateway.sourceRequestCount())
            library.setSourceEnabled(request.sourceId, true)
            assertTrue("Re-enable must not revive the captured aggregate query", !provider.isCurrent(source))
            assertEquals(before, Phase2SourceGateway.sourceRequestCount())
            val fresh = mutableListOf<CoverUiState>()
            repository.observe(missing).collect { fresh += it }
            assertTrue(fresh.last() is CoverUiState.Ready)
            assertEquals(2, Phase2SourceGateway.acceptedCredentialCoverCount())
        } finally {
            retained?.first?.clear(); initial.first.clear()
            Phase2SourceGateway.clearCredentialCoverFixture(); clearCoverCaches()
        }
    }

    @Test
    fun presenter_keeps_ready_cover_during_recycled_item_reload() = runBlocking {
        val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
        val secondObservationStarted = CompletableDeferred<Unit>()
        var observations = 0
        val repository = object : CoverRepository {
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                throw AssertionError("Cover presenter must not download Reader resources")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                throw AssertionError("Cover presenter must not read Reader offline resources")
            override fun cached(request: CoverRequest): CoverUiState.Ready? = null

            override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                observations += 1
                if (observations == 1) {
                    emit(CoverUiState.Ready(bitmap))
                } else {
                    emit(CoverUiState.Loading(request.fallback))
                    secondObservationStarted.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        val presenter = SourceCoverPresenter()
        val book = summary("fixture.cover", "recycled", "回收后封面").copy(
            coverUrl = "https://example.com/recycled.png",
            canonicalUrl = "https://example.com/book/recycled",
        )
        try {
            presenter.setVisible(book, true)
            presenter.configure(repository, "fixture.cover", "package", "credential")
            withTimeout(5_000) {
                while (presenter.state(book) !is CoverUiState.Ready) kotlinx.coroutines.yield()
            }
            presenter.setVisible(book, false)
            presenter.setVisible(book, true)
            withTimeout(5_000) { secondObservationStarted.await() }

            val retained = presenter.state(book)
            assertTrue(retained is CoverUiState.StaleReady)
            assertSame(bitmap, (retained as CoverUiState.StaleReady).bitmap)
        } finally {
            presenter.close()
            bitmap.recycle()
        }
    }

    @Test
    fun presenter_returns_memory_cached_cover_synchronously_after_retained_state_trim() = runBlocking {
        val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
        val cachedUrls = hashSetOf<String>()
        val repository = object : CoverRepository {
            override fun cached(request: CoverRequest): CoverUiState.Ready? =
                if (request.transportUrl in cachedUrls) CoverUiState.Ready(bitmap) else null
            override fun observe(request: CoverRequest): kotlinx.coroutines.flow.Flow<CoverUiState> =
                kotlinx.coroutines.flow.flow {
                    cachedUrls += request.transportUrl
                    emit(CoverUiState.Ready(bitmap))
                }
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                error("unused")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? = null
        }
        val presenter = SourceCoverPresenter()
        fun sample(index: Int) = org.tsuyomi.shared.sourcecontract.SourceBookSummary(
            identity = BookIdentity.Remote("fixture.cover", "b-$index"),
            title = "Book $index",
            author = null,
            coverUrl = "https://example.com/c-$index.jpg",
            canonicalUrl = "https://example.com/b/$index",
        )
        try {
            presenter.configure(repository, "fixture.cover", "package", "credential")
            val first = sample(0)
            presenter.setVisible(first, true)
            withTimeout(5_000) {
                while (presenter.state(first) !is CoverUiState.Ready) kotlinx.coroutines.yield()
            }
            presenter.setVisible(first, false)
            // Load >48 distinct covers so `first` is evicted from presenter's retained state map while still warm in memory LRU.
            for (i in 1..55) {
                val next = sample(i)
                presenter.setVisible(next, true)
                withTimeout(5_000) {
                    while ("https://example.com/c-$i.jpg" !in cachedUrls) kotlinx.coroutines.yield()
                }
                presenter.setVisible(next, false)
            }
            val instant = presenter.state(first)
            assertTrue("Expected synchronous Ready from repository.cached() without placeholder flash, got $instant", instant is CoverUiState.Ready)
            assertSame(bitmap, (instant as CoverUiState.Ready).bitmap)
        } finally {
            presenter.close()
            bitmap.recycle()
        }
    }

    @Test
    fun shared_memory_cache_survives_cover_cache_recreation_and_evicts_on_source_retirement() = runBlocking {
        clearCoverCaches()
        val pkg = installFixture()
        val sourceId = pkg.manifest.sourceId.value
        putCredential(sourceId)
        val cache = SourceCoverCache(context, library = library)
        Phase2SourceGateway.useCredentialCoverFixture(encodedCover())
        try {
            val firstState = cache.resolve(pkg)
            val request = optionMediaRequest(firstState, "shared-recreation", MediaKind.COVER)
            val firstRepo = requireNotNull(firstState.repository)
            val ready = firstRepo.observe(request).last() as CoverUiState.Ready
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            // Simulates cross-source Detail switch or route disposal closing the per-route repository.
            cache.clear()
            assertNull(firstRepo.cached(request))
            val reopened = cache.resolve(pkg)
            val secondRepo = requireNotNull(reopened.repository)
            val cached = secondRepo.cached(request.copy(credentialRevision = requireNotNull(reopened.credentialRevision)))
            assertTrue("Expected synchronous Ready from shared cover memory pool after cache.clear()", cached is CoverUiState.Ready)
            assertSame(ready.bitmap, (cached as CoverUiState.Ready).bitmap)
            assertEquals(1, Phase2SourceGateway.acceptedCredentialCoverCount())
            org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(sourceId)
            assertNull(secondRepo.cached(request.copy(credentialRevision = requireNotNull(reopened.credentialRevision))))
        } finally {
            cache.clear()
            Phase2SourceGateway.clearCredentialCoverFixture()
            clearCoverCaches()
        }
    }
    private fun encodedCover(): ByteArray = ByteArrayOutputStream().use { output ->
        val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(20, 40, 60))
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        bitmap.recycle()
        output.toByteArray()
    }

    private fun clearCoverCaches() {
        org.tsuyomi.core.media.api.CoverRepositoryFactory.evictAllMemory()
        context.cacheDir.listFiles()
            ?.filter { file -> file.name.startsWith("cover-") }
            ?.forEach(java.io.File::deleteRecursively)
    }
}