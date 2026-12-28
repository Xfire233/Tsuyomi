/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.navigation.NavHostController
import androidx.navigation.createGraph
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso.pressBack
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotNull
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
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.media.api.CoverMediaFetcher
import org.tsuyomi.core.media.api.CoverMediaPayload
import org.tsuyomi.core.media.api.CoverFailureReason
import org.tsuyomi.core.media.api.CoverRepository
import org.tsuyomi.core.media.api.CoverRepositoryFactory
import org.tsuyomi.core.media.api.CoverRequest
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.MediaKind
import org.tsuyomi.core.database.RoomUpdateStore
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.librarydomain.UpdateCandidate
import org.tsuyomi.shared.librarydomain.UpdatePublicationLease
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.SourceUpdateChapter
import org.tsuyomi.shared.sourcecontract.SourceUpdateOutcome
import org.tsuyomi.shared.sourcecontract.SourceUpdateProbeResult
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
import org.tsuyomi.shared.sourcecontract.RemoteLibraryRemoveOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryRemoveResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryTargetsResult
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.core.webview.CapturedVerifiedPage
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.book.DetailMutationOperation
import org.tsuyomi.feature.book.DetailMutationPhase
import org.tsuyomi.feature.book.DetailCacheAction
import org.tsuyomi.feature.book.DetailCacheMode
import org.tsuyomi.feature.book.DetailChapterCachePhase
import org.tsuyomi.feature.search.SearchLayout
import org.tsuyomi.feature.library.LibraryDropDestination
import org.tsuyomi.feature.library.SystemLibraryFilter
import org.tsuyomi.feature.library.remoteLibrarySelectionId
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.locator.bookmarkPositionKey
import org.tsuyomi.shared.locator.namesSameBookmarkPositionAs
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderLinkTarget
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceDirectoryUnit

@RunWith(AndroidJUnit4::class)
internal class SourceRouteScopedOwnersInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @Test
    fun cached_exact_reader_body_renders_while_directory_is_held_then_next_works() =
        exerciseHeldReaderNext(back = false)

    @Test
    fun back_during_next_chapter_button_keeps_mounted_and_durable_origin_after_late_body() =
        exerciseHeldReaderNext(back = true)

    @Test
    fun back_during_next_chapter_retry_keeps_mounted_and_durable_origin_after_late_body() =
        exerciseHeldReaderNext(back = true, retry = true)

    @Test
    fun prefetched_next_keeps_one_landing_image_request_and_indicates_wait_over_origin() {
        val landing = HeldLanding()
        try {
            exerciseHeldReaderNext(back = false, landing = landing)
        } finally {
            landing.pixels.bitmap.recycle()
        }
    }

    @Test
    fun prefetched_next_uses_admitted_warm_landing_without_waiting_for_observation() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "warm-landing", "Warm landing")
        val first = SourceChapter("origin", "Origin", "https://www.wenku8.net/origin")
        val next = SourceChapter("landing", "Landing", "https://www.wenku8.net/landing")
        val landing = HeldLanding(warm = true)
        try {
            controller { FakeSession(directoryResult = { SourceDirectory(book.identity, listOf(first, next)) },
                chapterResult = { chapter, id ->
                    val body = readerDocument(id, chapter)
                    if (chapter == next) body.copy(blocks = listOf(landing.image)) else body
                }) }.use { flow ->
                flow.open(pkg)
                flow.prepareBook(book)
                flow.prepareChapter(first)
                flow.configureCoverRepository(SourceCoverCacheState(landing, book.identity.sourceId, pkg.packageSha256, "credential"))
                val reader = SourceReaderRouteOwner(flow, SavedStateHandle())
                try {
                    reader.load()
                    coroutineScope { reader.preloadAdjacent(this, true, null, null, null, settleDelayMillis = 0L) }
                    assertTrue(reader.hasCachedResponse(next))
                    reader.selectAdjacentChapter(next, false)
                    assertEquals(0, landing.reads.get())
                    assertSame(landing.pixels, reader.imageStates[landing.image.blockId])
                    assertEquals(next, flow.selectedChapter)
                    assertFalse(reader.loading)
                } finally { reader.dispose() }
            }
        } finally { landing.pixels.bitmap.recycle() }
    }

    private class HeldLanding(private val warm: Boolean = false) : CoverRepository {
        val image = ReaderBlock.Image("landing-art", ReaderResourceRef.RemoteHttps("https://www.wenku8.net/landing.png"), "Landing")
        val pixels = CoverUiState.Ready(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
        val reads = AtomicInteger()
        val release = CompletableDeferred<Unit>()

        override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
            error("Reading is not a download")
        override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
            error("Not an offline transition")
        override fun cached(request: CoverRequest): CoverUiState.Ready? {
            val reference = request.sourceReference as org.tsuyomi.core.media.api.SourceMediaReference.Chapter
            reference.admission()
            assertEquals(reference.chapter.url, request.referrerUrl)
            assertEquals(image, reference.document.blocks.single())
            return pixels.takeIf { warm }
        }
        override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
            check(!warm) { "A warm landing must not wait for observation" }
            reads.incrementAndGet()
            release.await()
            emit(pixels)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    private fun exerciseHeldReaderNext(back: Boolean, retry: Boolean = false, landing: HeldLanding? = null) {
        val pkg = runBlocking { installFixture().also { fixtureInstaller.restoreInstalled() } }
        val book = summary(pkg.manifest.sourceId.value, "held-reader-directory", "Held Reader directory")
        val target = SourceChapter("target", "Cached target chapter", "https://www.wenku8.net/novel/2/200/target.htm")
        val next = SourceChapter("next", "Next chapter from directory", "https://www.wenku8.net/novel/2/200/next.htm")
        val directory = SourceDirectory(book.identity, listOf(target, next))
        val targetDocument = readerDocument(book.identity.remoteBookId, target)
        val nextDocument = readerDocument(book.identity.remoteBookId, next).let {
            if (landing == null) it else it.copy(blocks = listOf(landing.image))
        }
        val directoryEntered = CompletableDeferred<Long>()
        val releaseDirectory = CompletableDeferred<Unit>()
        val nextEntered = CompletableDeferred<Unit>()
        val failFirst = CompletableDeferred<Unit>()
        val releaseNext = CompletableDeferred<Unit>()
        val nextReturned = CompletableDeferred<Unit>()
        val nextReads = AtomicInteger()
        val targetReads = AtomicInteger()
        val covers = SourceCoverCache(context, library = library)
        val models = ViewModelStore()
        val application = context.applicationContext as TsuyomiApplication
        val libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        controller {
            FakeSession(
                directoryResult = { remoteBookId ->
                    assertEquals(book.identity.remoteBookId, remoteBookId)
                    directoryEntered.complete(SystemClock.elapsedRealtime())
                    releaseDirectory.await()
                    directory
                },
                chapterResult = { chapter, remoteBookId ->
                    assertEquals(book.identity.remoteBookId, remoteBookId)
                    if (chapter == target) targetReads.incrementAndGet()
                    if (chapter == next) {
                        if (nextReads.incrementAndGet() == 1 && retry) {
                            nextEntered.complete(Unit)
                            failFirst.await()
                            throw SourceException(SourceErrorCode.NETWORK_TIMEOUT,
                                SourceDiagnostic("adjacent-retry", "chapter", "timeout"))
                        }
                        nextEntered.complete(Unit)
                        if (back) withContext(NonCancellable) {
                            releaseNext.await()
                            nextReturned.complete(Unit)
                        } else releaseNext.await()
                        nextDocument
                    } else readerDocument(remoteBookId, chapter)
                },
            )
        }.use { flow ->
            try {
                runBlocking {
                    withContext(Dispatchers.IO) {
                        NormalizedSourceStore(context).writeDocument(book.identity, targetDocument,
                            SourceGatewayFactory.durableOwner(context, pkg))
                    }
                    withContext(Dispatchers.Main.immediate) {
                        flow.open(pkg)
                        flow.prepareBook(book)
                        flow.prepareChapter(target)
                    }
                }
                runComposeUiTest {
                    val localBook = runOnUiThread { LocalBookFlow(application, SavedStateHandle()).also { models.put("local", it) } }
                    val imports = runOnUiThread { PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("imports", it) } }
                    lateinit var routes: SourceRouteOwner
                    lateinit var nav: NavHostController
                    var reader: SourceReaderRouteOwner? = null
                    setContent {
                        DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                            nav = rememberNavController()
                            routes = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}) }
                            CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                                TsuyomiWindowSize(412, 892), { _, _ -> }, { _, _, _ -> })) {
                                NavHost(nav, startDestination = Routes.Library) {
                                    composable(Routes.Library) {}
                                    sourceRoutes(nav, routes, libraryFlow, PortableReaderPreferences(flow = "scroll"), {},
                                        { _, _, _, _, _ -> }, { _, _, _ -> }, {}, localBook, imports, sourceHomeList = { false })
                                }
                                val readerEntry = nav.currentBackStackEntryAsState().value
                                if (readerEntry?.destination?.route == Routes.Reader) {
                                    reader = rememberSourceReaderRouteOwner(readerEntry, flow)
                                }
                            }
                        } }
                    }

                    val startedAt = runOnIdle {
                        assertFalse("Reader must not inherit an already loaded directory", flow.directoryState is SourceBookState.Content)
                        SystemClock.elapsedRealtime().also { assertTrue(routes.openReader(pkg, book, target, offlineOnly = false)) }
                    }
                    val body = onNodeWithText("${target.title}正文")
                    val nextTag = "reader-bottom-action-下一章"
                    var firstBodyAt: Long? = null
                    fun observeBody(): Boolean = body.isDisplayed().also { displayed ->
                        if (displayed && firstBodyAt == null) firstBodyAt = SystemClock.elapsedRealtime()
                    }
                    var releasedAt: Long
                    val displayedWhileHeld = try {
                        waitUntil(timeoutMillis = 10_000) { observeBody(); directoryEntered.isCompleted }
                        try {
                            waitUntil(timeoutMillis = 5_000) { observeBody() }
                            runOnIdle {
                                assertFalse(releaseDirectory.isCompleted)
                                assertFalse(flow.directoryState is SourceBookState.Content)
                                assertEquals(target, flow.selectedChapter)
                            }
                            onNodeWithTag(nextTag).assertIsNotEnabled()
                            true
                        } catch (_: ComposeTimeoutException) {
                            false // Baseline: release the directory and still prove body and navigation afterwards.
                        }
                    } finally {
                        releasedAt = SystemClock.elapsedRealtime()
                        releaseDirectory.complete(Unit)
                    }
                    waitUntil(timeoutMillis = 10_000) { observeBody() }
                    val bodyMs = requireNotNull(firstBodyAt) - startedAt
                    val evidence = "startToBodyObservedMs=$bodyMs " +
                        "startToDirectoryEnteredMs=${directoryEntered.await() - startedAt} " +
                        "startToDirectoryReleaseMs=${releasedAt - startedAt} bodyDisplayedWhileDirectoryHeld=$displayedWhileHeld"
                    Log.i("N1bReaderFixture", evidence)
                    val enabledNext = onNode(hasTestTag(nextTag) and isEnabled())
                    val nextBody = onNodeWithText("${next.title}正文")
                    waitUntil(timeoutMillis = 10_000) {
                        (flow.directoryState as? SourceBookState.Content)?.value == directory &&
                            nextEntered.isCompleted && enabledNext.isDisplayed()
                    }
                    body.assertIsDisplayed()
                    assertEquals(1, nextReads.get())
                    waitUntil(timeoutMillis = 10_000) {
                        runBlocking { library.progress(book.identity)?.locator?.document } == targetDocument.identity
                    }
                    val originId = runOnIdle { requireNotNull(flow.readerSelectionId) }
                    if (landing != null) {
                        releaseNext.complete(Unit)
                        waitUntil(timeoutMillis = 10_000) { runOnUiThread { reader?.hasCachedResponse(next) == true } }
                        runOnIdle {
                            flow.configureCoverRepository(SourceCoverCacheState(landing, book.identity.sourceId, pkg.packageSha256, "credential"))
                        }
                    }
                    enabledNext.performClick()
                    if (landing != null) {
                        waitUntil(timeoutMillis = 10_000) { landing.reads.get() > 0 }
                        body.assertIsDisplayed()
                        onNodeWithTag("reader-chapter-loading-indicator").assertIsDisplayed()
                        val nextButton = onNodeWithTag(nextTag)
                        nextButton.performTouchInput { click() }
                        nextButton.assertIsNotEnabled()
                        onNodeWithTag("reader-chapter-loading-indicator").assertIsDisplayed()
                        runOnIdle { assertEquals(next, reader?.pendingChapter) }
                        withContext(Dispatchers.Main.immediate) {
                            withTimeout(5_000) {
                                val active = requireNotNull(reader)
                                active.requestAdjacent(next.chapterId, end = false)
                                active.load()
                            }
                        }
                        runOnIdle {
                            assertEquals(1, landing.reads.get())
                            assertEquals(target, flow.selectedChapter)
                            assertEquals(originId, flow.readerSelectionId)
                        }
                    }
                    // The real route has begun loading the selected target, not merely dispatched the click.
                    waitUntil(timeoutMillis = 10_000) {
                        runOnUiThread { reader?.let { it.loading && it.pendingChapter == next } == true }
                    }
                    if (retry) {
                        failFirst.complete(Unit)
                        val retryAction = onNodeWithText("重试网络请求")
                        waitUntil(timeoutMillis = 10_000) { retryAction.isDisplayed() }
                        assertEquals(1, nextReads.get())
                        retryAction.performClick()
                        waitUntil(timeoutMillis = 10_000) {
                            nextReads.get() == 2 && runOnUiThread { reader?.let { it.loading && it.pendingChapter == next } == true }
                        }
                    }
                    body.assertIsDisplayed()
                    assertFalse(nextBody.isDisplayed())
                    runOnIdle { assertEquals(targetDocument.identity, reader?.document?.identity) }
                    assertEquals(targetDocument.identity, runBlocking { library.progress(book.identity)?.locator?.document })
                    if (back) {
                        pressBack()
                        runOnIdle {
                            assertFalse(requireNotNull(reader).loading)
                            assertNull(reader?.pendingChapter)
                            assertEquals(target, flow.selectedChapter)
                        }
                        releaseNext.complete(Unit)
                        waitUntil(timeoutMillis = 10_000) { nextReturned.isCompleted }
                        body.assertIsDisplayed()
                        assertFalse(nextBody.isDisplayed())
                        val origin = runOnIdle {
                            assertEquals(Routes.Reader, nav.currentDestination?.route)
                            assertEquals(targetDocument.identity, reader?.document?.identity)
                            assertEquals(originId, flow.readerSelectionId)
                            val saved = requireNotNull(nav.currentBackStackEntry).savedStateHandle
                            assertEquals(originId, saved.get<String>(ReaderSelectionIdKey))
                            val bytes = requireNotNull(saved.get<ByteArray>(ReaderChapterKey))
                            assertEquals(target, SourceValueCodec.decodeReaderChapter(bytes, book.identity))
                            SourceFlowSnapshot(book, target, saved.get<String>(ReaderHandoverGenerationKey), selectionId = originId)
                        }
                        assertTrue(flow.committedReaderTarget(origin))
                        assertEquals(targetDocument.identity, library.progress(book.identity)?.locator?.document)
                        return@runComposeUiTest
                    }
                    if (landing == null) releaseNext.complete(Unit) else landing.release.complete(Unit)
                    waitUntil(timeoutMillis = 10_000) {
                        (if (landing == null) nextBody.isDisplayed() else !body.isDisplayed()) &&
                            runBlocking { library.progress(book.identity)?.locator?.document } == nextDocument.identity
                    }
                    val locator = requireNotNull(runBlocking { library.progress(book.identity)?.locator })
                    assertEquals(nextDocument.identity, locator.document)
                    if (landing == null) {
                        assertEquals(nextDocument.blocks.single().blockId, locator.blockId)
                        assertEquals(0, locator.characterOffset)
                    } else {
                        assertEquals(landing.image.blockId, locator.blockId)
                        onNodeWithTag("reader-chapter-loading-indicator").assertDoesNotExist()
                        runOnIdle {
                            assertEquals(1, landing.reads.get())
                            assertSame(landing.pixels, reader?.imageStates?.get(landing.image.blockId))
                            assertEquals(landing.image.blockId, reader?.restoredLocator?.blockId)
                            assertNull(reader?.pendingChapter)
                        }
                    }
                    runOnIdle {
                        assertEquals(Routes.Reader, nav.currentDestination?.route)
                        assertEquals(next, flow.selectedChapter)
                        assertEquals(nextDocument.blocks, reader?.document?.blocks)
                        assertEquals("Next must inherit the already-started acquisition", 1, nextReads.get())
                        assertEquals("The exact target must use its normalized cached body", 0, targetReads.get())
                    }
                    assertTrue(evidence, displayedWhileHeld)
                }
            } finally {
                releaseDirectory.complete(Unit)
                failFirst.complete(Unit)
                releaseNext.complete(Unit)
                landing?.release?.complete(Unit)
                runBlocking(Dispatchers.Main.immediate) { covers.clear(); models.clear() }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun detail_announces_explicit_unavailable_ranges_once_and_keeps_real_chapter_navigation() {
        val pkg = runBlocking { installFixture().also { fixtureInstaller.restoreInstalled() } }
        val sourceId = pkg.manifest.sourceId.value
        val mixed = summary(sourceId, "mixed-directory", "部分章节可读")
        val numberingGap = summary(sourceId, "numbering-gap", "仅章号跳跃")
        val unavailable = summary(sourceId, "unavailable-directory", "章节均无链接")
        val books = listOf(mixed, numberingGap, unavailable).associateBy { it.identity.remoteBookId }
        val first = SourceChapter("239", "第239章 正文入口", "https://www.wenku8.net/book/chapter-239.htm")
        val last = SourceChapter("242", "第242章 正文入口", "https://www.wenku8.net/book/chapter-242.htm")
        val directoryStarted = CompletableDeferred<Unit>()
        val releaseDirectory = CompletableDeferred<Unit>()
        val application = context.applicationContext as TsuyomiApplication
        val covers = SourceCoverCache(context, library = library)
        val models = ViewModelStore()
        val libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        runBlocking {
            books.values.forEach { book ->
                library.addToLibrary(LibraryBook(book.identity, book.title, Instant.EPOCH, Instant.EPOCH,
                    author = book.author, canonicalUrl = book.canonicalUrl))
            }
            library.saveProgress(ReadingProgress(unavailable.identity,
                ReaderLocator(DocumentIdentity(unavailable.identity, first.chapterId), blockId = "old-position",
                    characterOffset = 0, chapterProgress = 0.2, capturedAt = Instant.EPOCH)))
        }
        controller {
            FakeSession(
                detail = { source -> SourceBookDetail(books.getValue(source.identity.remoteBookId), null, emptyList(), null) },
                directoryResult = { id ->
                    val identity = books.getValue(id).identity
                    when (id) {
                        mixed.identity.remoteBookId -> {
                            directoryStarted.complete(Unit)
                            releaseDirectory.await()
                            SourceDirectory(identity, listOf(first, last), unavailableChapterRanges = listOf(1..238, 241..241))
                        }
                        unavailable.identity.remoteBookId ->
                            SourceDirectory(identity, emptyList(), unavailableChapterRanges = listOf(1..238))
                        else -> SourceDirectory(identity, listOf(first, last))
                    }
                },
                chapterResult = { chapter, id -> readerDocument(id, chapter) },
            )
        }.use { flow ->
            try {
                runComposeUiTest {
                    val localBook = runOnUiThread { LocalBookFlow(application, SavedStateHandle()).also { models.put("local", it) } }
                    val imports = runOnUiThread { PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("imports", it) } }
                    lateinit var nav: NavHostController
                    lateinit var routes: SourceRouteOwner
                    val uriHandler = object : UriHandler {
                        override fun openUri(uri: String) = error("A chapter availability notice must not open a website")
                    }
                    setContent {
                        DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                            nav = rememberNavController()
                            routes = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}) }
                            CompositionLocalProvider(
                                LocalUriHandler provides uriHandler,
                                LocalDestinationScaffold provides DestinationScaffold(
                                    TsuyomiWindowSize(412, 892), { _, _ -> }, { _, _, _ -> }),
                            ) {
                                NavHost(nav, startDestination = Routes.Library) {
                                    composable(Routes.Library) {}
                                    sourceRoutes(nav, routes, libraryFlow, PortableReaderPreferences(flow = "scroll"), {},
                                        { _, _, _, _, _ -> }, { _, _, _ -> }, {}, localBook, imports, sourceHomeList = { false })
                                }
                            }
                        } }
                    }

                    fun open(identity: BookIdentity.Remote) {
                        waitForIdle()
                        runBlocking(Dispatchers.Main.immediate) {
                            assertTrue(routes.openLibraryDetail(requireNotNull(library.libraryEntry(identity))))
                        }
                    }
                    val noticeText = "第 1–238 章等 2 段章节无可读内容，请检查原页面。"
                    val notice = onNodeWithText(noticeText)
                    val exactAction = "查看无可读内容的章节"
                    val orderAscending = "当前顺序：正序，点按切换"
                    val orderDescending = "当前顺序：倒序，点按切换"
                    val directory = onNodeWithTag("book-detail-scroll")

                    open(mixed.identity)
                    waitUntil(timeoutMillis = 10_000) { directoryStarted.isCompleted }
                    notice.assertDoesNotExist()
                    onNodeWithText(exactAction).assertDoesNotExist()
                    releaseDirectory.complete(Unit)
                    waitUntil(timeoutMillis = 10_000) { notice.isDisplayed() }
                    directory.performScrollToNode(hasText(exactAction))
                    onNodeWithText(exactAction).performClick()
                    onNodeWithText("第 1–238 章\n第 241 章\n\n请检查原页面。").assertIsDisplayed()
                    onNodeWithText("关闭").performClick()
                    mainClock.advanceTimeBy(6_000)
                    waitUntil(timeoutMillis = 10_000) { !notice.isDisplayed() }

                    directory.performScrollToNode(hasContentDescription(orderAscending))
                    onNodeWithContentDescription(orderAscending).performClick()
                    onNodeWithContentDescription(orderDescending).assertIsDisplayed()
                    notice.assertDoesNotExist()
                    directory.performScrollToNode(hasTestTag("detail-chapter-${first.chapterId}"))
                    onNodeWithTag("detail-chapter-${first.chapterId}").performClick()
                    waitUntil(timeoutMillis = 10_000) { onNodeWithText("${first.title}正文").isDisplayed() }
                    runOnIdle { assertTrue(nav.popBackStack()) }
                    waitUntil(timeoutMillis = 10_000) { directory.isDisplayed() }
                    notice.assertDoesNotExist()
                    runOnIdle { assertTrue(nav.popBackStack()) }

                    open(numberingGap.identity)
                    waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText("2章")).fetchSemanticsNodes().isNotEmpty() }
                    notice.assertDoesNotExist()
                    onNodeWithText(exactAction).assertDoesNotExist()
                    runOnIdle { assertTrue(nav.popBackStack()) }

                    open(unavailable.identity)
                    val allUnavailableNotice = onNodeWithText("第 1–238 章无可读内容，请检查原页面。")
                    waitUntil(timeoutMillis = 10_000) { allUnavailableNotice.isDisplayed() }
                    directory.performScrollToNode(hasText("0章"))
                    onNodeWithTag("detail-reading-fab").assertDoesNotExist()
                    onNodeWithTag("detail-chapter-${first.chapterId}").assertDoesNotExist()
                    onNodeWithContentDescription(orderAscending).assertIsNotEnabled()
                    notice.assertDoesNotExist()
                    runOnIdle { assertEquals(Routes.Detail, nav.currentDestination?.route) }
                }
            } finally {
                releaseDirectory.complete(Unit)
                runBlocking(Dispatchers.Main.immediate) { covers.clear(); models.clear() }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun detail_chapter_tap_shows_unavailable_dialog_and_recovers_after_reload() {
        val pkg = runBlocking { installFixture().also { fixtureInstaller.restoreInstalled() } }
        val sourceId = pkg.manifest.sourceId.value
        val book = summary(sourceId, "retired-detail-entry", "会话失效详情")
        val chapter = SourceChapter("239", "第239章 正文入口", "https://www.wenku8.net/book/chapter-239.htm")
        val application = context.applicationContext as TsuyomiApplication
        val covers = SourceCoverCache(context, library = library)
        val models = ViewModelStore()
        val libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        runBlocking {
            library.addToLibrary(LibraryBook(book.identity, book.title, Instant.EPOCH, Instant.EPOCH,
                author = book.author, canonicalUrl = book.canonicalUrl))
        }
        controller {
            FakeSession(
                detail = { SourceBookDetail(book, null, emptyList(), null) },
                directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
                chapterResult = { target, id -> readerDocument(id, target) },
            )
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
                            routes = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}) }
                            CompositionLocalProvider(
                                LocalDestinationScaffold provides DestinationScaffold(
                                    TsuyomiWindowSize(412, 892), { _, _ -> }, { _, _, _ -> }),
                            ) {
                                NavHost(nav, startDestination = Routes.Library) {
                                    composable(Routes.Library) {}
                                    sourceRoutes(nav, routes, libraryFlow, PortableReaderPreferences(flow = "scroll"), {},
                                        { _, _, _, _, _ -> }, { _, _, _ -> }, {}, localBook, imports, sourceHomeList = { false })
                                }
                            }
                        } }
                    }
                    waitForIdle()
                    runBlocking(Dispatchers.Main.immediate) {
                        assertTrue(routes.openLibraryDetail(requireNotNull(library.libraryEntry(book.identity))))
                    }
                    val directory = onNodeWithTag("book-detail-scroll")
                    val rowTag = "detail-chapter-${chapter.chapterId}"
                    val detailEntry = requireNotNull(runOnUiThread { nav.currentBackStackEntry })
                    val detailOwner = runOnUiThread { sourceDetailRouteOwner(detailEntry, flow) {} }
                    waitUntil(timeoutMillis = 10_000) {
                        onAllNodes(hasText("1章")).fetchSemanticsNodes().isNotEmpty()
                    }
                    directory.performScrollToNode(hasTestTag(rowTag))
                    runOnUiThread { flow.modern.retire() }
                    onNodeWithTag(rowTag).performClick()
                    onNodeWithText(application.getString(R.string.forum_entry_unavailable)).assertIsDisplayed()
                    runOnIdle {
                        assertEquals(Routes.Detail, nav.currentDestination?.route)
                        assertEquals(null, flow.selectedChapter)
                    }
                    onNodeWithText(application.getString(R.string.detail_reload)).performClick()
                    waitUntil(timeoutMillis = 10_000) {
                        runOnUiThread { detailOwner.hasCurrentSession && flow.selectedBook?.identity == book.identity } &&
                            onAllNodes(hasTestTag(rowTag)).fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithTag(rowTag).performClick()
                    waitUntil(timeoutMillis = 10_000) { onNodeWithText("${chapter.title}正文").isDisplayed() }
                }
            } finally {
                runBlocking(Dispatchers.Main.immediate) { covers.clear(); models.clear() }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun detail_chapter_row_reopens_after_returning_from_reader() {
        val pkg = runBlocking { installFixture().also { fixtureInstaller.restoreInstalled() } }
        val sourceId = pkg.manifest.sourceId.value
        val book = summary(sourceId, "detail-return-${java.util.UUID.randomUUID()}", "返回详情重进章节")
        val chapter1 = SourceChapter("239", "第239章 首章", "https://www.wenku8.net/book/chapter-239.htm")
        val chapter2 = SourceChapter("240", "第240章 次章", "https://www.wenku8.net/book/chapter-240.htm")
        val application = context.applicationContext as TsuyomiApplication
        val covers = SourceCoverCache(context, library = library)
        val models = ViewModelStore()
        val libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        runBlocking {
            library.addToLibrary(LibraryBook(book.identity, book.title, Instant.EPOCH, Instant.EPOCH,
                author = book.author, canonicalUrl = book.canonicalUrl))
        }
        val snapshotEntered = CompletableDeferred<Unit>()
        val releaseSnapshot = CompletableDeferred<Unit>()
        val delegate = application.preferencesDataStore
        val snapshots = SourceFlowSnapshotStore(object : DataStore<Preferences> by delegate {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                snapshotEntered.complete(Unit)
                releaseSnapshot.await()
                return delegate.updateData(transform)
            }
        })
        runBlocking(Dispatchers.IO) {
            val authority = SourceGatewayFactory.durableOwner(context, pkg)
            NormalizedSourceStore(context).apply {
                writeDetail(SourceBookDetail(book, null, emptyList(), null), authority)
                writeDirectory(SourceDirectory(book.identity, listOf(chapter1, chapter2)), authority)
            }
        }
        SourceFlowController(context, library, snapshots, fixtureInstaller::remoteCapabilitySetFingerprint, openSession = {
            FakeSession(
                detail = { SourceBookDetail(book, null, emptyList(), null) },
                directoryResult = { SourceDirectory(book.identity, listOf(chapter1, chapter2)) },
                chapterResult = { target, id -> readerDocument(id, target) },
            )
        }).use { flow ->
            try {
                runComposeUiTest {
                    val localBook = runOnUiThread { LocalBookFlow(application, SavedStateHandle()).also { models.put("local", it) } }
                    val imports = runOnUiThread { PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("imports", it) } }
                    lateinit var nav: NavHostController
                    lateinit var routes: SourceRouteOwner
                    setContent {
                        DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                            nav = rememberNavController()
                            routes = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}) }
                            CompositionLocalProvider(
                                LocalDestinationScaffold provides DestinationScaffold(
                                    TsuyomiWindowSize(412, 892), { _, _ -> }, { _, _, _ -> }),
                            ) {
                                NavHost(nav, startDestination = Routes.Library) {
                                    composable(Routes.Library) {}
                                    sourceRoutes(nav, routes, libraryFlow, PortableReaderPreferences(flow = "scroll"), {},
                                        { _, _, _, _, _ -> },
                                        { _, _, _ -> }, {}, localBook, imports, sourceHomeList = { false })
                                }
                            }
                        } }
                    }
                    waitForIdle()
                    runBlocking(Dispatchers.Main.immediate) {
                        assertTrue(routes.openLibraryDetail(requireNotNull(library.libraryEntry(book.identity))))
                    }
                    val row1Tag = "detail-chapter-${chapter1.chapterId}"
                    val row2Tag = "detail-chapter-${chapter2.chapterId}"
                    waitUntil(timeoutMillis = 10_000) {
                            onAllNodes(hasText("2章")).fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithTag("book-detail-scroll").performScrollToNode(hasTestTag(row1Tag))
                    onNodeWithTag(row1Tag).performClick()
                    waitUntil(timeoutMillis = 10_000) { onNodeWithText("${chapter1.title}正文").isDisplayed() }
                    val handover = runOnUiThread { nav.currentBackStackEntry?.savedStateHandle?.get<String>(ReaderHandoverGenerationKey) }
                    val targetSelection = SourceFlowSnapshot(book, chapter1, handover)
                    assertFalse("An uncommitted back-stack target must not restore after process death",
                        runBlocking { flow.committedReaderTarget(targetSelection) })
                    // A cached row accepts the tap before selection persistence returns.
                    runBlocking { withTimeout(5_000) { snapshotEntered.await() } }
                    releaseSnapshot.complete(Unit)
                    waitUntil(timeoutMillis = 10_000) { runBlocking { flow.committedReaderTarget(targetSelection) } }

                    runOnUiThread {
                        assertEquals(chapter1, flow.selectedChapter)
                        assertTrue(nav.navigateUp())
                    }
                    waitUntil(timeoutMillis = 10_000) {
                        runOnUiThread { nav.currentDestination?.route == Routes.Detail } &&
                            onAllNodes(hasTestTag(row2Tag)).fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithTag("book-detail-scroll").performScrollToNode(hasTestTag(row2Tag))
                    onNodeWithTag(row2Tag).performClick()
                    waitUntil(timeoutMillis = 10_000) { onNodeWithText("${chapter2.title}正文").isDisplayed() }

                    runOnUiThread {
                        assertTrue(nav.navigateUp())
                    }
                    waitUntil(timeoutMillis = 10_000) {
                        runOnUiThread { nav.currentDestination?.route == Routes.Detail } &&
                            onAllNodes(hasTestTag(row1Tag)).fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithTag("book-detail-scroll").performScrollToNode(hasTestTag(row1Tag))
                    onNodeWithTag(row1Tag).performClick()
                    waitUntil(timeoutMillis = 10_000) { onNodeWithText("${chapter1.title}正文").isDisplayed() }
                }
            } finally {
                runBlocking(Dispatchers.Main.immediate) { covers.clear(); models.clear() }
                releaseSnapshot.complete(Unit)
            }
        }
    }

    @Test
    fun in_reader_toc_and_cross_chapter_locator_keep_mounted_document_until_atomic_swap() = runBlocking {
        withContext(Dispatchers.Main.immediate) {
            val packageInfo = installFixture()
            for (useLocator in listOf(false, true)) {
                val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "mounted-transition-$useLocator", "连续阅读")
                val first = SourceChapter("first", "第一章", "https://www.wenku8.net/book/mounted-transition/first")
                val second = SourceChapter("second", "第二章", "https://www.wenku8.net/book/mounted-transition/second")
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val requests = mutableListOf<String>()
                controller { FakeSession(
                    directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                    chapterResult = { chapter, remoteBookId ->
                        requests += chapter.chapterId
                        if (chapter == second) { entered.complete(Unit); release.await() }
                        readerDocument(remoteBookId, chapter)
                    },
                ) }.use { flow ->
                    flow.open(packageInfo)
                    flow.prepareBook(book)
                    flow.prepareChapter(first)
                    val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
                    owner.load()
                    val mounted = requireNotNull(owner.document)
                    val observed = mutableListOf<ReaderDocument?>()
                    val observation = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                        androidx.compose.runtime.snapshotFlow { owner.document }.collect { observed += it }
                    }
                    val target = ReaderLocator(DocumentIdentity(book.identity, second.chapterId),
                        blockId = "p-${second.chapterId}", characterOffset = 1, capturedAt = Instant.EPOCH)
                    val transition = async(start = CoroutineStart.UNDISPATCHED) {
                        if (useLocator) owner.selectLocator(target)
                        else { owner.selectChapter(second); assertEquals(mounted, owner.document); owner.load() }
                    }
                    try {
                        withTimeout(5_000) { entered.await() }
                        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                        yield()
                        assertEquals(mounted, owner.document)
                        assertEquals(first, owner.currentChapter)
                        assertEquals(second, owner.pendingChapter)
                        assertTrue(owner.loading)
                        release.complete(Unit)
                        withTimeout(5_000) { transition.await() }
                        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                        yield()
                        assertEquals(second.chapterId, owner.document?.identity?.contentId)
                        assertEquals(second, owner.currentChapter)
                        assertNull(owner.pendingChapter)
                        assertFalse(owner.loading)
                        if (useLocator) assertEquals(target, owner.restoredLocator)
                        val secondDocument = owner.document
                        owner.selectChapter(first)
                        assertEquals(secondDocument, owner.document)
                        owner.load()
                        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                        yield()
                        assertEquals(mounted, owner.document)
                        assertEquals(listOf(first.chapterId, second.chapterId), requests)
                        assertTrue("Mounted observations must never include a null frame", observed.isNotEmpty() && observed.none { it == null })
                    } finally {
                        release.complete(Unit)
                        transition.cancelAndJoin()
                        observation.cancelAndJoin()
                        owner.dispose()
                    }
                }
            }
        }
    }

    @Test
    fun detail_state_and_local_metadata_belong_to_the_route_entry() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "200", "详情测试")
        val detailCover = "https://www.wenku8.net/image/2/200/200s.jpg"
        val chapters = listOf(SourceChapter("1", "第一章", "https://www.wenku8.net/novel/2/200/1.htm"))
        controller {
            FakeSession(
                detail = { summary ->
                    SourceBookDetail(summary.copy(title = "详情测试", coverUrl = detailCover), "简介", listOf("来源标签"), "连载")
                },
                directoryResult = { SourceDirectory(book.identity, chapters) },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val savedState = SavedStateHandle()
            val owner = SourceDetailRouteOwner(flow, savedState) {}

            owner.loadAll()

            assertEquals("详情测试", (owner.state as SourceBookState.Content).value.summary.title)
            assertEquals(detailCover, owner.selectedBook?.coverUrl)
            assertEquals("第一章", (owner.directoryState as SourceBookState.Content).value.chapters.single().title)
            assertEquals(false, owner.unreadOnly.value)
            assertEquals(false, owner.descending.value)
            owner.toggleUnreadOnly()
            owner.toggleOrder()
            val restored = SourceDetailRouteOwner(flow, savedState) {}
            assertEquals(true, restored.unreadOnly.value)
            assertEquals(true, restored.descending.value)

            owner.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name)
            assertTrue(owner.localState.inLibrary)
            assertEquals(detailCover, library.libraryEntry(book.identity)?.book?.coverUrl)
            assertEquals(setOf("来源标签"), library.libraryEntry(book.identity)?.book?.remoteTags)
            owner.setRating(4)
            owner.addTag("本地标签")
            owner.setReadLater(book.identity, true)
            assertEquals(4, owner.localState.rating)
            assertEquals(listOf("本地标签"), owner.localState.localTags)
            assertEquals(true, owner.localState.readLater)
            flow.saveProgress(
                ReaderLocator(
                    document = DocumentIdentity(book.identity, "1"),
                    blockId = "paragraph-1",
                    characterOffset = 0,
                    chapterProgress = 0.1,
                    capturedAt = Instant.EPOCH,
                ),
                LocatorPrecision.DEGRADED,
            )
            assertEquals(detailCover, library.libraryEntry(book.identity)?.book?.coverUrl)
            owner.execute(SourceDetailRouteOwner.Command.REMOVE_FROM_LIBRARY.name)
            assertEquals(false, owner.localState.inLibrary)
            assertEquals(4, owner.localState.rating)
            assertEquals(listOf("本地标签"), owner.localState.localTags)
            assertEquals(true, owner.localState.readLater)
            assertEquals("1", owner.localState.progressChapterId)
            assertTrue(library.libraryEntries().none { it.book.identity == book.identity })
            assertTrue(library.readLaterEntries().any { it.book.identity == book.identity })
            owner.setReadLater(book.identity, false)
            assertEquals(false, owner.localState.readLater)
            assertEquals(false, owner.localState.inLibrary)
            owner.addTag("取消固定后标签")
            assertTrue(owner.localState.localTags.containsAll(setOf("本地标签", "取消固定后标签")))
            assertTrue(library.libraryEntries().none { it.book.identity == book.identity })
            owner.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name)
            assertTrue(owner.localState.inLibrary)
            assertEquals(4, owner.localState.rating)
            assertEquals(setOf("本地标签", "取消固定后标签"), owner.localState.localTags.toSet())
            assertEquals("1", owner.localState.progressChapterId)
        }
    }

    @Test
    fun unpinned_directory_reader_admission_refreshes_detail_continue_state() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "unpinned-progress", "未入书架进度")
        val first = SourceChapter("first", "第一章", "https://www.wenku8.net/novel/2/200/first.htm")
        val selected = SourceChapter("selected", "第二章", "https://www.wenku8.net/novel/2/200/selected.htm")
        fun session() = FakeSession(
            detail = { summary -> SourceBookDetail(summary, "简介", emptyList(), "连载") },
            directoryResult = { SourceDirectory(book.identity, listOf(first, selected)) },
            chapterResult = { chapter, remoteBookId -> readerDocument(remoteBookId, chapter) },
        )

        controller { session() }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val detailOwner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            detailOwner.loadAll()

            assertFalse(detailOwner.localState.inLibrary)
            assertEquals(false, detailOwner.localState.readLater)
            assertNull(detailOwner.localState.progressChapterId)

            flow.prepareChapter(selected)
            val readerOwner = SourceReaderRouteOwner(flow, SavedStateHandle())
            readerOwner.load()
            val mounted = requireNotNull(readerOwner.document)
            assertTrue(readerOwner.recordMountedDocument(mounted, readerOwner.documentGeneration))

            assertNull(library.libraryEntry(book.identity))
            assertEquals(selected.chapterId, library.progress(book.identity)?.locator?.document?.contentId)
            // A later catalog update must not be reverted by a page turn from an older Reader summary.
            val newer = requireNotNull(library.book(book.identity)).copy(title = "更新后的书名")
            library.saveBook(newer)
            val mountedLocator = requireNotNull(library.progress(book.identity)).locator
            val simultaneous = mountedLocator.copy(characterOffset = 1)
            flow.saveProgress(simultaneous, simultaneous.precision)
            assertEquals(mountedLocator, library.progress(book.identity)?.locator)
            val turn = simultaneous.copy(capturedAt = mountedLocator.capturedAt.plusMillis(1))
            flow.saveProgress(turn, turn.precision)
            assertEquals(newer, library.book(book.identity))
            assertEquals(turn, library.progress(book.identity)?.locator)

            assertFalse(detailOwner.localState.inLibrary)
            assertEquals(false, detailOwner.localState.readLater)
            assertEquals(selected.chapterId, detailOwner.localState.progressChapterId)

            val restoredDetailOwner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            assertFalse(restoredDetailOwner.localState.inLibrary)
            assertEquals(selected.chapterId, restoredDetailOwner.localState.progressChapterId)
        }

        controller { session() }.use { restoredFlow ->
            restoredFlow.open(packageInfo)
            restoredFlow.prepareBook(book)
            val restoredDetailOwner = SourceDetailRouteOwner(restoredFlow, SavedStateHandle()) {}
            assertFalse(restoredDetailOwner.localState.inLibrary)
            assertEquals(false, restoredDetailOwner.localState.readLater)
            assertEquals(selected.chapterId, restoredDetailOwner.localState.progressChapterId)
        }
    }

    @Test
    fun tag_editor_draft_restores_and_failure_preserves_it_without_pinning() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "tag-editor", "标签编辑")
        val chapter = SourceChapter("1", "第一章", "https://www.wenku8.net/novel/2/200/1.htm")
        controller {
            FakeSession(
                detail = { summary -> SourceBookDetail(summary, "简介", listOf("来源标签"), "连载") },
                directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val savedState = SavedStateHandle()
            val owner = SourceDetailRouteOwner(flow, savedState) {}
            owner.loadAll()
            assertTrue(owner.localState.localTagsEditable)

            owner.openTagEditor()
            owner.updateTagDraft("待恢复标签")
            val restored = SourceDetailRouteOwner(flow, savedState) {}
            assertTrue(restored.tagEditorOpen.value)
            assertEquals("待恢复标签", restored.tagDraft.value)
            restored.loadAll(offlineOnly = true)
            restored.dismissTagEditor()
            assertFalse(restored.tagEditorOpen.value)
            assertEquals("", restored.tagDraft.value)

            restored.openTagEditor()
            restored.updateTagDraft("首次标签")
            restored.confirmTagEditor()
            assertFalse(restored.tagEditorOpen.value)
            restored.openTagEditor()
            restored.updateTagDraft(" 首次标签 ")
            restored.confirmTagEditor()
            assertEquals(setOf("首次标签"), library.libraryEntry(book.identity)?.localTags)
            assertEquals("", restored.tagDraft.value)
            assertFalse(restored.localState.inLibrary)

            library.setLocalTags(book.identity, (1..64).map { "tag-$it" })
            flow.remoteLibrary.refreshSelection(book)
            restored.openTagEditor()
            restored.updateTagDraft("超出上限")
            restored.confirmTagEditor()

            assertTrue(restored.tagEditorOpen.value)
            assertEquals("超出上限", restored.tagDraft.value)
            assertEquals(DetailMutationPhase.ERROR, restored.mutation?.phase)
            assertEquals(64, library.libraryEntry(book.identity)?.localTags?.size)
            assertFalse(restored.localState.inLibrary)
        }
    }

    @Test
    fun cache_detail_selects_without_fetching_then_persists_only_explicit_chapters() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "cache-selected", "选择缓存")
        val first = SourceChapter("cache-1", "第一章", "https://www.wenku8.net/novel/2/200/cache-1.htm")
        val second = SourceChapter("cache-2", "第二章", "https://www.wenku8.net/novel/2/200/cache-2.htm")
        val chapterRequests = mutableListOf<String>()
        var detailRequests = 0
        var directoryRequests = 0
        controller {
            FakeSession(
                detail = { summary ->
                    detailRequests++
                    SourceBookDetail(summary, "缓存简介", emptyList(), "连载")
                },
                directoryResult = {
                    directoryRequests++
                    SourceDirectory(book.identity, listOf(first, second))
                },
                chapterResult = { chapter, remoteBookId ->
                    chapterRequests += chapter.chapterId
                    readerDocument(remoteBookId, chapter)
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            owner.loadAll()
            flow.prepareChapter(second)
            flow.saveProgress(
                ReaderLocator(
                    document = DocumentIdentity(book.identity, second.chapterId),
                    blockId = "p-${second.chapterId}",
                    characterOffset = 3,
                    chapterProgress = 0.3,
                    capturedAt = SOURCE_FLOW_TEST_TIME,
                ),
                LocatorPrecision.EXACT,
            )

            owner.execute(SourceDetailRouteOwner.Command.CACHE_DETAIL.name)

            assertTrue(owner.cacheState.selecting)
            assertEquals(1, detailRequests)
            assertEquals(1, directoryRequests)
            assertEquals(emptyList<String>(), chapterRequests)
            owner.handleCacheAction(DetailCacheAction.Cancel)
            assertEquals(1, detailRequests)
            assertEquals(1, directoryRequests)
            assertEquals(emptyList<String>(), chapterRequests)
            owner.handleCacheAction(DetailCacheAction.Toggle(first.chapterId))
            owner.handleCacheAction(DetailCacheAction.ToggleAll(setOf(second.chapterId, "outside-directory")))
            assertEquals(setOf(first.chapterId, second.chapterId), owner.cacheState.selectedChapterIds)
            owner.handleCacheAction(DetailCacheAction.ToggleAll(setOf(second.chapterId)))
            assertEquals(setOf(first.chapterId), owner.cacheState.selectedChapterIds)
            owner.handleCacheAction(DetailCacheAction.Start)

            assertEquals(listOf(first.chapterId), chapterRequests)
            assertEquals(DetailChapterCachePhase.CACHED, owner.cacheState.chapters[first.chapterId])
            assertEquals(emptySet<String>(), owner.cacheState.selectedChapterIds)
            owner.handleCacheAction(DetailCacheAction.ToggleAll(setOf(first.chapterId, second.chapterId)))
            assertEquals(setOf(second.chapterId), owner.cacheState.selectedChapterIds)
            val restoredOwner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            restoredOwner.refreshCachedChapterStatuses()
            assertEquals(DetailChapterCachePhase.CACHED, restoredOwner.cacheState.chapters[first.chapterId])
            assertEquals(null, restoredOwner.cacheState.chapters[second.chapterId])
            assertEquals(null, owner.cacheState.chapters[second.chapterId])
            assertEquals(second, owner.selectedChapter)
            assertEquals(second.chapterId, library.progress(book.identity)?.locator?.document?.contentId)
            assertEquals(
                first.chapterId,
                flow.requestChapter(book, first, offlineOnly = true).document?.identity?.contentId,
            )
            assertEquals(
                SourceErrorCode.NETWORK_OFFLINE,
                flow.requestChapter(book, second, offlineOnly = true).failure?.code,
            )
        }
    }

    @Test
    fun detail_download_reconciles_real_eviction_without_decoding_current_images_again() = runBlocking {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "cache-readbacks", "Readback verification")
        val chapters = (1..2).map { index ->
            SourceChapter("readback-$index", "Chapter $index", "https://www.wenku8.net/novel/2/200/$index.htm")
        }
        val documents = chapters.associateWith { chapter ->
            val body = readerDocument(book.identity.remoteBookId, chapter)
            body.copy(blocks = body.blocks + ReaderBlock.Image("image-${chapter.chapterId}",
                ReaderResourceRef.RemoteHttps("https://www.wenku8.net/media/${chapter.chapterId}.png"), "Illustration"))
        }
        val encoded = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
            try { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } finally { bitmap.recycle() }
            output.toByteArray()
        }
        val mediaOwner = "detail-download-readbacks-${System.nanoTime()}"
        val credentialRevision = "fixture-credential"
        val namespace = "offline-cover-${SourceSearchStore.digest("${book.identity.sourceId}\u0000owner:$mediaOwner").take(24)}"
        val disk = QuotaFileStore(StorageRoots.from(context), StorageRoot.NO_BACKUP, namespace, StorageQuota(1_048_576, 4))
        val fetched = mutableListOf<String>()
        val chapterReads = mutableListOf<String>()
        val requests = chapters.map { chapter ->
            val document = documents.getValue(chapter)
            sourceReaderImageRequest(document.blocks.last() as ReaderBlock.Image, document, chapter, pkg.packageSha256, credentialRevision)
        }
        val repository = CoverRepositoryFactory.create(context, setOf(HttpsOrigin("https://www.wenku8.net")),
            1_048_576, book.identity.sourceId, pkg.packageSha256, credentialRevision, CoverMediaFetcher { url, _ ->
                fetched += url
                if (url == requests.last().transportUrl) withContext(Dispatchers.IO) {
                    val firstEntry = disk.entries().single().relativePath
                    // Remove chapter 1's durable offline illustration before final download reconciliation.
                    check(disk.delete(firstEntry))
                    check(disk.entries().isEmpty())
                }
                CoverMediaPayload(encoded, "image/png")
            }, durableOwner = mediaOwner)
        try {
            controller {
                FakeSession(
                    detail = { SourceBookDetail(it, "Readback verification", emptyList(), "ongoing") },
                    directoryResult = { SourceDirectory(book.identity, chapters) },
                    chapterResult = { chapter, _ ->
                        chapterReads += chapter.chapterId
                        documents.getValue(chapter)
                    },
                )
            }.use { flow ->
                flow.open(pkg)
                flow.configureCoverRepository(SourceCoverCacheState(repository, book.identity.sourceId, pkg.packageSha256, credentialRevision))
                flow.prepareBook(book)
                val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                owner.loadAll()
                val first = chapters.first()
                assertEquals(documents.getValue(first), flow.requestChapter(book, first).document)
                assertEquals(listOf(first.chapterId), chapterReads)
                assertTrue(fetched.isEmpty())
                owner.execute(SourceDetailRouteOwner.Command.CACHE_DETAIL.name)
                owner.handleCacheAction(DetailCacheAction.ToggleAll(chapters.mapTo(linkedSetOf()) { it.chapterId }))
                owner.handleCacheAction(DetailCacheAction.Start)

                // Download only the missing illustration for the chapter already read in this revision.
                assertEquals(chapters.map { it.chapterId }, chapterReads)
                assertEquals(requests.map { it.transportUrl }, fetched)
                assertFalse(owner.cacheState.chapters[chapters.first().chapterId] == DetailChapterCachePhase.CACHED)
                assertEquals(DetailChapterCachePhase.CACHED, owner.cacheState.chapters[chapters.last().chapterId])
                assertNull("Final Detail verification must not warm the Reader bitmap LRU", repository.cached(requests.last()))
                assertNull(repository.readOffline(requests.first()) {})
                assertTrue("An actual offline read can still decode and cache the surviving image",
                    repository.readOffline(requests.last()) {} is org.tsuyomi.core.media.api.CoverUiState.Ready)
                assertNotNull(repository.cached(requests.last()))

                owner.handleCacheAction(DetailCacheAction.Toggle(first.chapterId))
                owner.handleCacheAction(DetailCacheAction.Start)
                assertEquals(chapters.map { it.chapterId }, chapterReads)
                assertEquals(requests.map { it.transportUrl } + requests.first().transportUrl, fetched)
                assertEquals(DetailChapterCachePhase.CACHED, owner.cacheState.chapters[first.chapterId])
            }
        } finally {
            repository.close()
            withContext(Dispatchers.IO) { disk.clear(); disk.directory().delete() }
        }
    }

    @Test
    fun redownload_rejects_wrong_chapter_and_same_key_late_result_after_newer_commit() = runBlocking {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "batch-replace", "已下载章节")
        val row = SourceChapter("a", "甲", "https://www.wenku8.net/novel/2/200/a.htm")
        val original = readerDocument(book.identity.remoteBookId, row)
        val latest = original.copy(title = "正确的新章节")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        controller {
            FakeSession(directoryResult = { SourceDirectory(book.identity, listOf(row)) }, chapterResult = { _, id ->
                when (reads.incrementAndGet()) {
                    1 -> original
                    2 -> readerDocument(id, row.copy(chapterId = "b"))
                    3 -> { entered.complete(Unit); release.await(); original.copy(title = "迟到结果") }
                    else -> latest
                }
            })
        }.use { flow ->
            flow.isOnlineCheck = { true }
            flow.open(pkg)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            owner.loadAll()
            val directory = (owner.directoryState as SourceBookState.Content).value
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, row))
            owner.execute(SourceDetailRouteOwner.Command.CACHE_DETAIL.name)
            owner.handleCacheAction(DetailCacheAction.SetMode(DetailCacheMode.REDOWNLOAD))
            owner.handleCacheAction(DetailCacheAction.Toggle(row.chapterId))
            owner.handleCacheAction(DetailCacheAction.Start)
            assertEquals(DetailChapterCachePhase.FAILED, owner.cacheState.chapters[row.chapterId])
            assertEquals(original, flow.requestChapter(book, row, offlineOnly = true).document)
            val delayed = async { owner.handleCacheAction(DetailCacheAction.Start) }
            try {
                withTimeout(15_000) { entered.await() }
                assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, row, redownload = true, directory = directory))
            } finally { release.complete(Unit) }
            delayed.await()
            assertEquals(DetailChapterCachePhase.FAILED, owner.cacheState.chapters[row.chapterId])
            assertEquals(4, reads.get())
            assertNull(library.progress(book.identity))
        }
        controller { FakeSession() }.use { reopened ->
            reopened.open(pkg)
            reopened.prepareBook(book)
            assertEquals(latest, reopened.requestChapter(book, row, offlineOnly = true).document)
        }
    }

    @Test
    fun failed_media_readback_and_late_download_leave_the_current_body_and_proof_together() = runBlocking(Dispatchers.IO) {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "replace-race", "重新下载")
        val chapter = SourceChapter("one", "第一章", "https://www.wenku8.net/novel/2/200/1.htm")
        val owner = SourceGatewayFactory.durableOwner(context, pkg)
        val proof = NormalizedSourceStore.ChapterAcquisition(pkg.packageSha256, chapter)
        val store = NormalizedSourceStore(context)
        val old = readerDocument(book.identity.remoteBookId, chapter)
        val fresh = old.copy(title = "新正文")
        store.writeDocument(book.identity, old, owner, proof)
        val first = store.captureExplicitWriteEpoch(book.identity, chapter.chapterId, owner)
        assertFalse(store.writeAndVerifyDocument(book.identity, chapter.chapterId, fresh, owner, proof, first,
            verifyMedia = {
                assertEquals(old, NormalizedSourceStore(context).readDocument(book.identity, chapter.chapterId, owner))
                false
            }) { error("Unverified media cannot be published") })
        assertEquals(old, NormalizedSourceStore(context).readAcquiredDocument(book.identity, owner, proof)?.document)
        assertTrue(store.writeAndVerifyDocument(book.identity, chapter.chapterId, fresh, owner, proof) { it() })
        assertFalse(store.writeAndVerifyDocument(book.identity, chapter.chapterId, old, owner, proof, first) { it() })
        assertEquals(fresh, NormalizedSourceStore(context).readAcquiredDocument(book.identity, owner, proof)?.document)
        val target = org.tsuyomi.core.media.api.OfflineMediaTarget()
        val committed = fresh.copy(title = "提交后取消交接")
        val handoff = runCatching {
            target.track {
                store.writeAndVerifyDocument(book.identity, chapter.chapterId, committed, owner, proof) { publish ->
                    publish()
                    throw kotlinx.coroutines.CancellationException("cancel after move")
                }
            }
        }
        assertTrue(handoff.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertTrue(target.accepted)
        assertEquals(committed, NormalizedSourceStore(context).readDocument(book.identity, chapter.chapterId, owner))
    }

    @Test
    fun explicit_download_reacquires_unproven_or_nonmatching_normalized_body() = runBlocking {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "download-provenance", "Body provenance")
        val chapters = listOf("unproven", "old-package", "changed-url", "replaced").map { id ->
            SourceChapter(id, id, "https://www.wenku8.net/novel/2/200/$id.htm")
        }
        val owner = SourceGatewayFactory.durableOwner(context, pkg)
        fun current(chapter: SourceChapter) = readerDocument(book.identity.remoteBookId, chapter)
        fun old(chapter: SourceChapter) = current(chapter).copy(title = "Old ${chapter.chapterId}")
        withContext(Dispatchers.IO) {
            val store = NormalizedSourceStore(context)
            chapters.forEachIndexed { index, chapter ->
                val acquisition = when (index) {
                    0 -> null
                    1 -> NormalizedSourceStore.ChapterAcquisition("0".repeat(64), chapter)
                    2 -> NormalizedSourceStore.ChapterAcquisition(pkg.packageSha256, chapter.copy(url = chapter.url + "?old=1"))
                    else -> NormalizedSourceStore.ChapterAcquisition(pkg.packageSha256, chapter)
                }
                store.writeDocument(book.identity, old(chapter), owner, acquisition)
            }
            // Keep the original same-package evidence, but replace the exact document bytes.
            val replaced = chapters.last()
            store.writeDocument(book.identity, old(replaced).copy(title = "Overwritten"), owner)
        }
        val chapterReads = mutableListOf<SourceChapter>()
        var unavailable = true
        controller {
            FakeSession(chapterResult = { chapter, _ ->
                chapterReads += chapter
                check(!unavailable) { "Fixture chapter is unavailable" }
                current(chapter)
            })
        }.use { flow ->
            flow.open(pkg)
            flow.prepareBook(book)
            val first = chapters.first()
            val chapterIds = chapters.map { it.chapterId }
            assertEquals(chapterIds.toSet(), flow.cachedChapterIds(book.identity, chapterIds))
            assertTrue(chapterReads.isEmpty())
            for (chapter in chapters.dropLast(1)) {
                assertEquals(old(chapter), flow.requestChapter(book, chapter, offlineOnly = true).document)
            }
            assertEquals(ChapterCacheResult.FAILED, flow.cacheChapter(book, first))
            assertEquals(old(first), flow.requestChapter(book, first, offlineOnly = true).document)
            unavailable = false
            for (chapter in chapters) {
                assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, chapter))
                assertEquals(current(chapter), flow.requestChapter(book, chapter, offlineOnly = true).document)
            }
            assertEquals(ChapterCacheResult.CACHED, flow.cacheChapter(book, first))
            assertEquals(listOf(first) + chapters, chapterReads)
        }
    }


    @Test
    fun distinct_directory_resource_loads_without_waiting_for_missing_metadata() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "independent-resources", "Independent resources")
        val chapter = SourceChapter("one", "One", "https://www.wenku8.net/book/independent-resources/one.htm")
        val metadataEntered = CompletableDeferred<Unit>()
        val releaseMetadata = CompletableDeferred<Unit>()
        val directoryEntered = CompletableDeferred<Unit>()
        var metadataRequests = 0
        var directoryRequests = 0
        controller {
            object : SourceFlowSession by FakeSession(
                detail = { metadataRequests++; metadataEntered.complete(Unit); releaseMetadata.await(); SourceBookDetail(book, "Metadata ready", emptyList(), null) },
                directoryResult = { directoryRequests++; directoryEntered.complete(Unit); SourceDirectory(book.identity, listOf(chapter)) },
            ) {
                override suspend fun searchDescriptor() = org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor(
                    sourceId = book.identity.sourceId, queryKinds = listOf(org.tsuyomi.shared.sourcecontract.SourceSearchKind.KEYWORD),
                    filters = emptyList(), authorRequiresId = false, directoryAvailable = true)
                override suspend fun detailRequestUrl(remoteBookId: String) = book.canonicalUrl
                override suspend fun directoryRequestUrl(remoteBookId: String) = "https://www.wenku8.net/book/independent-resources/index.htm"
            }
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val loading = async { owner.loadAll() }
            try {
                withTimeout(10_000) {
                    metadataEntered.await()
                    directoryEntered.await()
                    while (owner.directoryState !is SourceBookState.Content) yield()
                }
                assertTrue("Metadata is still independently pending", owner.state is SourceBookState.Loading)
                assertEquals(listOf(chapter), (owner.directoryState as SourceBookState.Content).value.chapters)
                releaseMetadata.complete(Unit)
                loading.await()
                assertEquals("Metadata ready", (owner.state as SourceBookState.Content).value.description)
                assertEquals(1, metadataRequests)
                assertEquals(1, directoryRequests)
            } finally { releaseMetadata.complete(Unit); loading.cancelAndJoin() }
        }
    }

    @Test
    fun matching_resource_waits_for_metadata_and_absent_directory_capability_never_fetches_it() = runBlocking {
        val packageInfo = installFixture()
        for (directoryAvailable in listOf(true, false)) {
            val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "matching-resource-$directoryAvailable", "Matching resource")
            val chapter = SourceChapter("one", "One", "https://www.wenku8.net/book/matching-resource-$directoryAvailable/one.htm")
            val metadataEntered = CompletableDeferred<Unit>()
            val releaseMetadata = CompletableDeferred<Unit>()
            var directoryRequests = 0
            var inspections = 0
            controller {
                object : SourceFlowSession by FakeSession(
                    detail = { metadataEntered.complete(Unit); releaseMetadata.await(); SourceBookDetail(book, "Metadata", emptyList(), null) },
                    directoryResult = { directoryRequests++; SourceDirectory(book.identity, listOf(chapter)) },
                ) {
                    override suspend fun searchDescriptor() = org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor(
                        sourceId = book.identity.sourceId, queryKinds = listOf(org.tsuyomi.shared.sourcecontract.SourceSearchKind.KEYWORD),
                        filters = emptyList(), authorRequiresId = false, directoryAvailable = directoryAvailable)
                    override suspend fun detailRequestUrl(remoteBookId: String): String { inspections++; return book.canonicalUrl }
                    override suspend fun directoryRequestUrl(remoteBookId: String): String { inspections++; return book.canonicalUrl }
                }
            }.use { flow ->
                flow.open(packageInfo)
                flow.prepareBook(book)
                val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                val loading = async { owner.loadAll() }
                try {
                    withTimeout(10_000) { metadataEntered.await() }
                    assertEquals("Matching resources must remain eligible for sequential admitted response reuse", 0, directoryRequests)
                    releaseMetadata.complete(Unit)
                    loading.await()
                    assertEquals(if (directoryAvailable) 1 else 0, directoryRequests)
                    assertEquals(if (directoryAvailable) 2 else 0, inspections)
                    if (directoryAvailable) assertEquals(listOf(chapter), (owner.directoryState as SourceBookState.Content).value.chapters)
                } finally { releaseMetadata.complete(Unit); loading.cancelAndJoin() }
            }
        }
    }

    @Test
    fun cached_directory_accepts_first_selection_before_read_later_and_edits_use_displayed_book_and_intent() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val writes = AtomicInteger()
        controller { FakeSession(
            addRemote = { _, _ -> writes.incrementAndGet(); error("Unexpected website add") },
            moveRemote = { _, _, _ -> writes.incrementAndGet(); error("Unexpected website move") },
            removeRemote = { _, _ -> writes.incrementAndGet(); error("Unexpected website removal") },
        ) }.use { flow ->
            flow.open(pkg)
            val authority = SourceGatewayFactory.durableOwner(context, pkg)
            for (initial in listOf(true, false)) {
                val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "later-$initial", "Read Later")
                val chapter = SourceChapter("one", "One", book.canonicalUrl)
                if (initial) library.setReadLater(LibraryBook(book.identity, book.title, Instant.EPOCH, Instant.EPOCH), true)
                withContext(Dispatchers.IO) {
                    NormalizedSourceStore(context).apply {
                        writeDetail(SourceBookDetail(book, null, emptyList(), null), authority)
                        writeDirectory(SourceDirectory(book.identity, listOf(chapter)), authority)
                    }
                }
                val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                // Cold restoration publishes both cached parts before it starts hydrating the entry.
                val opening = async {
                    flow.prepareDetail(book.identity, onDirectory = { directory ->
                        assertEquals(book.identity, (flow.detailState as SourceBookState.Content).value.summary.identity)
                        assertNull(owner.localState.readLater)
                        flow.beginReaderSelection(directory.chapters.single())
                    })
                }
                opening.join()
                assertEquals(chapter, flow.selectedChapter)
                owner.setReadLater(book.identity, !initial)
                assertEquals(initial, library.libraryEntry(book.identity)?.readLater == true)
                assertTrue(flow.prepareDetail(book.identity))
                assertEquals(initial, owner.localState.readLater)
                // Another local edit reaches storage after rendering but before this tap commits.
                val desired = !requireNotNull(owner.localState.readLater)
                library.setReadLater(LibraryBook(book.identity, book.title, Instant.EPOCH, Instant.EPOCH), desired)
                owner.setReadLater(book.identity, desired)
                assertEquals(desired, owner.localState.readLater)
                assertEquals(desired, library.libraryEntry(book.identity)?.readLater)
                assertFalse(owner.localState.inLibrary)
                val next = summary(SOURCE_FLOW_TEST_SOURCE_ID, "other-$initial", "Other")
                flow.prepareBook(next)
                owner.setReadLater(book.identity, true)
                assertNull(library.libraryEntry(next.identity))
                assertEquals(desired, library.libraryEntry(book.identity)?.readLater)
                owner.dispose()
            }
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun home_navigation_and_cached_detail_do_not_wait_for_the_snapshot_or_replace_a_later_selection() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val first = summary(SOURCE_FLOW_TEST_SOURCE_ID, "first-selection", "First")
        val second = summary(SOURCE_FLOW_TEST_SOURCE_ID, "next-selection", "Next")
        val cached = SourceBookDetail(first, "Admitted first book", emptyList(), null)
        val directory = SourceDirectory(first.identity, listOf(SourceChapter("one", "One", first.canonicalUrl)))
        val authority = SourceGatewayFactory.durableOwner(context, pkg)
        withContext(Dispatchers.IO) {
            NormalizedSourceStore(context).apply {
                writeDetail(cached, authority)
                writeDirectory(directory, authority)
            }
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delegate = (context.applicationContext as TsuyomiApplication).preferencesDataStore
        val snapshots = SourceFlowSnapshotStore(object : DataStore<Preferences> by delegate {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                if (entered.complete(Unit)) release.await()
                return delegate.updateData(transform)
            }
        })
        val models = ViewModelStore()
        val nav = NavHostController(context).apply {
            setViewModelStore(models)
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = Routes.SourceHome) {
                composable(Routes.SourceHome) {}; composable(Routes.Detail) {}
            }
        }
        val covers = SourceCoverCache(context)
        SourceFlowController(context, library, snapshots, fixtureInstaller::remoteCapabilitySetFingerprint,
            openSession = { FakeSession(detail = { error("unexpected fetch") }) }).use { flow ->
            val routes = SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {})
            val origin = requireNotNull(nav.currentBackStackEntry)
            try {
                assertTrue(withTimeout(10_000) { routes.openHomeBook(pkg, first, origin) })
                assertEquals(Routes.Detail, nav.currentDestination?.route)
                assertFalse(entered.isCompleted)
                val entry = requireNotNull(nav.currentBackStackEntry)
                val destination = SourceDetailRouteOwner(flow, entry.savedStateHandle) {}
                val loading = async { destination.loadOnEntry(pkg, entry) }
                try {
                    withTimeout(10_000) { entered.await() }
                    assertEquals(cached, (destination.state as SourceBookState.Content).value)
                    assertEquals(directory, (destination.directoryState as SourceBookState.Content).value)
                    assertTrue(nav.navigateUp())
                    flow.prepareBook(second)
                    release.complete(Unit)
                    loading.join()
                    assertEquals(second, flow.selectedBook)
                    assertEquals(second, snapshots.read(SOURCE_FLOW_TEST_SOURCE_ID)?.book)
                    assertTrue(flow.directoryState is SourceBookState.Loading)
                } finally { release.complete(Unit); loading.cancelAndJoin(); destination.dispose() }
            } finally { release.complete(Unit); covers.clear(); models.clear() }
        }
    }

    @Test
    fun metadata_only_cache_mounts_before_missing_directory_without_metadata_request() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "metadata-only", "Cached metadata")
        val cached = SourceBookDetail(book, "Already admitted", emptyList(), "ongoing")
        val chapter = SourceChapter("one", "One", "https://www.wenku8.net/book/metadata-only/one.htm")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var metadataRequests = 0
        var directoryRequests = 0
        controller { FakeSession(
            detail = { metadataRequests++; error("Valid metadata must not be fetched on entry") },
            directoryResult = {
                directoryRequests++
                entered.complete(Unit)
                release.await()
                SourceDirectory(book.identity, listOf(chapter))
            },
        ) }.use { flow ->
            flow.open(packageInfo)
            flow.beginDetailSelection(book)
            withContext(Dispatchers.IO) { NormalizedSourceStore(context).writeDetail(cached, SourceGatewayFactory.durableOwner(context, packageInfo)) }
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val loading = async { owner.loadOnEntry(packageInfo, Any()) }
            try {
                withTimeout(10_000) { entered.await() }
                assertEquals(cached, (owner.state as SourceBookState.Content).value)
                assertTrue(owner.directoryState is SourceBookState.Loading)
                assertEquals(0, metadataRequests)
                release.complete(Unit)
                loading.await()
                assertEquals(listOf(chapter), (owner.directoryState as SourceBookState.Content).value.chapters)
                owner.loadAll(offlineOnly = true)
                assertEquals(0, metadataRequests)
                assertEquals("Offline entry cannot start directory freshness", 1, directoryRequests)
            } finally { release.complete(Unit); loading.cancelAndJoin() }
        }
    }

    @Test
    fun directory_only_cache_is_visible_while_missing_metadata_is_fetched() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "directory-only", "Directory only")
        val chapter = SourceChapter("one", "One", "https://www.wenku8.net/book/directory-only/one.htm")
        val cached = SourceDirectory(book.identity, listOf(chapter))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var metadataRequests = 0
        var directoryRequests = 0
        controller { FakeSession(
            detail = { metadataRequests++; entered.complete(Unit); release.await(); SourceBookDetail(book, "Fresh metadata", emptyList(), null) },
            directoryResult = { directoryRequests++; cached },
        ) }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            withContext(Dispatchers.IO) { NormalizedSourceStore(context).writeDirectory(cached, SourceGatewayFactory.durableOwner(context, packageInfo)) }
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val loading = async { owner.loadAll() }
            try {
                withTimeout(10_000) { entered.await() }
                assertTrue(owner.state is SourceBookState.Loading)
                assertEquals(cached, (owner.directoryState as SourceBookState.Content).value)
                release.complete(Unit)
                loading.await()
                assertEquals("Fresh metadata", (owner.state as SourceBookState.Content).value.description)
                assertEquals(1, metadataRequests)
                assertEquals(0, directoryRequests)
            } finally { release.complete(Unit); loading.cancelAndJoin() }
        }
    }

    @Test
    fun directory_freshness_retains_mounted_selection_and_semantic_progress() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "directory-freshness", "Freshness")
        val selected = SourceChapter("selected", "Selected", "https://www.wenku8.net/book/directory-freshness/selected.htm")
        val added = SourceChapter("added", "Added", "https://www.wenku8.net/book/directory-freshness/added.htm")
        val cached = SourceDirectory(book.identity, listOf(selected))
        val refreshed = SourceDirectory(book.identity, listOf(selected, added))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var metadataRequests = 0
        var directoryRequests = 0
        controller { FakeSession(
            detail = { metadataRequests++; error("Entry must retain admitted metadata") },
            directoryResult = { directoryRequests++; entered.complete(Unit); release.await(); refreshed },
        ) }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            withContext(Dispatchers.IO) { NormalizedSourceStore(context).apply {
                val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
                writeDetail(SourceBookDetail(book, "Retained metadata", emptyList(), null), authority)
                writeDirectory(cached, authority, fetchedAtEpochMillis = 0L)
            } }
            flow.prepareDetail(book.identity)
            flow.prepareChapter(selected)
            val locator = ReaderLocator(DocumentIdentity(book.identity, selected.chapterId), blockId = "p-selected",
                characterOffset = 7, chapterProgress = 0.4, capturedAt = SOURCE_FLOW_TEST_TIME)
            flow.saveProgress(locator, LocatorPrecision.EXACT)
            val persisted = library.progress(book.identity)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val entryToken = Any()
            val loading = async { owner.loadOnEntry(packageInfo, entryToken) }
            try {
                withTimeout(10_000) { entered.await() }
                assertEquals(cached, (owner.directoryState as SourceBookState.Content).value)
                assertEquals(selected, owner.selectedChapter)
                assertEquals(persisted, library.progress(book.identity))
                release.complete(Unit)
                loading.await()
                assertEquals(refreshed, (owner.directoryState as SourceBookState.Content).value)
                assertEquals(selected, owner.selectedChapter)
                assertEquals(persisted, library.progress(book.identity))
                assertEquals("selected", owner.localState.progressChapterId)
                assertEquals(0, metadataRequests)
                owner.loadOnEntry(packageInfo, entryToken)
                assertEquals("The same entry must not refresh again on effect re-keying", 1, directoryRequests)
                owner.loadOnEntry(packageInfo, Any(), offlineOnly = true)
                assertEquals("Offline entry must never issue a directory request", 1, directoryRequests)
                owner.loadOnEntry(packageInfo, Any())
                assertEquals("Fresh directory within 15m window must not refetch on new online entry", 1, directoryRequests)
                withContext(Dispatchers.IO) {
                    NormalizedSourceStore(context).writeDirectory(refreshed, SourceGatewayFactory.durableOwner(context, packageInfo), fetchedAtEpochMillis = 0L)
                }
                flow.prepareDetail(book.identity)
                owner.loadOnEntry(packageInfo, Any())
                assertEquals("A new online entry refreshes once directory expires past 15m", 2, directoryRequests)
                assertEquals(0, metadataRequests)
            } finally { release.complete(Unit); loading.cancelAndJoin() }
        }
    }

    @Test
    fun cached_directory_refresh_failure_retains_typed_error_and_targeted_retry() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "directory-recovery", "Directory recovery")
        val selected = SourceChapter("selected", "Selected", "https://www.wenku8.net/book/directory-recovery/selected.htm")
        val added = SourceChapter("added", "Added", "https://www.wenku8.net/book/directory-recovery/added.htm")
        val cached = SourceDirectory(book.identity, listOf(selected))
        val refreshed = SourceDirectory(book.identity, listOf(selected, added))
        var metadataRequests = 0
        var directoryRequests = 0
        controller { FakeSession(
            detail = { metadataRequests++; error("Directory retry must not refetch metadata") },
            directoryResult = {
                if (++directoryRequests == 1) throw SourceException(SourceErrorCode.NETWORK_OFFLINE,
                    SourceDiagnostic("directory-refresh", "directory", "offline"))
                refreshed
            },
        ) }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            withContext(Dispatchers.IO) { NormalizedSourceStore(context).apply {
                val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
                writeDetail(SourceBookDetail(book, "Retained metadata", emptyList(), null), authority)
                writeDirectory(cached, authority, fetchedAtEpochMillis = 0L)
            } }
            flow.prepareDetail(book.identity)
            flow.prepareChapter(selected)
            val locator = ReaderLocator(DocumentIdentity(book.identity, selected.chapterId), blockId = "p-selected",
                characterOffset = 7, chapterProgress = 0.4, capturedAt = SOURCE_FLOW_TEST_TIME)
            flow.saveProgress(locator, LocatorPrecision.EXACT)
            val progress = library.progress(book.identity)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            owner.loadOnEntry(packageInfo, Any())
            assertEquals(cached, (owner.directoryState as SourceBookState.Content).value)
            assertEquals(SourceErrorCode.NETWORK_OFFLINE, owner.directoryRefreshFailure?.code)
            assertEquals("directory-refresh", owner.directoryRefreshFailure?.diagnostic?.correlationId)
            assertEquals(selected, owner.selectedChapter)
            assertEquals(progress, library.progress(book.identity))
            owner.loadDirectory()
            assertEquals(refreshed, (owner.directoryState as SourceBookState.Content).value)
            assertNull(owner.directoryRefreshFailure)
            assertEquals(2, directoryRequests)
            assertEquals(0, metadataRequests)
            assertEquals(selected, owner.selectedChapter)
            assertEquals(progress, library.progress(book.identity))
        }
    }

    @Test
    fun directory_retry_during_pending_metadata_does_not_retire_metadata_or_restore_old_failure() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "pending-metadata-recovery", "Pending metadata recovery")
        val first = SourceChapter("first", "First", "https://www.wenku8.net/book/pending-metadata-recovery/first.htm")
        val added = SourceChapter("added", "Added", "https://www.wenku8.net/book/pending-metadata-recovery/added.htm")
        val cached = SourceDirectory(book.identity, listOf(first))
        val refreshed = SourceDirectory(book.identity, listOf(first, added))
        val metadataEntered = CompletableDeferred<Unit>()
        val releaseMetadata = CompletableDeferred<Unit>()
        var metadataRequests = 0
        var directoryRequests = 0
        controller {
            object : SourceFlowSession by FakeSession(
                detail = {
                    metadataRequests++
                    metadataEntered.complete(Unit)
                    releaseMetadata.await()
                    SourceBookDetail(book, "Resolved metadata", emptyList(), null)
                },
                directoryResult = {
                    if (++directoryRequests == 1) throw SourceException(SourceErrorCode.NETWORK_OFFLINE,
                        SourceDiagnostic("directory-refresh", "directory", "offline"))
                    refreshed
                },
            ) {
                override suspend fun searchDescriptor() = org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor(
                    sourceId = book.identity.sourceId, queryKinds = listOf(org.tsuyomi.shared.sourcecontract.SourceSearchKind.KEYWORD),
                    filters = emptyList(), authorRequiresId = false, directoryAvailable = true)
                override suspend fun detailRequestUrl(remoteBookId: String) = book.canonicalUrl
                override suspend fun directoryRequestUrl(remoteBookId: String) = "https://www.wenku8.net/book/pending-metadata-recovery/index.htm"
            }
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            withContext(Dispatchers.IO) { NormalizedSourceStore(context).writeDirectory(cached, SourceGatewayFactory.durableOwner(context, packageInfo), fetchedAtEpochMillis = 0L) }
            flow.prepareDetail(book.identity)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val entryToken = Any()
            val loading = async { owner.loadOnEntry(packageInfo, entryToken) }
            try {
                withTimeout(10_000) {
                    metadataEntered.await()
                    while (owner.directoryRefreshFailure == null) yield()
                }
                assertTrue(owner.state is SourceBookState.Loading)
                assertEquals(cached, (owner.directoryState as SourceBookState.Content).value)
                assertEquals(SourceErrorCode.NETWORK_OFFLINE, owner.directoryRefreshFailure?.code)
                withTimeout(10_000) { owner.loadDirectory() }
                assertEquals("Directory retry must run before metadata is released", 2, directoryRequests)
                assertTrue("Targeted directory recovery must not replace pending metadata", owner.state is SourceBookState.Loading)
                assertEquals(refreshed, (owner.directoryState as SourceBookState.Content).value)
                assertNull(owner.directoryRefreshFailure)
                releaseMetadata.complete(Unit)
                loading.await()
                assertEquals("Resolved metadata", (owner.state as SourceBookState.Content).value.description)
                assertEquals(refreshed, (owner.directoryState as SourceBookState.Content).value)
                assertNull("The older directory failure must not be republished", owner.directoryRefreshFailure)
                owner.loadOnEntry(packageInfo, entryToken)
                assertEquals(1, metadataRequests)
                assertEquals(2, directoryRequests)
            } finally { releaseMetadata.complete(Unit); loading.cancelAndJoin() }
        }
    }

    @Test
    fun refresh_detail_fetches_metadata_and_retains_last_good_content_after_failure() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "refresh-detail", "刷新详情")
        val chapter = SourceChapter("refresh-1", "第一章", "https://www.wenku8.net/novel/2/200/refresh-1.htm")
        var detailRequests = 0
        var directoryRequests = 0
        var failRequests = false
        controller {
            FakeSession(
                detail = { summary ->
                    detailRequests++
                    if (failRequests) throw SourceException(
                        SourceErrorCode.VERIFICATION_REQUIRED,
                        SourceDiagnostic("refresh-detail", "detail", safeCode = "verification-required"),
                    )
                    SourceBookDetail(summary, "缓存简介", emptyList(), "连载")
                },
                directoryResult = {
                    directoryRequests++
                    if (failRequests) throw SourceException(
                        SourceErrorCode.VERIFICATION_REQUIRED,
                        SourceDiagnostic("refresh-directory", "directory", safeCode = "verification-required"),
                    )
                    SourceDirectory(book.identity, listOf(chapter))
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}

            owner.execute(SourceDetailRouteOwner.Command.CACHE_DETAIL.name)

            assertFalse(owner.cacheState.selecting)
            assertEquals(0, detailRequests)
            assertEquals(0, directoryRequests)
            owner.handleCacheAction(DetailCacheAction.Close)
            owner.execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name)

            assertEquals(1, detailRequests)
            assertEquals(1, directoryRequests)
            assertEquals("缓存简介", (owner.state as SourceBookState.Content).value.description)
            assertEquals(chapter, (owner.directoryState as SourceBookState.Content).value.chapters.single())

            failRequests = true
            owner.execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name)

            assertEquals(2, detailRequests)
            assertEquals(2, directoryRequests)
            assertEquals("缓存简介", (owner.state as SourceBookState.Content).value.description)
            assertEquals(chapter, (owner.directoryState as SourceBookState.Content).value.chapters.single())
            assertEquals(DetailMutationPhase.ERROR, owner.mutation?.phase)
            assertEquals("verification-required", owner.mutation?.safeCode)
        }
    }

    @Test
    fun failed_or_cancelled_chapter_cache_never_claims_a_durable_download() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "cache-interrupt", "中断缓存")
        val first = SourceChapter("interrupt-1", "第一章", "https://www.wenku8.net/novel/2/200/interrupt-1.htm")
        val second = SourceChapter("interrupt-2", "第二章", "https://www.wenku8.net/novel/2/200/interrupt-2.htm")
        val third = SourceChapter("interrupt-3", "第三章", "https://www.wenku8.net/novel/2/200/interrupt-3.htm")
        val secondEntered = CompletableDeferred<Unit>()
        var failRetriedRequests = false
        controller {
            FakeSession(
                detail = { summary -> SourceBookDetail(summary, "缓存简介", emptyList(), "连载") },
                directoryResult = { SourceDirectory(book.identity, listOf(first, second, third)) },
                chapterResult = { chapter, remoteBookId ->
                    when (chapter.chapterId) {
                        first.chapterId -> readerDocument(remoteBookId, chapter)
                        second.chapterId -> if (failRetriedRequests) {
                            throw SourceException(
                                SourceErrorCode.NETWORK_TIMEOUT,
                                SourceDiagnostic("cache-retry", "chapter", safeCode = "network-timeout"),
                            )
                        } else {
                            secondEntered.complete(Unit)
                            CompletableDeferred<Unit>().await()
                            error("Cancelled chapter request resumed")
                        }
                        else -> {
                            check(failRetriedRequests) { "Queued chapter must not start after cancellation" }
                            throw SourceException(
                                SourceErrorCode.NETWORK_TIMEOUT,
                                SourceDiagnostic("cache-retry", "chapter", safeCode = "network-timeout"),
                            )
                        }
                    }
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            owner.loadAll()
            owner.execute(SourceDetailRouteOwner.Command.CACHE_DETAIL.name)
            owner.handleCacheAction(DetailCacheAction.ToggleAll(setOf(first.chapterId, second.chapterId, third.chapterId)))

            val caching = async { owner.handleCacheAction(DetailCacheAction.Start) }
            secondEntered.await()
            owner.handleCacheAction(DetailCacheAction.Cancel)
            try {
                caching.await()
                error("Expected cache cancellation")
            } catch (_: CancellationException) {
                // Cancellation stops the active request and leaves no false cached status.
            }

            assertEquals(DetailChapterCachePhase.CACHED, owner.cacheState.chapters[first.chapterId])
            assertEquals(DetailChapterCachePhase.CANCELLED, owner.cacheState.chapters[second.chapterId])
            assertEquals(DetailChapterCachePhase.CANCELLED, owner.cacheState.chapters[third.chapterId])
            assertEquals(first.chapterId, flow.requestChapter(book, first, offlineOnly = true).document?.identity?.contentId)
            assertEquals(SourceErrorCode.NETWORK_OFFLINE, flow.requestChapter(book, second, offlineOnly = true).failure?.code)
            assertEquals(SourceErrorCode.NETWORK_OFFLINE, flow.requestChapter(book, third, offlineOnly = true).failure?.code)

            failRetriedRequests = true
            owner.handleCacheAction(DetailCacheAction.Start)

            assertEquals(DetailChapterCachePhase.FAILED, owner.cacheState.chapters[second.chapterId])
            assertEquals(DetailChapterCachePhase.FAILED, owner.cacheState.chapters[third.chapterId])
        }
    }

    @Test
    fun canonical_detail_repairs_coverless_existing_library_metadata() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "201", "缺少封面的书架条目")
        val detailCover = "https://www.wenku8.net/image/2/201/201s.jpg"
        val chapters = listOf(SourceChapter("1", "第一章", "https://www.wenku8.net/novel/2/201/1.htm"))
        library.addToLibrary(
            LibraryBook(
                identity = book.identity,
                title = book.title,
                author = book.author,
                coverUrl = null,
                canonicalUrl = book.canonicalUrl,
                addedAt = Instant.EPOCH,
                metadataUpdatedAt = Instant.EPOCH,
            ),
        )
        var libraryChanges = 0

        controller {
            FakeSession(
                detail = { summary ->
                    SourceBookDetail(summary.copy(coverUrl = detailCover), "简介", emptyList(), "连载")
                },
                directoryResult = { SourceDirectory(book.identity, chapters) },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) { libraryChanges++ }

            owner.loadAll()

            assertEquals(detailCover, library.libraryEntry(book.identity)?.book?.coverUrl)
            assertEquals(detailCover, owner.selectedBook?.coverUrl)
            assertEquals(1, libraryChanges)
        }
    }
    @Test
    fun canonical_detail_repairs_coverless_remote_mirror_and_refresh_preserves_cover() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "202", "网站收藏缺少封面")
        val detailCover = "https://www.wenku8.net/image/2/202/202s.jpg"
        val chapters = listOf(SourceChapter("1", "第一章", "https://www.wenku8.net/novel/2/202/1.htm"))
        putCredential(sourceId)

        controller {
            FakeSession(
                listRemote = { RemoteLibraryPage(listOf(book), null, true) },
                detail = { summary ->
                    SourceBookDetail(summary.copy(coverUrl = detailCover), "简介", emptyList(), "连载")
                },
                directoryResult = { SourceDirectory(book.identity, chapters) },
            )
        }.use { flow ->
            flow.open(packageInfo)
            val remote = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, SavedStateHandle())
            remote.refresh()
            assertEquals(null, remote.books.single().coverUrl)

            flow.prepareBook(remote.books.single())
            SourceDetailRouteOwner(flow, SavedStateHandle()) {}.loadAll()

            val restored = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, SavedStateHandle())
            restored.restore(sourceId)
            assertEquals(detailCover, restored.books.single().coverUrl)

            restored.refresh()
            assertEquals(detailCover, restored.books.single().coverUrl)
            assertEquals(detailCover, library.remoteMirrorSnapshot(sourceId,
                SourceGatewayFactory.durableOwner(context, packageInfo))?.books?.single()?.book?.coverUrl)
        }
    }



    @Test
    fun verified_detail_never_inherits_a_previous_books_directory() = runBlocking {
        val packageInfo = installFixture()
        val firstBook = summary(SOURCE_FLOW_TEST_SOURCE_ID, "210", "旧目录")
        val secondBook = summary(SOURCE_FLOW_TEST_SOURCE_ID, "211", "新目录")
        val firstChapter = SourceChapter("21001", "旧章", "https://www.wenku8.net/novel/2/210/21001.htm")
        val secondChapter = SourceChapter("21101", "新章", "https://www.wenku8.net/novel/2/211/21101.htm")
        controller {
            FakeSession(
                directoryResult = { remoteBookId ->
                    if (remoteBookId == firstBook.identity.remoteBookId) {
                        SourceDirectory(firstBook.identity, listOf(firstChapter))
                    } else {
                        SourceDirectory(secondBook.identity, listOf(secondChapter))
                    }
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(firstBook)
            flow.requestDirectory(firstBook)
            flow.prepareBook(secondBook)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}

            owner.acceptVerifiedDirectoryResult()

            assertTrue(owner.directoryState is SourceBookState.Loading)
            owner.loadDirectory()
            val directory = (owner.directoryState as SourceBookState.Content).value
            assertEquals(secondBook.identity, directory.bookIdentity)
            assertEquals(listOf(secondChapter), directory.chapters)
        }
    }

    @Test
    fun late_verified_detail_cannot_replace_a_new_book_selection() = runBlocking {
        val packageInfo = installFixture()
        val oldBook = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verified-detail-old", "验证前详情")
        val newBook = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verified-detail-new", "当前详情")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val session = object : SourceFlowSession by FakeSession() {
            override suspend fun detailVerifiedPage(remoteBookId: String, snapshot: CapturedVerifiedPage,
                admission: (suspend () -> Unit)?): SourceBookDetail {
                entered.complete(Unit)
                release.await()
                return SourceBookDetail(oldBook, "旧简介", emptyList(), "连载")
            }
        }
        controller { session }.use { flow ->
            try {
                flow.open(packageInfo)
                flow.prepareBook(oldBook)
                val request = async {
                    flow.detailVerifiedPage(CapturedVerifiedPage(oldBook.canonicalUrl, oldBook.canonicalUrl, "<html></html>"))
                }
                withTimeout(5_000) { entered.await() }
                flow.prepareBook(newBook)
                release.complete(Unit)

                assertFalse(request.await())
                assertEquals(newBook.identity, flow.selectedBook?.identity)
                assertTrue(flow.detailState is SourceBookState.Loading)
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun late_verified_directory_cannot_replace_a_new_selection_of_the_same_book() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verified-directory", "原作品")
        val other = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verified-directory-other", "其他作品")
        val chapter = SourceChapter("verified-directory-1", "原请求章节", "https://www.wenku8.net/novel/verified-directory/1.htm")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val session = object : SourceFlowSession by FakeSession() {
            override suspend fun directoryVerifiedPage(remoteBookId: String, snapshot: CapturedVerifiedPage,
                admission: (suspend () -> Unit)?): SourceDirectory {
                entered.complete(Unit)
                release.await()
                return SourceDirectory(book.identity, listOf(chapter))
            }
        }
        controller { session }.use { flow ->
            try {
                flow.open(packageInfo)
                flow.prepareBook(book)
                val request = async {
                    flow.directoryVerifiedPage(CapturedVerifiedPage(book.canonicalUrl, book.canonicalUrl, "<html></html>"))
                }
                withTimeout(5_000) { entered.await() }
                flow.prepareBook(other)
                flow.prepareBook(book)
                release.complete(Unit)

                assertFalse(request.await())
                assertEquals(book.identity, flow.selectedBook?.identity)
                assertTrue(flow.directoryState is SourceBookState.Loading)
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun stale_detail_request_cannot_replace_the_current_route_book() = runBlocking {
        val packageInfo = installFixture()
        val firstBook = summary(SOURCE_FLOW_TEST_SOURCE_ID, "201", "旧详情")
        val secondBook = summary(SOURCE_FLOW_TEST_SOURCE_ID, "202", "新详情")
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        controller {
            FakeSession(
                detail = { summary ->
                    if (summary.identity == firstBook.identity) {
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                    }
                    val title = if (summary.identity == firstBook.identity) firstBook.title else secondBook.title
                    SourceBookDetail(summary.copy(title = title), null, emptyList(), null)
                },
                directoryResult = { remoteBookId ->
                    val book = if (remoteBookId == firstBook.identity.remoteBookId) firstBook else secondBook
                    SourceDirectory(
                        book.identity,
                        listOf(
                            SourceChapter(
                                "1",
                                "第一章",
                                "https://www.wenku8.net/novel/2/${book.identity.remoteBookId}/1.htm",
                            ),
                        ),
                    )
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(firstBook)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val stale = async { owner.loadAll() }
            firstEntered.await()

            flow.prepareBook(secondBook)
            owner.loadAll()
            releaseFirst.complete(Unit)
            withTimeout(5_000) { stale.join() }
            assertTrue("A retired read must cancel before publishing Detail", stale.isCancelled)

            assertEquals("新详情", (owner.state as SourceBookState.Content).value.summary.title)
            assertEquals(secondBook.identity, owner.selectedBook?.identity)
        }
    }

    @Test
    fun cancelled_postwrite_selection_refresh_preserves_unresolved_outcome_without_replay() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "postwrite-refresh-cancel", "移除后刷新取消")
        putCredential(sourceId)

        val writes = AtomicInteger()
        val remoteReads = AtomicInteger()
        controller {
            FakeSession(
                removeRemote = { remoteBookId, token ->
                    writes.incrementAndGet()
                    directActionTokens.accept(sourceId, remoteBookId, token)
                    RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
                },
                listRemote = { remoteReads.incrementAndGet(); error("Unexpected post-write favorites read") },
                targetsResult = { remoteReads.incrementAndGet(); error("Unexpected post-write favorites target read") },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            owner.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name)
            assertTrue(owner.localState.inLibrary)
            val refreshCancelled = AtomicBoolean()
            val unresolvedBeforeRefresh = AtomicBoolean()
            val removal = async(start = CoroutineStart.LAZY) { owner.removeSelectedBookFromWebsite() }
            queryObserver = { sql ->
                // The legacy REMOVE does not read the local entry; Detail's selection reload does.
                if (sql.trimStart().startsWith("SELECT b.*", ignoreCase = true) &&
                    sql.contains("FROM books b LEFT JOIN library_entries le", ignoreCase = true) &&
                    refreshCancelled.compareAndSet(false, true)
                ) {
                    val mutation = owner.mutation
                    unresolvedBeforeRefresh.set(mutation?.operation == DetailMutationOperation.REMOVE_FROM_REMOTE &&
                        mutation.phase == DetailMutationPhase.ERROR && mutation.safeCode == "remote-result-unresolved")
                    removal.cancel()
                }
            }
            try {
                removal.start()
                withTimeout(5_000) { removal.join() }
                queryObserver = null
                assertTrue("Cancellation must occur in the post-write selection refresh", refreshCancelled.get())
                assertTrue("Unresolved feedback must be visible before the cancellable local refresh", unresolvedBeforeRefresh.get())
                assertTrue(removal.isCancelled)
                assertEquals(DetailMutationOperation.REMOVE_FROM_REMOTE, owner.mutation?.operation)
                assertEquals(DetailMutationPhase.ERROR, owner.mutation?.phase)
                assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
                assertTrue(library.libraryEntry(book.identity)?.localMembership == true)
                owner.setReadLater(book.identity, true)
                assertEquals("A settled cancelled refresh must not leave the Detail action guard working", true, owner.localState.readLater)
                assertEquals("The explicitly requested REMOVE must not be replayed", 1, writes.get())
                assertEquals("Selection reload must not fetch remote favorites", 0, remoteReads.get())
            } finally {
                queryObserver = null
                removal.cancel()
                removal.join()
            }
        }
    }

    @Test
    fun retired_remote_cancellation_cannot_clear_replacement_same_operation() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val firstBook = summary(sourceId, "retired-remove", "旧移除")
        val replacementBook = summary(sourceId, "replacement-remove", "当前移除")
        putCredential(sourceId)
        val durableOwner = SourceGatewayFactory.durableOwner(context, packageInfo)

        val oldEntered = CompletableDeferred<Unit>()
        val oldUnwinding = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val replacementEntered = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val acceptedWrites = AtomicInteger()
        controller {
            FakeSession(removeRemote = { remoteBookId, token ->
                calls.incrementAndGet()
                if (remoteBookId == firstBook.identity.remoteBookId) {
                    oldEntered.complete(Unit)
                    try {
                        CompletableDeferred<RemoteLibraryRemoveResult>().await()
                    } finally {
                        withContext(NonCancellable) {
                            oldUnwinding.complete(Unit)
                            releaseOld.await()
                        }
                    }
                } else {
                    assertEquals(replacementBook.identity.remoteBookId, remoteBookId)
                    replacementEntered.complete(Unit)
                    releaseReplacement.await()
                    directActionTokens.accept(sourceId, remoteBookId, token)
                    acceptedWrites.incrementAndGet()
                    RemoteLibraryRemoveResult(replacementBook.identity, RemoteLibraryRemoveOutcome.APPLIED)
                }
            })
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(firstBook)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val retired = async(start = CoroutineStart.LAZY) { owner.removeSelectedBookFromWebsite() }
            var replacement: Deferred<Unit>? = null
            try {
                retired.start()
                withTimeout(5_000) { oldEntered.await() }
                flow.prepareBook(replacementBook)
                assertNull(owner.mutation)
                retired.cancel()
                withTimeout(5_000) { oldUnwinding.await() }
                val replacementOwner = flow.controlledBrowserOwner(packageInfo)
                val activeReplacement = async(start = CoroutineStart.UNDISPATCHED) { owner.removeSelectedBookFromWebsite() }
                replacement = activeReplacement
                assertEquals(DetailMutationOperation.REMOVE_FROM_REMOTE, owner.mutation?.operation)
                assertEquals(DetailMutationPhase.WORKING, owner.mutation?.phase)
                releaseOld.complete(Unit)
                withTimeout(5_000) { retired.join(); replacementEntered.await() }
                assertTrue("Retired settlement must leave the replacement source owner current", replacementOwner())
                assertEquals(replacementBook.identity, owner.selectedBook?.identity)
                assertEquals("Retired cleanup must not clear the replacement's working status", DetailMutationPhase.WORKING, owner.mutation?.phase)
                releaseReplacement.complete(Unit)
                withTimeout(5_000) { activeReplacement.await() }
                assertEquals(DetailMutationOperation.REMOVE_FROM_REMOTE, owner.mutation?.operation)
                assertEquals(DetailMutationPhase.ERROR, owner.mutation?.phase)
                assertEquals(2, calls.get())
                assertEquals(1, acceptedWrites.get())
                assertEquals(RemoteReconciliationState.CANCELLED,
                    library.bookReconciliation(sourceId, firstBook.identity.remoteBookId, durableOwner)?.state)
                assertEquals(RemoteReconciliationState.UNRESOLVED,
                    library.bookReconciliation(sourceId, replacementBook.identity.remoteBookId, durableOwner)?.state)
            } finally {
                releaseOld.complete(Unit)
                releaseReplacement.complete(Unit)
                retired.cancel()
                replacement?.cancel()
                retired.join()
                replacement?.join()
            }
        }
    }

    @Test
    fun replacement_load_retires_only_its_own_working_mutation() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "working-cleanup", "加载清理")
        val firstDetailEntered = CompletableDeferred<Unit>()
        val releaseFirstDetail = CompletableDeferred<Unit>()
        var detailRequests = 0
        controller {
            FakeSession(
                detail = { summary ->
                    detailRequests++
                    if (detailRequests == 1) {
                        firstDetailEntered.complete(Unit)
                        withContext(NonCancellable) { releaseFirstDetail.await() }
                    }
                    SourceBookDetail(summary, "简介", emptyList(), "连载")
                },
                directoryResult = {
                    SourceDirectory(
                        book.identity,
                        listOf(SourceChapter("1", "第一章", "https://www.wenku8.net/novel/working-cleanup/1.htm")),
                    )
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val stale = async { owner.loadAll(operation = DetailMutationOperation.REFRESH_DETAIL) }
            try {
                withTimeout(5_000) { firstDetailEntered.await() }
                assertEquals(DetailMutationPhase.WORKING, owner.mutation?.phase)

                withTimeout(5_000) { owner.loadAll() }
                assertEquals("Same-book hydration must not coalesce with freshness", 2, detailRequests)
                assertNull(owner.mutation)
                owner.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name)
                assertEquals(DetailMutationOperation.ADD_TO_LIBRARY, owner.mutation?.operation)
                assertEquals(DetailMutationPhase.SUCCESS, owner.mutation?.phase)

                releaseFirstDetail.complete(Unit)
                withTimeout(5_000) { stale.join() }
                assertTrue(stale.isCancelled)
                assertTrue(owner.localState.inLibrary)
                assertEquals(DetailMutationOperation.ADD_TO_LIBRARY, owner.mutation?.operation)
                assertEquals(DetailMutationPhase.SUCCESS, owner.mutation?.phase)
            } finally {
                releaseFirstDetail.complete(Unit)
                stale.cancelAndJoin()
            }
        }
    }

    @Test
    fun first_search_result_keeps_independent_failures_and_can_explicitly_reload() = runBlocking(Dispatchers.Main) {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "first-result", "首次结果")
        val chapter = SourceChapter("first-1", "第一章", "https://www.wenku8.net/novel/first-result/1.htm")
        var recovered = false
        var detailRequests = 0
        var directoryRequests = 0
        controller {
            FakeSession(
                detail = { requested ->
                    detailRequests++
                    if (!recovered) throw SourceException(
                        SourceErrorCode.SESSION_REQUIRED,
                        SourceDiagnostic("detail-login", "detail-classify", "session-required"),
                    )
                    SourceBookDetail(requested, "简介", emptyList(), "连载")
                },
                directoryResult = {
                    directoryRequests++
                    if (!recovered) throw SourceException(
                        SourceErrorCode.NETWORK_TIMEOUT,
                        SourceDiagnostic("directory-timeout", "directory-request", "network-timeout"),
                    )
                    SourceDirectory(book.identity, listOf(chapter))
                },
            )
        }.use { flow ->
            val provider = AggregateSearchTestProvider(listOf(packageInfo)) { request ->
                org.tsuyomi.shared.sourcecontract.SourceSearchPage(request.sourceId, request.requestId, listOf(book))
            }
            SourceSearchRouteOwner(provider, SavedStateHandle(), SourceSearchStore(context), flow.modern.tagUsage).use { search ->
                search.handle(org.tsuyomi.feature.search.SearchAction.EditQuery(book.title))
                search.submit()
                flow.open(requireNotNull(search.packageFor(search.uiState.items.single())))
                flow.prepareBook(search.uiState.items.single())
            }
            val detail = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            detail.restore(packageInfo)

            assertEquals(SourceErrorCode.SESSION_REQUIRED, (detail.state as SourceBookState.Failure).code)
            assertEquals(SourceErrorCode.NETWORK_TIMEOUT, (detail.directoryState as SourceBookState.Failure).code)
            assertEquals(1, directoryRequests)
            assertFalse(detail.resumeDirectoryIfNeeded())
            recovered = true
            detail.execute(SourceDetailRouteOwner.Command.REFRESH_DETAIL.name)

            assertEquals(book.identity, (detail.state as SourceBookState.Content).value.summary.identity)
            assertEquals(listOf(chapter), (detail.directoryState as SourceBookState.Content).value.chapters)
            assertEquals(2, detailRequests)
            assertEquals(2, directoryRequests)
            assertEquals(DetailMutationPhase.SUCCESS, detail.mutation?.phase)
        }
    }

    @Test
    fun cancelled_directory_load_resumes_without_refetching_admitted_detail() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "cancelled-directory", "目录恢复")
        val directoryEntered = CompletableDeferred<Unit>()
        val releaseFirstDirectory = CompletableDeferred<Unit>()
        var detailRequests = 0
        var directoryRequests = 0
        val chapters = listOf(
            SourceChapter("90001", "第一章 薄雾", "https://www.wenku8.net/novel/2/cancelled-directory/90001.htm"),
            SourceChapter("90002", "第二章 回响", "https://www.wenku8.net/novel/2/cancelled-directory/90002.htm"),
        )
        controller {
            FakeSession(
                detail = { sourceBook ->
                    detailRequests++
                    SourceBookDetail(sourceBook.copy(title = "已接纳详情"), "简介", listOf("来源标签"), "连载")
                },
                directoryResult = {
                    directoryRequests++
                    if (directoryRequests == 1) {
                        directoryEntered.complete(Unit)
                        releaseFirstDirectory.await()
                    }
                    SourceDirectory(book.identity, chapters)
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
            val loading = async { owner.loadAll() }
            directoryEntered.await()

            assertEquals("已接纳详情", (owner.state as SourceBookState.Content).value.summary.title)
            assertTrue(owner.directoryState is SourceBookState.Loading)
            loading.cancel()
            try {
                loading.await()
            } catch (_: CancellationException) {
                // Route removal interrupts only the unfinished directory request.
            }

            assertTrue(owner.needsDirectoryLoad())
            assertTrue(owner.resumeDirectoryIfNeeded())

            assertEquals(1, detailRequests)
            assertEquals(2, directoryRequests)
            val directory = (owner.directoryState as SourceBookState.Content).value
            assertEquals(book.identity, directory.bookIdentity)
            assertEquals(listOf("90001", "90002"), directory.chapters.map { it.chapterId })
            assertEquals(listOf("第一章 薄雾", "第二章 回响"), directory.chapters.map { it.title })
            assertFalse(owner.needsDirectoryLoad())
            assertFalse(owner.resumeDirectoryIfNeeded())
        }
    }

    @Test
    fun directory_for_a_different_book_is_rejected_before_canonical_admission() = runBlocking {
        val packageInfo = installFixture()
        val requested = summary(SOURCE_FLOW_TEST_SOURCE_ID, "requested-book", "请求作品")
        val other = summary(SOURCE_FLOW_TEST_SOURCE_ID, "different-book", "其他作品")
        val chapter = SourceChapter(
            "81001",
            "不属于请求作品",
            "https://www.wenku8.net/novel/2/different-book/81001.htm",
        )
        controller {
            FakeSession(directoryResult = { SourceDirectory(other.identity, listOf(chapter)) })
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(requested)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}

            owner.loadDirectory()

            val failure = owner.directoryState as SourceBookState.Failure
            assertEquals(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, failure.code)
            assertEquals("directory-admission", failure.diagnostic.stage)
            assertEquals("wrong-book-identity", failure.diagnostic.safeCode)
            assertFalse(owner.needsDirectoryLoad())
        }
    }

    @Test
    fun directory_verification_failure_stays_typed_without_automatic_retry() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verification-required-directory", "需验证目录")
        var directoryRequests = 0
        controller {
            FakeSession(directoryResult = {
                directoryRequests++
                throw SourceException(
                    SourceErrorCode.VERIFICATION_REQUIRED,
                    SourceDiagnostic("directory-verification", "directory-classify", "verification-required"),
                )
            })
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}

            owner.loadDirectory()
            owner.acceptVerifiedDirectoryResult()

            val failure = owner.directoryState as SourceBookState.Failure
            assertEquals(SourceErrorCode.VERIFICATION_REQUIRED, failure.code)
            assertEquals("verification-required", failure.diagnostic.safeCode)
            assertFalse(owner.needsDirectoryLoad())
            assertFalse(owner.resumeDirectoryIfNeeded())
            assertEquals(1, directoryRequests)
        }
    }

    @Test
    fun cancelled_detail_load_releases_only_its_own_working_mutation() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "cancelled-load", "取消加载")
        controller {
            FakeSession(
                detail = { throw CancellationException("native request cancelled") },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val owner = SourceDetailRouteOwner(flow, SavedStateHandle()) {}

            try {
                owner.loadAll(operation = DetailMutationOperation.REFRESH_DETAIL)
                error("Expected structured cancellation")
            } catch (_: CancellationException) {
                // Native cancellation is control flow, not an error state.
            }

            assertNull(owner.mutation)
            assertTrue(owner.state !is SourceBookState.Failure)
        }
    }

    @Test
    fun late_verified_chapter_cannot_enter_reader_or_cache_after_session_reopen() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verified-old", "验证前作品")
        val chapter = SourceChapter("verified-1", "验证前章节", "https://www.wenku8.net/novel/verified-old/1.htm")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var opens = 0
        val oldSession = FakeSession(chapterVerifiedResult = { requested, remoteBookId, _ ->
            entered.complete(Unit)
            release.await()
            readerDocument(remoteBookId, requested)
        })
        controller { if (opens++ == 0) oldSession else FakeSession() }.use { flow ->
            try {
                flow.open(packageInfo)
                flow.prepareBook(book)
                flow.prepareChapter(chapter)
                val request = async {
                    flow.chapterVerifiedPage(CapturedVerifiedPage(chapter.url, chapter.url, "<html></html>"))
                }
                withTimeout(5_000) { entered.await() }
                flow.sourceBecameUnavailable()
                flow.open(packageInfo)
                release.complete(Unit)

                assertFalse(request.await())
                assertNull(flow.consumeVerifiedChapterLoad())
                assertEquals(emptySet<String>(), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)))
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun verified_chapter_rejects_a_different_document_before_reader_and_cache_admission() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verified-book", "验证作品")
        val chapter = SourceChapter("verified-1", "请求章节", "https://www.wenku8.net/novel/verified-book/1.htm")
        val wrong = chapter.copy(chapterId = "wrong-chapter")
        controller { FakeSession(chapterVerifiedResult = { _, remoteBookId, _ -> readerDocument(remoteBookId, wrong) }) }
            .use { flow ->
                flow.open(packageInfo)
                flow.prepareBook(book)
                flow.prepareChapter(chapter)

                assertFalse(flow.chapterVerifiedPage(CapturedVerifiedPage(chapter.url, chapter.url, "<html></html>")))
                val rejected = requireNotNull(flow.consumeVerifiedChapterLoad())
                assertNull(rejected.document)
                assertEquals(SourceErrorCode.MALFORMED_SOURCE_RESPONSE, rejected.failure?.code)
                assertEquals("wrong-chapter-identity", rejected.failure?.diagnostic?.safeCode)
                assertEquals(emptySet<String>(), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId, wrong.chapterId)))
            }
    }

    @Test
    fun late_verified_chapter_is_rejected_after_leaving_and_returning_to_the_same_chapter() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verified-chapter-return", "验证章节作品")
        val chapter = SourceChapter("verified-return-1", "原章节", "https://www.wenku8.net/novel/verified-chapter-return/1.htm")
        val other = chapter.copy(chapterId = "verified-return-2", title = "下一章", url = "https://www.wenku8.net/novel/verified-chapter-return/2.htm")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        controller {
            FakeSession(chapterVerifiedResult = { requested, remoteBookId, _ ->
                entered.complete(Unit)
                release.await()
                readerDocument(remoteBookId, requested)
            })
        }.use { flow ->
            try {
                flow.open(packageInfo)
                flow.prepareBook(book)
                flow.prepareChapter(chapter)
                val request = async {
                    flow.chapterVerifiedPage(CapturedVerifiedPage(chapter.url, chapter.url, "<html></html>"))
                }
                withTimeout(5_000) { entered.await() }
                flow.prepareChapter(other)
                flow.prepareChapter(chapter)
                release.complete(Unit)

                assertFalse(request.await())
                assertEquals(chapter, flow.selectedChapter)
                assertNull(flow.consumeVerifiedChapterLoad())
                assertEquals(emptySet<String>(), flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)))
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun reader_owner_loads_exact_chapter_and_directory_sequence() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "301", "阅读器详情")
        val first = SourceChapter("30101", "第一章", "https://www.wenku8.net/novel/3/301/30101.htm")
        val second = SourceChapter("30102", "第二章", "https://www.wenku8.net/novel/3/301/30102.htm")
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second), SourceDirectoryUnit.PAGE) },
                chapterResult = { chapter, remoteBookId -> readerDocument(remoteBookId, chapter) },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val savedState = SavedStateHandle(mapOf(
                ReaderSourceIdKey to book.identity.sourceId,
                ReaderPackageShaKey to packageInfo.packageSha256,
                ReaderGrantKey to packageInfo.effectiveGrantFingerprint.orEmpty(),
                ReaderSummaryKey to SourceValueCodec.encodeSummary(book).toString(),
                ReaderChapterKey to SourceValueCodec.encodeDirectory(SourceDirectory(book.identity, listOf(first))),
                ReaderOfflineKey to false,
            ))
            val owner = SourceReaderRouteOwner(flow, savedState)

            owner.restore(packageInfo)
            owner.load()

            assertEquals(listOf(first, second), owner.chapters)
            assertEquals(SourceDirectoryUnit.PAGE, owner.directoryUnit)
            assertEquals(first, owner.currentChapter)
            assertEquals(first.chapterId, owner.document?.identity?.contentId)
            assertEquals(false, owner.loading)
            assertNull(owner.failure)

            val restored = SourceReaderRouteOwner(flow, savedState)
            assertEquals(listOf(first, second), restored.chapters)
            assertEquals(SourceDirectoryUnit.PAGE, restored.directoryUnit)
            restored.restore(packageInfo)
            assertEquals(listOf(first, second), restored.chapters)
            assertEquals(SourceDirectoryUnit.PAGE, restored.directoryUnit)

            // Retargeting the flow clears its directory; restoring this Reader still keeps same-book provenance.
            val otherBook = summary(SOURCE_FLOW_TEST_SOURCE_ID, "301-other", "另一作品")
            flow.prepareBook(otherBook)
            restored.restore(packageInfo)
            assertEquals(listOf(first), restored.chapters)
            assertEquals(SourceDirectoryUnit.PAGE, restored.directoryUnit)

            val otherChapter = SourceChapter("301-other-1", "第一章", "https://www.wenku8.net/novel/3/301-other/1.htm")
            savedState[ReaderSummaryKey] = SourceValueCodec.encodeSummary(otherBook).toString()
            savedState[ReaderChapterKey] = SourceValueCodec.encodeDirectory(SourceDirectory(otherBook.identity, listOf(otherChapter)))
            flow.prepareBook(otherBook)
            restored.restore(packageInfo)
            assertEquals(listOf(otherChapter), restored.chapters)
            assertEquals(SourceDirectoryUnit.CHAPTER, restored.directoryUnit)
            restored.sourceUnavailable()
            assertTrue(restored.chapters.isEmpty())
            assertEquals(SourceDirectoryUnit.CHAPTER, restored.directoryUnit)
            owner.dispose()
            restored.dispose()
        }
    }

    @Test
    fun reader_bookmark_retry_restores_exact_target_and_same_chapter_jumps_without_refetching() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "305", "语义书签")
        val first = SourceChapter("30501", "第一章", "https://www.wenku8.net/novel/3/305/30501.htm")
        val second = SourceChapter("30502", "第二章", "https://www.wenku8.net/novel/3/305/30502.htm")
        val previous = ReaderLocator(
            document = DocumentIdentity(book.identity, first.chapterId),
            blockId = "p-${first.chapterId}",
            characterOffset = 2,
            capturedAt = SOURCE_FLOW_TEST_TIME,
        )
        val target = previous.copy(
            document = previous.document.copy(contentId = second.chapterId),
            blockId = "p-${second.chapterId}",
            characterOffset = 3,
        )
        val earlier = target.copy(characterOffset = 1)
        val requested = mutableListOf<String>()
        var failSecond = true
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { chapter, remoteBookId ->
                    requested += chapter.chapterId
                    if (chapter == second && failSecond) {
                        failSecond = false
                        throw SourceException(
                            SourceErrorCode.NETWORK_TIMEOUT,
                            SourceDiagnostic("bookmark-retry-fixture", "chapter", "timeout"),
                        )
                    }
                    readerDocument(remoteBookId, chapter)
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            flow.saveProgress(previous, LocatorPrecision.EXACT)
            flow.toggleBookmark(target)
            flow.toggleBookmark(earlier)
            val savedState = SavedStateHandle()
            val owner = SourceReaderRouteOwner(flow, savedState)
            owner.load()
            owner.selectBookmark(target)
            assertEquals(SourceErrorCode.NETWORK_TIMEOUT, owner.failure?.code)
            owner.dispose()

            val restored = SourceReaderRouteOwner(flow, SavedStateHandle(
                savedState.keys().associateWith { savedState.get<Any?>(it) },
            ))
            restored.load()
            assertEquals(second.chapterId, restored.document?.identity?.contentId)
            assertEquals(target, restored.restoredLocator)
            assertEquals(previous, library.progress(book.identity)?.locator)
            restored.selectBookmark(earlier)
            assertEquals(earlier, restored.restoredLocator)
            restored.selectBookmark(target)
            assertEquals(target, restored.restoredLocator)
            assertEquals(listOf(first.chapterId, second.chapterId, second.chapterId), requested)
            assertEquals(previous, library.progress(book.identity)?.locator)
            restored.dispose()
        }
    }

    @Test
    fun reader_cross_chapter_session_return_does_not_require_origin_bookmark() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "305-return", "跨章返回")
        val first = SourceChapter("305r01", "第一章", "https://www.wenku8.net/novel/3/305/305r01.htm")
        val second = SourceChapter("305r02", "第二章", "https://www.wenku8.net/novel/3/305/305r02.htm")
        val origin = ReaderLocator(
            document = DocumentIdentity(book.identity, first.chapterId),
            blockId = "p-${first.chapterId}",
            characterOffset = 4,
            capturedAt = SOURCE_FLOW_TEST_TIME,
        )
        val bookmark = origin.copy(
            document = origin.document.copy(contentId = second.chapterId),
            blockId = "p-${second.chapterId}",
            characterOffset = 9,
        )
        val requested = mutableListOf<String>()
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { chapter, remoteBookId ->
                    requested += chapter.chapterId
                    readerDocument(remoteBookId, chapter)
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            flow.toggleBookmark(bookmark)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            owner.load()

            owner.selectBookmark(bookmark)
            assertEquals(second.chapterId, owner.document?.identity?.contentId)
            assertEquals(bookmark, owner.restoredLocator)
            assertTrue(flow.bookmarks(book.identity).none { it.namesSameBookmarkPositionAs(origin) })

            owner.selectLocator(origin)

            assertEquals(first.chapterId, owner.document?.identity?.contentId)
            assertEquals(origin, owner.restoredLocator)
            assertNull(owner.failure)
            assertEquals(listOf(first.chapterId, second.chapterId), requested)
            owner.dispose()
        }
    }

    @Test
    fun failedMountedProgressDoesNotCommitBookMetadata() = runBlocking {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "rollback", "Mounted progress rollback")
        controller { FakeSession() }.use { flow ->
            flow.open(pkg)
            flow.prepareBook(book)
            val before = library.book(book.identity)
            val locator = ReaderLocator(DocumentIdentity(book.identity, "chapter"), blockId = "p-1",
                characterOffset = 1, capturedAt = SOURCE_FLOW_TEST_TIME)
            val sql = database.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER reject_capture BEFORE INSERT ON reading_progress BEGIN SELECT RAISE(ABORT, 'rejected-capture'); END")
            try {
                val failure = runCatching { flow.saveProgress(locator, locator.precision) }.exceptionOrNull()
                assertTrue(generateSequence(failure) { it.cause }.any { it.message.orEmpty().contains("rejected-capture") })
                assertNull(library.progress(book.identity))
                assertEquals(before, library.book(book.identity))
            } finally { sql.execSQL("DROP TRIGGER reject_capture") }
        }
    }

    @Test
    fun readerStorageRollbackRetainsMountedBodyAndAllowsNextSave() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "receipt-rollback", "Reader storage")
        val chapter = SourceChapter("read", "Read", "https://example.test/read")
        controller { FakeSession(directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
            chapterResult = { row, id -> readerDocument(id, row) }) }.use { flow ->
            flow.open(pkg)
            flow.prepareBook(book)
            flow.prepareChapter(chapter)
            val reader = SourceReaderRouteOwner(flow, SavedStateHandle())
            val messages = mutableListOf<Int>()
            flow.readerStorageFeedback = { messages += it }
            try {
                reader.load()
                val document = requireNotNull(reader.document)
                val generation = reader.documentGeneration
                val position = ReaderLocator(document.identity, "p-read", characterOffset = 1, capturedAt = SOURCE_FLOW_TEST_TIME)
                val sql = database.openHelper.writableDatabase
                sql.execSQL("CREATE TRIGGER reject_mount BEFORE INSERT ON reading_progress BEGIN SELECT RAISE(ABORT, 'storage'); END")
                try {
                    flow.submitReaderObservation { reader.recordMountedDocument(document, generation, position) }.join()
                    assertEquals(listOf(R.string.publication_progress_write_failed), messages)
                    assertSame(document, reader.document)
                    assertNull(library.progress(book.identity))
                    assertTrue(library.readerHistoryEntries().isEmpty())
                } finally { sql.execSQL("DROP TRIGGER reject_mount") }
                flow.submitReaderObservation { reader.recordMountedDocument(document, generation, position) }.join()
                assertEquals(position, library.progress(book.identity)?.locator)
                assertEquals(book.identity, library.readerHistoryEntries().single().book.identity)
                assertSame(document, reader.document)
            } finally { reader.dispose() }
        }
    }

    @Test
    fun readerCompletionDistinguishesRejectedInsertFromCommittedReadbackFailure() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "receipt-completion", "Reader completion")
        controller { FakeSession() }.use { flow ->
            flow.open(pkg)
            flow.beginDetailSelection(book)
            val messages = mutableListOf<Int>()
            flow.readerStorageFeedback = { messages += it }
            var reconciled = 0
            suspend fun complete() {
                flow.submitReaderObservation {
                    flow.markChapterCompleted(book.identity, "done")
                    reconciled++
                }.join()
            }
            val sql = database.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER reject_done BEFORE INSERT ON completed_chapters BEGIN SELECT RAISE(ABORT, 'storage'); END")
            try { complete() } finally { sql.execSQL("DROP TRIGGER reject_done") }
            assertEquals(0, reconciled)
            assertTrue(library.completedChapterIds(book.identity).isEmpty())
            assertNull(library.book(book.identity))
            assertEquals(listOf(R.string.publication_progress_write_failed), messages)
            // Fail only the SELECT, after the real row has committed. Throwing in Room's
            // independent query observer crashes the test process, not the caller.
            sql.execSQL("ALTER TABLE completed_chapters RENAME TO saved_completions")
            sql.execSQL("CREATE VIEW completed_chapters AS SELECT identity_key, " +
                "abs(-9223372036854775808) AS chapter_id, source_id, remote_book_id, " +
                "completed_at_epoch_second, completed_at_nano FROM saved_completions")
            sql.execSQL("CREATE TRIGGER save_done INSTEAD OF INSERT ON completed_chapters BEGIN " +
                "INSERT INTO saved_completions(identity_key, chapter_id, source_id, remote_book_id, " +
                "completed_at_epoch_second, completed_at_nano) VALUES (NEW.identity_key, NEW.chapter_id, " +
                "NEW.source_id, NEW.remote_book_id, NEW.completed_at_epoch_second, NEW.completed_at_nano); END")
            try { complete() } finally {
                sql.execSQL("DROP VIEW completed_chapters")
                sql.execSQL("ALTER TABLE saved_completions RENAME TO completed_chapters")
            }
            assertEquals(1, reconciled)
            assertEquals(setOf("done"), library.completedChapterIds(book.identity))
            assertEquals(listOf(R.string.publication_progress_write_failed, R.string.reader_progress_refresh_failed), messages)
        }
    }

    @Test
    fun readerStorageFeedbackRejectsStaleConsumersAndPreservesCancellation() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "receipt-scope", "Reader scope")
        controller { FakeSession() }.use { flow ->
            flow.open(pkg)
            flow.beginDetailSelection(book)
            val messages = mutableListOf<Int>()
            flow.readerStorageFeedback = { messages += it }
            val locator = ReaderLocator(DocumentIdentity(book.identity, "read"), "p-read", characterOffset = 1,
                capturedAt = SOURCE_FLOW_TEST_TIME)
            var notified = false
            flow.commitForumObservation(save = {
                flow.saveForumObservation(locator, true, beforeSave = { throw java.io.IOException("write failed") })
            }, notify = { notified = true })
            assertFalse(notified)
            assertNull(library.progress(book.identity))
            assertEquals(listOf(R.string.publication_progress_write_failed), messages)
            messages.clear()
            flow.submitReaderObservation {
                flow.beginDetailSelection(book)
                throw java.io.IOException("previous entry")
            }.join()
            flow.submitReaderObservation {
                flow.readerStorageFeedback = { messages += it }
                throw android.database.sqlite.SQLiteFullException("previous document")
            }.join()
            val cancelled = flow.submitReaderObservation { throw CancellationException("retired") }
            cancelled.join()
            assertTrue(cancelled.isCancelled)
            assertTrue(messages.isEmpty())
        }
    }

    @Test
    fun sameChapterBookmarkRestorationRejectsStaleProgressCallbackUntilTheNewGenerationCommits() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "306", "书签回调围栏")
        val chapter = SourceChapter("30601", "第一章", "https://www.wenku8.net/novel/3/306/30601.htm")
        val oldLocator = ReaderLocator(
            document = DocumentIdentity(book.identity, chapter.chapterId),
            blockId = "p-${chapter.chapterId}",
            characterOffset = 1,
            capturedAt = SOURCE_FLOW_TEST_TIME,
        )
        val bookmark = oldLocator.copy(characterOffset = 7)
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
                chapterResult = { requested, remoteBookId -> readerDocument(remoteBookId, requested) },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(chapter)
            flow.toggleBookmark(bookmark)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            owner.load()
            val oldDocumentGeneration = owner.documentGeneration

            owner.selectBookmark(bookmark)

            assertEquals(bookmark, owner.restoredLocator)
            assertNull(library.progress(book.identity))
            owner.saveProgress(oldLocator, LocatorPrecision.EXACT, oldDocumentGeneration)
            assertNull(library.progress(book.identity))

            owner.saveProgress(bookmark, LocatorPrecision.EXACT, owner.documentGeneration)
            assertEquals(bookmark, library.progress(book.identity)?.locator)
            owner.dispose()
        }
    }

    @Test
    fun ordinary_reader_illustration_finishes_after_same_document_bookmark_selection() = runBlocking {
        assertPendingIllustrationSettlesAfterLocatorSelection(useBookmark = true, failImage = false)
    }

    @Test
    fun ordinary_reader_illustration_failure_finishes_after_same_document_locator_selection() = runBlocking {
        assertPendingIllustrationSettlesAfterLocatorSelection(useBookmark = false, failImage = true)
    }

    @Test
    fun visible_reader_adopts_inflight_preload_failure_without_restart_or_progress() = runBlocking {
        assertPendingIllustrationSettlesAfterLocatorSelection(useBookmark = false, failImage = true, beginSilentPreload = true)
    }

    private suspend fun assertPendingIllustrationSettlesAfterLocatorSelection(
        useBookmark: Boolean,
        failImage: Boolean,
        beginSilentPreload: Boolean = false,
    ) = coroutineScope {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "image-lifetime", "插图定位寿命")
        val chapter = SourceChapter("image-lifetime-1", "图文", "https://www.wenku8.net/novel/image-lifetime/1.htm")
        val image = ReaderBlock.Image(
            blockId = "image-1",
            resource = ReaderResourceRef.RemoteHttps("https://pic.example.test/image-lifetime.webp"),
            altText = "章节插图",
        )
        val document = ReaderDocument(
            identity = DocumentIdentity(book.identity, chapter.chapterId),
            title = chapter.title,
            blocks = listOf(ReaderBlock.Paragraph("p-1", "插图前的正文"), image),
        )
        val locator = ReaderLocator(
            document = document.identity,
            blockId = "p-1",
            characterOffset = 3,
            capturedAt = SOURCE_FLOW_TEST_TIME,
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val settled = CompletableDeferred<Unit>()
        val bitmap = if (failImage) null else Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        var imageRequests = 0
        var chapterRequests = 0
        val repository = object : CoverRepository {
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                throw AssertionError("Legacy Reader must not call forum resource download")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                throw AssertionError("Legacy Reader must not call forum resource offline admission")
            override fun cached(request: CoverRequest): CoverUiState.Ready? = null
            override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                imageRequests++
                emit(CoverUiState.Loading(request.fallback))
                entered.complete(Unit)
                release.await()
                emit(if (bitmap == null) {
                    CoverUiState.Failed(CoverFailureReason.NETWORK, request.fallback)
                } else {
                    CoverUiState.Ready(bitmap)
                })
                settled.complete(Unit)
            }
        }
        try {
            controller {
                FakeSession(
                    directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
                    chapterResult = { _, _ -> chapterRequests++; document },
                )
            }.use { flow ->
                flow.open(packageInfo)
                flow.prepareBook(book)
                flow.prepareChapter(chapter)
                if (useBookmark) flow.toggleBookmark(locator)
                val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
                try {
                    owner.load()
                    val originalGeneration = owner.documentGeneration
                    if (beginSilentPreload) owner.preloadAdjacent(this, true, repository,
                        "package-revision", "credential-revision", settleDelayMillis = 0L)
                    else owner.loadImage(image, repository, "package-revision", "credential-revision", this)
                    withTimeout(5_000) { entered.await() }
                    assertTrue(owner.imageStates[image.blockId] is CoverUiState.Loading)
                    if (beginSilentPreload) {
                        owner.loadImage(image, repository, "package-revision", "credential-revision", this)
                        assertEquals(1, imageRequests)
                    }

                    if (useBookmark) owner.selectBookmark(locator) else owner.selectLocator(locator)

                    assertEquals(document, owner.document)
                    assertEquals(locator, owner.restoredLocator)
                    assertTrue(owner.documentGeneration > originalGeneration)
                    assertTrue(owner.imageStates[image.blockId] is CoverUiState.Loading)
                    release.complete(Unit)
                    withTimeout(5_000) { settled.await() }

                    if (failImage) {
                        assertEquals(CoverFailureReason.NETWORK, (owner.imageStates[image.blockId] as CoverUiState.Failed).reason)
                    } else {
                        assertEquals(bitmap, (owner.imageStates[image.blockId] as CoverUiState.Ready).bitmap)
                    }
                    owner.loadImage(image, repository, "package-revision", "credential-revision", this)
                    yield()
                    assertEquals(1, imageRequests)
                    assertEquals(1, chapterRequests)
                    assertNull(owner.failure)
                    if (beginSilentPreload) {
                        assertNull(library.progress(book.identity))
                        owner.loadImage(image, repository, "package-revision", "credential-revision", this, retry = true)
                        withTimeout(5_000) { while (imageRequests < 2) yield() }
                        assertEquals(2, imageRequests)
                    }
                } finally {
                    release.complete(Unit)
                    owner.dispose()
                }
            }
        } finally {
            bitmap?.recycle()
        }
    }

    @Test
    fun suspended_internal_link_cannot_inject_fragment_into_newer_chapter() = runBlocking {
        assertSuspendedInternalLinkIsFenced()
    }

    @Test
    fun suspended_internal_link_cannot_inject_fragment_after_same_chapter_selection_aba() = runBlocking {
        assertSuspendedInternalLinkIsFenced(returnToLinkedChapter = true)
    }

    @Test
    fun cancelled_internal_link_cannot_commit_chapter_or_fragment_after_snapshot_persistence() = runBlocking {
        assertSuspendedInternalLinkIsFenced(cancelSelection = true)
    }

    private suspend fun assertSuspendedInternalLinkIsFenced(
        returnToLinkedChapter: Boolean = false,
        cancelSelection: Boolean = false,
    ) = coroutineScope {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "link-selection", "书内链接围栏")
        val first = SourceChapter("link-first", "起点", "https://www.wenku8.net/novel/link-selection/first.htm")
        val second = SourceChapter("link-second", "链接目标", "https://www.wenku8.net/novel/link-selection/second.htm")
        val third = SourceChapter("link-third", "较新选择", "https://www.wenku8.net/novel/link-selection/third.htm")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var holdNextSnapshotReturn = false
        val delegate = (context.applicationContext as TsuyomiApplication).preferencesDataStore
        val snapshotDataStore = object : DataStore<Preferences> by delegate {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                val updated = delegate.updateData(transform)
                if (holdNextSnapshotReturn) {
                    holdNextSnapshotReturn = false
                    entered.complete(Unit)
                    // The durable write is accepted, but its caller has not resumed yet. Newer
                    // writes remain free to finish through the real DataStore.
                    withContext(NonCancellable) { release.await() }
                }
                return updated
            }
        }
        val requestedChapters = mutableListOf<String>()
        SourceFlowController(
            context = context,
            library = library,
            snapshotStore = SourceFlowSnapshotStore(snapshotDataStore),
            remoteCapabilitySetFingerprint = fixtureInstaller::remoteCapabilitySetFingerprint,
            directActionTokens = directActionTokens,
            openSession = {
                FakeSession(
                    directoryResult = { SourceDirectory(book.identity, listOf(first, second, third)) },
                    chapterResult = { chapter, remoteBookId ->
                        requestedChapters += chapter.chapterId
                        val loaded = readerDocument(remoteBookId, chapter)
                        if (chapter == second) loaded.copy(blocks = listOf(
                            ReaderBlock.Paragraph("p-${chapter.chapterId}", "链接目标正文", anchorId = "stale-link"),
                        )) else loaded
                    },
                )
            },
        ).use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            owner.load()
            val originalDocument = owner.document
            holdNextSnapshotReturn = true
            val suspendedLink = async { owner.navigateLink(ReaderLinkTarget.Internal(second.chapterId, "stale-link")) }
            try {
                withTimeout(5_000) { entered.await() }
                assertEquals("The link has not been handed back to the route yet", first, flow.selectedChapter)
                val savedLink = requireNotNull(SourceFlowSnapshotStore(delegate).read(book.identity.sourceId))
                assertEquals(second.chapterId, savedLink.chapter?.chapterId)
                assertEquals("stale-link", savedLink.fragment)
                assertFalse(flow.committedReaderTarget(savedLink.copy(fragment = null)))
                assertFalse(flow.committedReaderTarget(savedLink.copy(selectionId = "other")))
                assertEquals(first, owner.currentChapter)
                if (cancelSelection) {
                    suspendedLink.cancel()
                    release.complete(Unit)
                    suspendedLink.join()
                    assertTrue(suspendedLink.isCancelled)
                    assertEquals(first, owner.currentChapter)
                    assertEquals(originalDocument, owner.document)
                    assertEquals(first, flow.selectedChapter)
                    owner.selectChapter(second)
                } else {
                    owner.selectChapter(third)
                    if (returnToLinkedChapter) owner.selectChapter(second)
                    release.complete(Unit)
                    suspendedLink.await()
                }
                val selected = if (returnToLinkedChapter || cancelSelection) second else third
                owner.load()

                assertEquals(selected, owner.currentChapter)
                assertEquals(selected.chapterId, owner.document?.identity?.contentId)
                assertNull(owner.restoredLocator)
                assertNull(owner.failure)
                assertFalse(owner.loading)
                assertEquals(listOf(first.chapterId, selected.chapterId), requestedChapters)
                withTimeout(5_000) {
                    val snapshots = SourceFlowSnapshotStore(delegate)
                    while (snapshots.read(book.identity.sourceId)?.let { it.chapter?.chapterId == selected.chapterId && it.fragment == null } != true) yield()
                }
            } finally {
                release.complete(Unit)
                suspendedLink.cancel()
                suspendedLink.join()
                owner.dispose()
            }
        }
    }

    @Test
    fun accepted_internal_link_restores_named_anchor_in_selected_chapter() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "accepted-link", "有效书内链接")
        val first = SourceChapter("accepted-first", "起点", "https://www.wenku8.net/novel/accepted-link/first.htm")
        val second = SourceChapter("accepted-second", "链接目标", "https://www.wenku8.net/novel/accepted-link/second.htm")
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { chapter, remoteBookId ->
                    readerDocument(remoteBookId, chapter).copy(blocks = listOf(
                        ReaderBlock.Paragraph("p-${chapter.chapterId}", "有效链接正文", anchorId = "accepted-anchor"),
                    ))
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val state = SavedStateHandle(mapOf(
                ReaderSourceIdKey to book.identity.sourceId, ReaderPackageShaKey to packageInfo.packageSha256,
                ReaderGrantKey to packageInfo.effectiveGrantFingerprint.orEmpty(), ReaderSummaryKey to SourceValueCodec.encodeSummary(book).toString(),
                ReaderHandoverGenerationKey to SourceGatewayFactory.savedNavigationGeneration(context, packageInfo),
                ReaderChapterKey to SourceValueCodec.encodeDirectory(SourceDirectory(book.identity, listOf(first))),
            ))
            var owner = SourceReaderRouteOwner(flow, state)
            try {
                owner.restore(packageInfo)
                owner.load()
                owner.navigateLink(ReaderLinkTarget.Internal(second.chapterId, "accepted-anchor"))
                owner.dispose()
                state[ReaderNavigationSessionKey] = "previous-process"
                owner = SourceReaderRouteOwner(flow, state)
                owner.restore(packageInfo)
                owner.load()

                assertEquals(second, owner.currentChapter)
                assertEquals(DocumentIdentity(book.identity, second.chapterId), owner.restoredLocator?.document)
                assertEquals("p-${second.chapterId}", owner.restoredLocator?.blockId)
                assertEquals(0, owner.restoredLocator?.characterOffset)
                assertNull(owner.failure)

                val progress = requireNotNull(owner.restoredLocator).copy(characterOffset = 2)
                assertTrue(owner.recordMountedDocument(requireNotNull(owner.document), owner.documentGeneration, progress))
                repeat(2) {
                    owner.dispose()
                    state[ReaderNavigationSessionKey] = "previous-process"
                    owner = SourceReaderRouteOwner(flow, state)
                    owner.restore(packageInfo)
                    owner.load()

                    assertNull(owner.failure)
                    assertEquals(second, owner.currentChapter)
                    assertEquals(progress.document, owner.document?.identity)
                    assertEquals(progress.blockId, owner.restoredLocator?.blockId)
                    assertEquals(progress.characterOffset, owner.restoredLocator?.characterOffset)
                }
            } finally {
                owner.dispose()
            }
        }
    }

    @Test
    fun local_pin_recovery_never_replays_either_website_outcome() = runBlocking {
        val pkg = installFixture()
        for ((index, outcome) in listOf(
            "remote-unresolved-local-pin-failed" to SourceDetailRouteOwner.LocalPinFailure.UNRESOLVED,
            "remote-confirmed-local-pin-failed" to SourceDetailRouteOwner.LocalPinFailure.CONFIRMED,
        ).withIndex()) {
            val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "local-retry-$index", "Local retry")
            controller { FakeSession(addRemote = { _, _ -> error("Local retry repeated the website write") }) }.use { flow ->
                flow.open(pkg)
                flow.prepareBook(book)
                val detail = SourceDetailRouteOwner(flow, SavedStateHandle()) {}
                try {
                    assertTrue(detail.recordLocalPinFailure(book, outcome.first) { true })
                    assertEquals(outcome.second, detail.localPinFailure)
                    detail.execute(SourceDetailRouteOwner.Command.ADD_TO_LIBRARY.name)
                    assertTrue(library.libraryEntry(book.identity)?.localMembership == true)
                    assertNull(detail.localPinFailure)
                } finally { detail.dispose() }
            }
        }
    }

    @Test
    fun ordinary_reentry_preserves_book_fraction_and_late_origin_turn_survives_disposal() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val chapter = SourceChapter("read", "Read", "https://example.test/read")
        for ((index, fraction) in listOf(0.25, 0.75, 1.0, null).withIndex()) {
            val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "preserve-$index", "Reentry")
            controller { FakeSession(directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
                chapterResult = { row, id -> readerDocument(id, row) }) }.use { flow ->
                flow.open(pkg)
                flow.prepareBook(book)
                flow.prepareChapter(chapter)
                val prior = ReaderLocator(DocumentIdentity(book.identity, chapter.chapterId), "p-read",
                    characterOffset = 1, bookProgress = fraction, capturedAt = SOURCE_FLOW_TEST_TIME)
                flow.saveProgress(prior, prior.precision)
                val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
                owner.load()
                val generation = owner.documentGeneration
                val observation = prior.copy(bookProgress = null, capturedAt = prior.capturedAt.plusSeconds(1))
                assertTrue(owner.recordMountedDocument(requireNotNull(owner.document), generation, observation))
                assertEquals(fraction, library.progress(book.identity)?.locator?.bookProgress)
                owner.requestAdjacent("removed", false)
                assertEquals(SourceErrorCode.EMPTY_SOURCE_RESPONSE, owner.failure?.code)
                owner.dismissFailure()
                val turn = observation.copy(characterOffset = 2, capturedAt = observation.capturedAt.plusSeconds(1))
                val receipt = flow.submitReaderObservation { owner.saveProgress(turn, turn.precision, generation) }
                owner.dispose()
                receipt.join()
                assertEquals(turn, library.progress(book.identity)?.locator)
            }
        }
    }

    @Test
    fun reader_images_use_host_media_context_and_require_explicit_retry() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "304", "插图章节")
        val chapter = SourceChapter("30401", "插图", "https://www.wenku8.net/novel/3/304/30401.htm")
        val image = ReaderBlock.Image(
            blockId = "image-1",
            resource = ReaderResourceRef.RemoteHttps("https://pic.example.test/30401.webp"),
            altText = "章节插图",
            width = 900,
            height = 1200,
        )
        val document = ReaderDocument(
            identity = DocumentIdentity(book.identity, chapter.chapterId),
            title = chapter.title,
            blocks = listOf(image),
        )
        val requests = mutableListOf<CoverRequest>()
        val repository = object : CoverRepository {
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                throw AssertionError("Legacy Reader must not call forum resource download")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                throw AssertionError("Legacy Reader must not call forum resource offline admission")
            override fun cached(request: CoverRequest): CoverUiState.Ready? = null
            override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                requests += request
                emit(CoverUiState.Failed(CoverFailureReason.NETWORK, request.fallback))
            }
        }
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
                chapterResult = { _, _ -> document },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(chapter)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            owner.load()

            owner.loadImage(image, repository, "package-revision", "credential-revision", this)
            withTimeout(1_000) {
                while (owner.imageStates[image.blockId] !is CoverUiState.Failed) yield()
            }
            assertEquals(1, requests.size)
            assertEquals((image.resource as ReaderResourceRef.RemoteHttps).url, requests.single().transportUrl)
            assertEquals(chapter.url, requests.single().referrerUrl)
            assertEquals(MediaKind.READER_ILLUSTRATION, requests.single().mediaKind)

            owner.loadImage(image, repository, "package-revision", "credential-revision", this)
            yield()
            owner.hideImage(image, owner.imageGeneration)
            assertTrue("One visible consumer remains", owner.imageStates[image.blockId] is CoverUiState.Failed)
            owner.hideImage(image, owner.imageGeneration - 1)
            assertTrue(owner.imageStates.containsKey(image.blockId))
            assertEquals(1, requests.size)

            owner.loadImage(image, repository, "package-revision", "credential-revision", this, retry = true)
            withTimeout(1_000) {
                while (requests.size < 2) yield()
            }
            assertEquals(2, requests.size)
            owner.hideImage(image, owner.imageGeneration)
            assertFalse(owner.imageStates.containsKey(image.blockId))
            owner.dispose()
        }
    }

    @Test
    fun reader_preloads_one_adjacent_chapter_and_two_images_then_consumes_memory_cache() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "preload-1", "预加载")
        val first = SourceChapter("preload-101", "第一章", "https://example.test/preload-101")
        val second = SourceChapter("preload-102", "第二章", "https://example.test/preload-102")
        val images = (1..3).map { index ->
            ReaderBlock.Image(
                blockId = "preload-image-$index",
                resource = ReaderResourceRef.RemoteHttps("https://pic.example.test/preload-$index.webp"),
                altText = "插图$index",
                width = 900,
                height = 1200,
            )
        }
        val requestedChapters = mutableListOf<String>()
        val preparingNext = CompletableDeferred<Unit>()
        val allowAdmission = CompletableDeferred<Unit>()
        val checkingAuthority = CompletableDeferred<Unit>()
        val allowSubmission = CompletableDeferred<Unit>()
        var signalSubmission: (() -> Unit)? = null
        val nextStarted = CompletableDeferred<Unit>()
        val imagesSubmitted = CompletableDeferred<Unit>()
        val mediaRequests = mutableListOf<CoverRequest>()
        val repository = object : CoverRepository {
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                throw AssertionError("Legacy Reader must not call forum resource download")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                throw AssertionError("Legacy Reader must not call forum resource offline admission")
            override fun cached(request: CoverRequest): CoverUiState.Ready? = null
            override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                assertTrue("Speculative images must not compete ahead of the adjacent chapter", nextStarted.isCompleted)
                mediaRequests += request
                if (mediaRequests.size == 2) imagesSubmitted.complete(Unit)
                emit(CoverUiState.Failed(CoverFailureReason.NETWORK, request.fallback))
            }
        }
        controller {
            val session = FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { requested, remoteBookId ->
                    requestedChapters += requested.chapterId
                    if (requested == second) {
                        nextStarted.complete(Unit)
                        signalSubmission?.invoke()
                        imagesSubmitted.await() // A slow body must not serialize the media lane behind completion.
                    }
                    readerDocument(remoteBookId, requested).let { document ->
                        if (requested == first) document.copy(blocks = images + document.blocks)
                        else document.copy(identity = document.identity.copy(revision = "chapter-v2"))
                    }
                },
            )
            object : SourceFlowSession by session {
                override suspend fun chapter(chapter: SourceChapter, remoteBookId: String, offlineOnly: Boolean,
                    admission: (suspend () -> Unit)?, onSubmitted: (() -> Unit)?): ReaderDocument {
                    if (chapter == second) {
                        // A cache miss can suspend in request preparation before client admission.
                        preparingNext.complete(Unit)
                        allowAdmission.await()
                        admission?.invoke()
                        checkingAuthority.complete(Unit)
                        allowSubmission.await()
                        signalSubmission = onSubmitted
                    }
                    return session.chapter(chapter, remoteBookId, offlineOnly, admission)
                }
            }
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())

            owner.load()
            assertEquals(listOf(first.chapterId), requestedChapters)
            var resumed = true
            coroutineScope {
                owner.preloadAdjacent(this, true, repository, packageInfo.packageSha256, "credential-revision",
                    settleDelayMillis = 1L, isActive = { resumed })
                resumed = false
            }
            assertFalse(nextStarted.isCompleted)
            assertTrue(mediaRequests.isEmpty())
            owner.preloadAdjacent(this, false, null, null, null)
            withTimeout(5_000) {
                // Join the existing preload/image jobs, including post-read admission and cache publication.
                coroutineScope {
                    val settledAt = SystemClock.elapsedRealtime()
                    owner.preloadAdjacent(
                        scope = this,
                        enabled = true,
                        repository = repository,
                        packageRevision = packageInfo.packageSha256,
                        credentialRevision = "credential-revision",
                    )
                    assertFalse(nextStarted.isCompleted)
                    withTimeout(1_400) {
                        preparingNext.await()
                        assertTrue("Request preparation must not release speculative media", mediaRequests.isEmpty())
                        allowAdmission.complete(Unit)
                        checkingAuthority.await()
                        assertTrue("Lease validation still precedes submission", mediaRequests.isEmpty())
                        allowSubmission.complete(Unit)
                        nextStarted.await()
                    }
                    assertTrue("Speculation must respect the full stability window", SystemClock.elapsedRealtime() - settledAt >= 150L)
                    owner.preloadAdjacent(this, true, repository, packageInfo.packageSha256, "credential-revision")
                }
            }

            assertEquals(first.chapterId, owner.document?.identity?.contentId)
            assertEquals(1, requestedChapters.count { it == second.chapterId })
            assertEquals(images.take(2).map { (it.resource as ReaderResourceRef.RemoteHttps).url }, mediaRequests.map { it.transportUrl })
            assertTrue(mediaRequests.all { it.mediaKind == MediaKind.READER_ILLUSTRATION })
            assertTrue(owner.imageStates.values.none { it is CoverUiState.Failed })
            assertNull(library.progress(book.identity))

            owner.selectChapter(second)
            owner.load()

            assertEquals(second.chapterId, owner.document?.identity?.contentId)
            assertEquals("chapter-v2", owner.document?.identity?.revision)
            assertEquals(1, requestedChapters.count { it == second.chapterId })
            assertNull(library.progress(book.identity))
            // A completed back/forward handoff must land at the requested edge, not replay
            // the earlier directory selection's locator or issue another chapter request.
            owner.requestAdjacent(first.chapterId, true)
            assertEquals(first, owner.currentChapter)
            assertEquals(1.0, requireNotNull(owner.restoredLocator?.chapterProgress), 0.0)
            owner.requestAdjacent(second.chapterId, false)
            assertEquals(second, owner.currentChapter)
            assertEquals(0.0, requireNotNull(owner.restoredLocator?.chapterProgress), 0.0)
            assertEquals(listOf(first.chapterId, second.chapterId), requestedChapters)
            assertFalse(owner.loading)
            assertNull(owner.failure)
            assertNull(library.progress(book.identity))
            owner.dispose()
        }
    }

    @Test
    fun retired_completed_reader_prefetch_is_evicted_before_the_next_explicit_retry() = runBlocking(Dispatchers.Main) {
        assertRetiredCompletedReaderPrefetchRetry(consumeWhileDisabled = false)
    }

    @Test
    fun disabled_reader_prefetch_admission_evicts_retired_entry_before_first_post_enable_retry() = runBlocking(Dispatchers.Main) {
        assertRetiredCompletedReaderPrefetchRetry(consumeWhileDisabled = true)
    }

    private suspend fun assertRetiredCompletedReaderPrefetchRetry(consumeWhileDisabled: Boolean) {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "1234", "Retired completed prefetch")
        val chapterReads = AtomicInteger()
        val openSession = SourceSessionOwner.extensionClientFactory(context, directActionTokens)
        controller { installed ->
            val delegate = openSession(installed)
            object : SourceFlowSession by delegate {
                override suspend fun chapter(chapter: SourceChapter, remoteBookId: String, offlineOnly: Boolean,
                    admission: (suspend () -> Unit)?, onSubmitted: (() -> Unit)?): ReaderDocument {
                    chapterReads.incrementAndGet()
                    return delegate.chapter(chapter, remoteBookId, offlineOnly, admission, onSubmitted)
                }
            }
        }.use { flow ->
            flow.open(pkg)
            flow.prepareBook(book)
            val directory = (flow.requestDirectory(book) as SourceBookState.Content).value
            val first = directory.chapters.first()
            val second = directory.chapters.last()
            assertEquals(listOf("10001", "10002"), directory.chapters.map { it.chapterId })
            flow.prepareChapter(first)
            // ReaderChapterKey predates directory count provenance; restore the exact old target envelope.
            val savedChapter = org.json.JSONObject(SourceValueCodec.encodeDirectory(
                SourceDirectory(book.identity, listOf(first))).toString(Charsets.UTF_8))
                .apply { remove("unit") }.toString().toByteArray(Charsets.UTF_8)
            val savedState = SavedStateHandle(mapOf(
                ReaderSourceIdKey to book.identity.sourceId,
                ReaderPackageShaKey to pkg.packageSha256,
                ReaderGrantKey to pkg.effectiveGrantFingerprint.orEmpty(),
                ReaderSummaryKey to SourceValueCodec.encodeSummary(book).toString(),
                ReaderChapterKey to savedChapter,
                ReaderOfflineKey to false,
            ))
            val owner = SourceReaderRouteOwner(flow, savedState)
            try {
                owner.restore(pkg)
                assertTrue("A saved target does not require directory count metadata", owner.sourceReady)
                assertEquals(first, owner.currentChapter)
                assertNull(owner.failure)
                owner.load(offlineOnly = false)
                assertEquals(first.chapterId, owner.document?.identity?.contentId)
                withTimeout(10_000) {
                    coroutineScope { owner.preloadAdjacent(this, true, null, null, null, settleDelayMillis = 0L) }
                }
                assertEquals("Preload must finish through the real SDK before retirement", 2, chapterReads.get())
                val initialPolicy = requireNotNull(library.sourceRemotePolicy(book.identity.sourceId))
                library.setSourceEnabled(book.identity.sourceId, false)
                flow.sourceOptionsChanged(book.identity.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                if (!consumeWhileDisabled) {
                    library.setSourceEnabled(book.identity.sourceId, true)
                    flow.sourceOptionsChanged(book.identity.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                }

                val retired = runCatching { owner.selectAdjacentChapter(second, end = false) }
                if (consumeWhileDisabled) {
                    assertTrue("Disabled admission must return its typed failure without transport", retired.isSuccess)
                    assertEquals(SourceErrorCode.EXTENSION_CANCELLED, owner.failure?.code)
                } else {
                    assertTrue("The first foreground use must reject its old prefetch authority", retired.isFailure)
                }
                assertEquals(first.chapterId, owner.document?.identity?.contentId)
                assertFalse(owner.loading)
                assertEquals("Retirement must not automatically replay a source read", 2, chapterReads.get())
                if (consumeWhileDisabled) {
                    library.setSourceEnabled(book.identity.sourceId, true)
                    flow.sourceOptionsChanged(book.identity.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                }
                assertEquals(initialPolicy.sourceEnabledRevision + 2,
                    requireNotNull(library.sourceRemotePolicy(book.identity.sourceId)).sourceEnabledRevision)

                // These are the exact existing Reader onRetry consumer calls. Adjacent failure
                // retains the mounted first chapter and pending target through route restoration.
                owner.restore(pkg)
                val retry = runCatching { owner.load(offlineOnly = false) }
                assertEquals("One explicit Retry must fetch once with fresh authority, not reuse the retired entry", 3,
                    chapterReads.get())
                assertTrue("The explicit retry must settle successfully", retry.isSuccess)
                assertEquals(second.chapterId, owner.document?.identity?.contentId)
                assertEquals(second, owner.currentChapter)
                assertNull(owner.failure)
                assertFalse(owner.loading)
                assertNull(library.progress(book.identity))
                assertTrue(library.readerHistoryEntries().isEmpty())
            } finally { owner.dispose() }
        }
    }

    @Test
    fun reader_preload_failure_is_silent_until_foreground_navigation() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "preload-2", "预加载失败")
        val first = SourceChapter("preload-201", "第一章", "https://example.test/preload-201")
        val second = SourceChapter("preload-202", "第二章", "https://example.test/preload-202")
        val requestedChapters = mutableListOf<String>()
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { requested, remoteBookId ->
                    requestedChapters += requested.chapterId
                    if (requested == second) {
                        throw SourceException(
                            SourceErrorCode.VERIFICATION_REQUIRED,
                            SourceDiagnostic("preload-verification", "reader-preload", "verification-required"),
                        )
                    }
                    readerDocument(remoteBookId, requested)
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())

            owner.load()
            withTimeout(5_000) {
                // A completed speculative failure is silent; the later explicit selection reads afresh.
                coroutineScope { owner.preloadAdjacent(this, true, null, null, null, settleDelayMillis = 0L) }
            }
            assertEquals(1, requestedChapters.count { it == second.chapterId })

            assertEquals(first.chapterId, owner.document?.identity?.contentId)
            assertNull(owner.failure)
            assertNull(library.progress(book.identity))

            owner.selectChapter(second)
            owner.load()

            assertEquals(first.chapterId, owner.document?.identity?.contentId)
            assertEquals(SourceErrorCode.VERIFICATION_REQUIRED, owner.failure?.code)
            assertEquals(2, requestedChapters.count { it == second.chapterId })
            owner.dispose()
        }
    }

    @Test
    fun claimed_reader_prefetch_failure_uses_original_error_without_replay() = runBlocking(Dispatchers.Main) {
        assertClaimedPrefetchFailure(retryBeforeOldReadReturns = false)
    }

    @Test
    fun explicit_reader_retry_rejects_late_claimed_prefetch_failure() = runBlocking(Dispatchers.Main) {
        assertClaimedPrefetchFailure(retryBeforeOldReadReturns = true)
    }

    private suspend fun assertClaimedPrefetchFailure(retryBeforeOldReadReturns: Boolean) {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "claimed-failure", "Claimed failure")
        val first = SourceChapter("first", "Mounted first", "https://example.test/claimed-first")
        val second = SourceChapter("second", "Exact next", "https://example.test/claimed-second")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val originalFailure = SourceException(SourceErrorCode.VERIFICATION_REQUIRED,
            SourceDiagnostic("claimed-prefetch-verification", "reader-preload", "verification-required"))
        var nextReads = 0
        controller {
            FakeSession(directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { chapter, remoteBookId ->
                    if (chapter == second && ++nextReads == 1) {
                        entered.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                        throw originalFailure
                    }
                    readerDocument(remoteBookId, chapter)
                })
        }.use { flow ->
            flow.open(pkg)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            try {
                owner.load()
                val mounted = owner.document
                withTimeout(10_000) {
                    coroutineScope {
                        try {
                            owner.preloadAdjacent(this, true, null, null, null, settleDelayMillis = 0L)
                            entered.await()
                            val claimed = async(start = CoroutineStart.UNDISPATCHED) {
                                runCatching { owner.selectAdjacentChapter(second, end = false) }
                            }
                            assertEquals(second, owner.pendingChapter)
                            assertTrue(owner.loading)
                            assertEquals(mounted, owner.document)
                            if (retryBeforeOldReadReturns) owner.load(refresh = true)
                            release.complete(Unit)
                            val claimedResult = claimed.await()
                            if (!retryBeforeOldReadReturns) {
                                assertTrue(claimedResult.isSuccess)
                                assertEquals("Claimed failure must not make another acquisition", 1, nextReads)
                                assertTrue("The exact typed failure belongs to this selection", owner.failure === originalFailure)
                                assertEquals(mounted, owner.document)
                                assertEquals(first, owner.currentChapter)
                                assertEquals(second, owner.pendingChapter)
                                assertFalse(owner.loading)
                                owner.retryLoad()
                            }
                        } finally {
                            release.complete(Unit)
                        }
                    }
                }
                assertEquals("Only the explicit retry may acquire the chapter again", 2, nextReads)
                assertEquals(second, owner.currentChapter)
                assertEquals(DocumentIdentity(book.identity, second.chapterId), owner.document?.identity)
                assertNull(owner.failure)
                assertNull(owner.pendingChapter)
                assertFalse(owner.loading)
                assertNull(library.progress(book.identity))
            } finally { owner.dispose() }
        }
    }

    @Test
    fun ordinary_boundary_retains_origin_media_until_exact_image_retry_without_refetching_body() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "image-boundary", "Image boundary")
        val first = SourceChapter("origin", "Origin", "https://example.test/origin")
        val second = SourceChapter("landing", "Landing", "https://example.test/landing")
        val originImage = ReaderBlock.Image("origin-art", ReaderResourceRef.RemoteHttps("https://example.test/origin.png"), "origin")
        val landingImage = ReaderBlock.Image("target-art", ReaderResourceRef.RemoteHttps("https://example.test/landing.png"), "target")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pixels = CoverUiState.Ready(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
        var landingReads = 0
        var bodyReads = 0
        val media = object : CoverRepository {
            override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                error("Reading is not a download")
            override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? =
                error("Not an offline transition")
            override fun cached(request: CoverRequest): CoverUiState.Ready? = null
            override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                if (request.transportUrl.endsWith("/landing.png") && ++landingReads == 1) {
                    entered.complete(Unit)
                    release.await()
                    emit(CoverUiState.Failed(CoverFailureReason.DECODE_FAILED, request.fallback))
                } else emit(pixels)
            }
        }
        try {
            controller { FakeSession(directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { chapter, id ->
                    val body = readerDocument(id, chapter)
                    if (chapter == first) body.copy(blocks = body.blocks + originImage)
                    else { bodyReads++; body.copy(blocks = listOf(landingImage)) }
                }) }.use { flow ->
                flow.open(pkg)
                flow.prepareBook(book)
                flow.prepareChapter(first)
                flow.configureCoverRepository(SourceCoverCacheState(media, book.identity.sourceId, pkg.packageSha256, "credential"))
                val reader = SourceReaderRouteOwner(flow, SavedStateHandle())
                try {
                    reader.load()
                    val origin = requireNotNull(reader.document)
                    val generation = reader.documentGeneration
                    withTimeout(10_000) {
                        val turn = launch { reader.selectAdjacentChapter(second, false) }
                        entered.await()
                        assertSame(origin, reader.document)
                        assertTrue(reader.loading)
                        reader.loadImage(originImage, media, pkg.packageSha256, "credential", this)
                        while (reader.imageStates[originImage.blockId] !== pixels) yield()
                        release.complete(Unit)
                        turn.join()
                    }
                    assertEquals(SourceErrorCode.EMPTY_SOURCE_RESPONSE, reader.failure?.code)
                    assertSame(origin, reader.document)
                    assertSame(pixels, reader.imageStates[originImage.blockId])
                    assertEquals(generation, reader.documentGeneration)
                    assertEquals(first, flow.selectedChapter)
                    assertEquals(second, reader.pendingChapter)
                    assertNull(library.progress(book.identity))
                    reader.retryLoad()
                    assertNull(reader.failure)
                    assertEquals(second, flow.selectedChapter)
                    assertEquals(landingImage.blockId, reader.restoredLocator?.blockId)
                    assertSame(pixels, reader.imageStates[landingImage.blockId])
                    assertEquals(1, bodyReads)
                    assertEquals(2, landingReads)
                    assertNull(library.progress(book.identity))
                } finally { release.complete(Unit); reader.dispose() }
            }
        } finally { pixels.bitmap.recycle() }
    }

    @Test
    fun cancelled_boundary_acquisition_surfaces_recovery_until_dismissed_without_losing_the_origin() = runBlocking {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "cancel-boundary", "Cancelled boundary")
        val first = SourceChapter("origin", "Origin", "https://example.test/origin")
        val second = SourceChapter("next", "Next", "https://example.test/next")
        controller { FakeSession(directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
            chapterResult = { chapter, id ->
                if (chapter == second) throw CancellationException("Acquisition cancelled")
                readerDocument(id, chapter)
            }) }.use { flow ->
            flow.open(pkg)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val reader = SourceReaderRouteOwner(flow, SavedStateHandle())
            try {
                reader.load()
                val origin = requireNotNull(reader.document)
                val outcome = runCatching { reader.selectAdjacentChapter(second, false) }
                assertTrue(outcome.exceptionOrNull() is CancellationException)
                assertSame(origin, reader.document)
                assertEquals(second, reader.pendingChapter)
                assertFalse(reader.loading)
                assertEquals(SourceErrorCode.EXTENSION_CANCELLED, reader.failure?.code)
                reader.dismissFailure()
                assertNull(reader.pendingChapter)
                assertNull(reader.failure)
                assertEquals(first, reader.loadTargetChapter)
                assertEquals(first, flow.selectedChapter)
                assertNull(library.progress(book.identity))
            } finally { reader.dispose() }
        }
    }

    @Test
    fun cancelled_claimed_boundary_keeps_origin_and_rejects_late_body() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "cancel-claimed", "Cancel")
        val first = SourceChapter("first", "First", "https://example.test/first")
        val second = SourceChapter("second", "Second", "https://example.test/second")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var nextReads = 0
        controller { FakeSession(directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
            chapterResult = { chapter, id ->
                if (chapter == second) {
                    nextReads++
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
                readerDocument(id, chapter)
            }) }.use { flow ->
            flow.open(pkg)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val reader = SourceReaderRouteOwner(flow, SavedStateHandle())
            try {
                reader.load()
                val original = reader.document
                val generation = reader.documentGeneration
                val forward = ReaderLocator(requireNotNull(original).identity, "p-${first.chapterId}",
                    characterOffset = 3, capturedAt = SOURCE_FLOW_TEST_TIME)
                val reverse = forward.copy(characterOffset = 1, capturedAt = forward.capturedAt.plusSeconds(1))
                withTimeout(10_000) {
                    coroutineScope {
                        try {
                            reader.preloadAdjacent(this, true, null, null, null, settleDelayMillis = 0L)
                            entered.await()
                            val turn = launch(start = CoroutineStart.UNDISPATCHED) { reader.requestAdjacent(second.chapterId, false) }
                            assertEquals(second, reader.pendingChapter)
                            reader.saveProgress(forward, forward.precision, generation)
                            assertEquals(forward, library.progress(book.identity)?.locator)
                            reader.saveProgress(reverse, reverse.precision, generation)
                            reader.cancelAdjacent()
                            release.complete(Unit)
                            turn.join()
                        } finally { release.complete(Unit) }
                    }
                }
                assertSame(original, reader.document)
                assertEquals(first, flow.selectedChapter)
                assertNull(reader.pendingChapter)
                assertNull(reader.failure)
                assertEquals(reverse, library.progress(book.identity)?.locator)
                assertFalse(reader.loading)
                assertEquals(generation, reader.documentGeneration)
                val store = SourceFlowSnapshotStore((context.applicationContext as TsuyomiApplication).preferencesDataStore)
                assertEquals(first.chapterId, store.read(book.identity.sourceId)?.chapter?.chapterId)
                assertEquals(1, nextReads)
            } finally { reader.dispose() }
        }
    }

    @Test
    fun cancelled_reader_preload_cannot_publish_a_late_adjacent_document() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "preload-3", "预加载取消")
        val first = SourceChapter("preload-301", "第一章", "https://example.test/preload-301")
        val second = SourceChapter("preload-302", "第二章", "https://example.test/preload-302")
        val third = SourceChapter("preload-303", "第三章", "https://example.test/preload-303")
        val adjacentEntered = CompletableDeferred<Unit>()
        val releaseAdjacent = CompletableDeferred<Unit>()
        val requestedChapters = mutableListOf<String>()
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second, third)) },
                chapterResult = { requested, remoteBookId ->
                    val document = readerDocument(remoteBookId, requested)
                    requestedChapters += requested.chapterId
                    if (requested == second && requestedChapters.count { it == second.chapterId } == 1) {
                        adjacentEntered.complete(Unit)
                        withContext(NonCancellable) { releaseAdjacent.await() }
                    }
                    document
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())

            try {
                owner.load()
                val mounted = withTimeout(10_000) {
                    // Join the held job after releasing it; a yield does not prove its late result settled.
                    coroutineScope {
                        try {
                            owner.preloadAdjacent(this, true, null, null, null, settleDelayMillis = 0L)
                            adjacentEntered.await()
                            owner.selectChapter(third)
                            owner.load()
                            assertEquals(readerDocument(book.identity.remoteBookId, third).blocks, owner.document?.blocks)
                            owner.documentGeneration
                        } finally {
                            releaseAdjacent.complete(Unit)
                        }
                    }
                }
                assertEquals(mounted, owner.documentGeneration)
                assertEquals(third, owner.currentChapter)
                assertEquals(DocumentIdentity(book.identity, third.chapterId), owner.document?.identity)

                owner.selectChapter(second)
                owner.load()
                assertEquals(DocumentIdentity(book.identity, second.chapterId), owner.document?.identity)
                assertEquals(2, requestedChapters.count { it == second.chapterId })
            } finally {
                owner.dispose()
            }
        }
    }

    @Test
    fun stale_reader_request_cannot_replace_selected_chapter() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "302", "章节切换")
        val first = SourceChapter("30201", "第一章", "https://www.wenku8.net/novel/3/302/30201.htm")
        val second = SourceChapter("30202", "第二章", "https://www.wenku8.net/novel/3/302/30202.htm")
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { chapter, remoteBookId ->
                    if (chapter.chapterId == first.chapterId) {
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                    }
                    readerDocument(remoteBookId, chapter)
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            val stale = async { owner.load() }
            firstEntered.await()

            owner.selectChapter(second)
            owner.load()
            releaseFirst.complete(Unit)
            stale.await()

            assertEquals(second, owner.currentChapter)
            assertEquals(second.chapterId, owner.document?.identity?.contentId)
            assertEquals(false, owner.loading)
            assertNull("A superseded read cannot publish a recovery failure into the replacement", owner.failure)
        }
    }

    @Test
    fun disposed_reader_owner_rejects_in_flight_result() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "303", "离开阅读器")
        val chapter = SourceChapter("30301", "第一章", "https://www.wenku8.net/novel/3/303/30301.htm")
        val chapterEntered = CompletableDeferred<Unit>()
        val releaseChapter = CompletableDeferred<Unit>()
        controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
                chapterResult = { requested, remoteBookId ->
                    chapterEntered.complete(Unit)
                    releaseChapter.await()
                    readerDocument(remoteBookId, requested)
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(chapter)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            val inFlight = async { owner.load() }
            chapterEntered.await()

            owner.dispose()
            releaseChapter.complete(Unit)
            inFlight.await()

            assertNull(owner.document)
            assertNull("A disposed Reader cannot publish a stale recovery failure", owner.failure)
        }
    }

    @Test
    fun cancelled_current_reader_load_does_not_publish_recovery_failure() = runBlocking {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "cancelled-reader", "Cancelled current Reader")
        val chapter = SourceChapter("cancelled-1", "Cancelled chapter", "https://www.wenku8.net/novel/cancelled-reader/1.htm")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        controller { FakeSession(
            directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
            chapterResult = { requested, remote ->
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                readerDocument(remote, requested)
            },
        ) }.use { flow ->
            flow.open(pkg); flow.prepareBook(book); flow.prepareChapter(chapter)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            val pending = async { owner.load() }
            try {
                withTimeout(10_000) { entered.await() }
                pending.cancel()
                release.complete(Unit)
                withTimeout(10_000) { pending.join() }
                assertTrue(pending.isCancelled)
                assertNull(owner.document)
                assertNull("Real coroutine cancellation must not create an actionable authority failure", owner.failure)
                assertFalse(owner.loading)
                assertNull(library.progress(book.identity))
            } finally {
                release.complete(Unit)
                pending.cancelAndJoin()
                owner.dispose()
            }
        }
    }

    @Test
    fun remote_library_refresh_and_local_copy_are_explicit_and_route_scoped() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val credentials = org.tsuyomi.core.security.SourceCredentialStore(context)
        val binding = SourceGatewayFactory.handoverBinding(packageInfo)
        val values = binding.origins.associateWith { origin -> credentials.get(
            org.tsuyomi.core.security.SourceCredentialPartition(sourceId, org.tsuyomi.shared.sourcecontract.HttpsOrigin(origin))) }
        suspend fun selectAccount(uid: String) {
            val generation = requireNotNull(credentials.beginHandover(binding, credentials.handoverState(sourceId).generation))
            assertTrue(credentials.completeHandover(binding, generation, values, requiresStableUid = true))
            assertTrue(credentials.commitVerifiedUid(binding, credentials.handoverState(sourceId).generation, uid))
        }
        selectAccount("fixture-favorites-account-1")
        val ownerA = SourceGatewayFactory.durableOwner(context, packageInfo)
        val alignmentA = SourceGatewayFactory.mirrorAlignment(context, packageInfo)
        var reads = 0
        var writes = 0
        val first = summary(sourceId, "401", "网站收藏一").copy(canonicalUrl = "", remoteTargetId = "first")
        val second = summary(sourceId, "402", "网站收藏二").copy(canonicalUrl = "", remoteTargetId = "second")
        val third = summary(sourceId, "403", "另一个账号的收藏").copy(remoteTargetId = "second")
        var pages: (String?) -> RemoteLibraryPage = { RemoteLibraryPage(listOf(first, second), null, true) }
        controller {
            FakeSession(
                listRemote = { cursor ->
                    reads++
                    pages(cursor)
                },
                targetsResult = {
                    RemoteLibraryTargetsResult(
                        sourceId,
                        listOf(
                            RemoteTarget("first", "第一分类", null, "folder"),
                            RemoteTarget("second", "第二分类", null, "folder"),
                        ),
                    )
                },
                addRemote = { _, _ ->
                    writes++
                    error("Website mutation must not run during local copy")
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            val savedState = SavedStateHandle()
            val owner = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, savedState)

            owner.restore(sourceId)
            assertEquals(RemoteLibraryRouteStatus.Idle, owner.status)
            assertEquals(0, reads)
            assertTrue(library.libraryEntries().isEmpty())

            owner.refresh()

            assertEquals(1, reads)
            assertEquals(RemoteLibraryRouteStatus.Content, owner.status)
            assertEquals(false, owner.loading)
            assertEquals(listOf(first, second), owner.books)
            assertTrue(library.libraryEntries().isEmpty())

            owner.toggleSelection(first)
            val restored = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, savedState)
            assertEquals(setOf(remoteLibrarySelectionId(first)), restored.selectedIds)
            assertEquals(RemoteLibraryRouteStatus.Idle, restored.status)
            assertTrue(restored.books.isEmpty())
            assertEquals(1, reads)

            assertEquals(RemoteLibraryCopyResult(total = 1, added = 1), owner.requestCopy())
            assertEquals(0, writes)
            assertEquals(setOf(first.identity), library.libraryEntries().map { it.book.identity }.toSet())

            val groupState = SavedStateHandle()
            val restoredAfterConfirmation = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, groupState)
            restoredAfterConfirmation.restore(sourceId)
            restoredAfterConfirmation.toggleSelection(first)
            restoredAfterConfirmation.toggleSelection(second)
            restoredAfterConfirmation.selectTarget("first")
            assertEquals(setOf(remoteLibrarySelectionId(first)), restoredAfterConfirmation.selectedIds)
            assertEquals(listOf(remoteLibrarySelectionId(first)), groupState.get<List<String>>(SourceRemoteLibraryRouteOwner.SelectedIdsKey))
            restoredAfterConfirmation.toggleSelection(second)
            assertEquals(setOf(remoteLibrarySelectionId(first)), restoredAfterConfirmation.selectedIds)
            assertEquals(listOf(first), restoredAfterConfirmation.visibleBooks)
            assertEquals("Restoring a grouped mirror is local", 1, reads)
            assertEquals(true, flow.remoteLibrary.knownFavoriteMembership(packageInfo, first.identity))
            library.setFavoritesPullEnabled(sourceId, false)
            restoredAfterConfirmation.refresh()
            assertEquals(RemoteLibraryRouteStatus.Failure("favorites-pull-disabled"), restoredAfterConfirmation.status)
            assertEquals(listOf(first), restoredAfterConfirmation.visibleBooks)
            // Re-enter this exact folder after a different route was mounted; no pull or inherited error.
            restoredAfterConfirmation.restore(sourceId)
            assertEquals(RemoteLibraryRouteStatus.Content, restoredAfterConfirmation.status)
            assertEquals("first", restoredAfterConfirmation.selectedTargetId)
            assertEquals(listOf(first), restoredAfterConfirmation.visibleBooks)
            assertEquals(1, reads)
            assertEquals(RemoteLibraryCopyResult(total = 1, added = 0), restoredAfterConfirmation.requestCopy())
            restoredAfterConfirmation.toggleSelection(first)
            restoredAfterConfirmation.selectTarget("missing")
            assertTrue(restoredAfterConfirmation.visibleBooks.isEmpty())
            assertTrue(restoredAfterConfirmation.selectedIds.isEmpty())
            assertFalse(restoredAfterConfirmation.canCopyMirror())
            assertNull(restoredAfterConfirmation.requestCopy())
            restoredAfterConfirmation.selectTarget("first")
            assertTrue(restoredAfterConfirmation.selectedIds.isEmpty())
            library.setFavoritesPullEnabled(sourceId, true)
            assertEquals("Re-enabling never dispatches a pull", 1, reads)
            restoredAfterConfirmation.refresh()
            assertEquals(2, reads)
            assertEquals(listOf(first), restoredAfterConfirmation.visibleBooks)
            restoredAfterConfirmation.selectTarget(null)
            assertEquals(RemoteLibraryCopyResult(total = 2, added = 1), restoredAfterConfirmation.requestCopy())
            assertEquals(0, writes)
            assertEquals(setOf(first.identity, second.identity), library.libraryEntries().map { it.book.identity }.toSet())

            // A new interactive login selects a different UID, never the previous actor's persisted shelf.
            selectAccount("fixture-favorites-account-2")
            val ownerB = SourceGatewayFactory.durableOwner(context, packageInfo)
            val alignmentB = SourceGatewayFactory.mirrorAlignment(context, packageInfo)
            val switched = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, SavedStateHandle())
            switched.restore(sourceId)
            assertTrue(switched.books.isEmpty())
            assertNull(flow.remoteLibrary.knownFavoriteMembership(packageInfo, first.identity))
            assertEquals("Account switch and restore cannot pull the list", 2, reads)
            flow.open(packageInfo)
            pages = { cursor ->
                if (cursor == null) RemoteLibraryPage(emptyList(), "page-two", false)
                else RemoteLibraryPage(listOf(third), null, true)
            }
            switched.refresh()
            assertEquals(listOf(third), switched.books)
            assertEquals(listOf(first.identity, second.identity),
                requireNotNull(library.remoteMirrorSnapshot(sourceId, ownerA, alignmentA)).books.map { it.book.identity })

            // Returning to A selects the same durable owner, but does not inherit its previous alignment.
            selectAccount("fixture-favorites-account-1")
            assertEquals(ownerA, SourceGatewayFactory.durableOwner(context, packageInfo))
            flow.open(packageInfo)
            switched.restore(sourceId)
            assertTrue(switched.books.isEmpty())
            pages = { RemoteLibraryPage(listOf(first), null, true, membershipComplete = false) }
            switched.refresh()
            assertEquals(listOf(first), switched.books)
            assertNull(switched.requestCopy())
            assertNull(flow.remoteMirrorSnapshot(packageInfo))
            pages = { RemoteLibraryPage(emptyList(), null, true) }
            switched.refresh()
            assertEquals(RemoteLibraryRouteStatus.Empty, switched.status)
            assertEquals(listOf(third.identity),
                requireNotNull(library.remoteMirrorSnapshot(sourceId, ownerB, alignmentB)).books.map { it.book.identity })
            assertEquals(setOf(first.identity, second.identity), library.libraryEntries().map { it.book.identity }.toSet())
        }
    }

    @Test
    fun remote_library_failed_refresh_retains_snapshot_until_successful_empty_replace() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val retained = (1..5).map { summary(sourceId, "retained-$it", "网站收藏$it") }
        var reads = 0
        var writes = 0
        controller {
            FakeSession(
                listRemote = {
                    reads++
                    when (reads) {
                        1 -> RemoteLibraryPage(retained, null, true)
                        2 -> throw SourceException(
                            SourceErrorCode.NETWORK_OFFLINE,
                            SourceDiagnostic("mirror-offline", "remote-list", "offline"),
                        )
                        else -> RemoteLibraryPage(emptyList(), null, true)
                    }
                },
                addRemote = { _, _ -> writes++; error("A mirror refresh must not write to the website") },
            )
        }.use { flow ->
            flow.open(packageInfo)
            val saved = SavedStateHandle()
            val owner = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, saved)
            owner.refresh()
            owner.toggleSelection(retained.first())
            assertEquals(retained, owner.books)
            assertEquals(5, requireNotNull(flow.remoteMirrorSnapshot(packageInfo)).books.size)

            owner.refresh()
            assertEquals(RemoteLibraryRouteStatus.Failure("offline"), owner.status)
            assertEquals(retained, owner.books)
            assertEquals(5, requireNotNull(flow.remoteMirrorSnapshot(packageInfo)).books.size)
            assertEquals(2, reads)
            assertEquals(0, writes)

            assertEquals(setOf(remoteLibrarySelectionId(retained.first())), owner.selectedIds)
            val restored = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, saved)
            owner.refresh()
            assertEquals(RemoteLibraryRouteStatus.Empty, owner.status)
            assertTrue(owner.books.isEmpty())
            restored.restore(sourceId)
            assertTrue(restored.selectedIds.isEmpty())
            assertNull(restored.requestCopy())
            assertTrue(requireNotNull(flow.remoteMirrorSnapshot(packageInfo)).books.isEmpty())
            assertEquals(3, reads)
            assertEquals(0, writes)
        }
    }

    @Test
    fun remote_library_owner_exposes_safe_transport_states() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val failures = mutableListOf(
            SourceErrorCode.SESSION_REQUIRED to "session-required",
            SourceErrorCode.VERIFICATION_REQUIRED to "verification-required",
            SourceErrorCode.EXTENSION_CANCELLED to "cancelled",
            SourceErrorCode.NETWORK_TIMEOUT to "network-timeout",
        )
        controller {
            FakeSession(
                listRemote = {
                    val (code, safeCode) = failures.removeAt(0)
                    throw SourceException(
                        code,
                        SourceDiagnostic(
                            correlationId = "remote-state-test",
                            stage = "remote-list",
                            safeCode = safeCode,
                        ),
                    )
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            val owner = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, SavedStateHandle())

            owner.refresh()
            assertEquals(RemoteLibraryRouteStatus.LoginRequired, owner.status)
            assertEquals(false, owner.loading)
            owner.refresh()
            assertEquals(RemoteLibraryRouteStatus.VerificationRequired, owner.status)
            assertEquals(false, owner.loading)
            owner.refresh()
            assertEquals(RemoteLibraryRouteStatus.Cancelled, owner.status)
            assertEquals(false, owner.loading)
            owner.refresh()
            assertEquals(RemoteLibraryRouteStatus.Failure("network-timeout"), owner.status)
            assertEquals(false, owner.loading)
        }
    }

    @Test
    fun disabled_cold_library_detail_restores_cached_metadata_without_transport() = runBlocking(Dispatchers.Main) {
        assertDisabledColdLocalEntry(restoreReader = false)
    }

    @Test
    fun disabled_cold_library_reader_restores_download_and_exact_progress_without_transport() = runBlocking(Dispatchers.Main) {
        assertDisabledColdLocalEntry(restoreReader = true)
    }

    @Test
    fun continue_missing_offline_body_keeps_shelf_failure_and_retries_only_reader() = runBlocking(Dispatchers.Main) {
        assertDisabledColdLocalEntry(restoreReader = true, missingBody = true)
    }

    private suspend fun assertDisabledColdLocalEntry(restoreReader: Boolean, missingBody: Boolean = false) {
        val pkg = installFixture()
        val identity = BookIdentity.Remote(pkg.manifest.sourceId.value, "disabled-retained")
        val book = summary(identity.sourceId, identity.remoteBookId, "Retained local book")
        val chapter = SourceChapter("retained-1", "Retained downloaded chapter", "https://www.wenku8.net/novel/2/300/retained-1.htm")
        val detail = SourceBookDetail(book, "Retained cached description", listOf("retained-source-tag"), "连载")
        val directory = SourceDirectory(identity, listOf(chapter))
        val document = readerDocument(identity.remoteBookId, chapter)
        val authority = SourceGatewayFactory.durableOwner(context, pkg)
        NormalizedSourceStore(context).apply {
            if (!restoreReader) {
                writeDetail(detail, authority)
                writeDirectory(directory, authority)
            }
            if (!missingBody) writeDocument(identity, document, authority)
        }
        val capturedAt = Instant.parse("2026-10-29T12:00:00Z")
        library.addToLibrary(LibraryBook(identity, book.title, capturedAt, capturedAt,
            author = book.author, coverUrl = book.coverUrl, canonicalUrl = book.canonicalUrl))
        val locator = ReaderLocator(DocumentIdentity(identity, chapter.chapterId), blockId = "p-${chapter.chapterId}",
            characterOffset = 7, chapterProgress = 0.4, capturedAt = capturedAt)
        library.saveProgress(ReadingProgress(identity, locator))
        library.recordReaderVisit(identity, capturedAt)
        library.setRating(identity, 4)
        library.setLocalTags(identity, listOf("retained-local-tag"))
        val entry = requireNotNull(library.libraryEntry(identity))
        library.setSourceEnabled(identity.sourceId, false)
        val installer = SourceInstallController(context, library).also { it.restoreInstalled() }
        val viewModels = androidx.lifecycle.ViewModelStore()
        val navigation = NavHostController(context).apply {
            setViewModelStore(viewModels)
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = Routes.Library) {
                composable(Routes.Library) {}; composable(Routes.Detail) {}; composable(Routes.Reader) {}
            }
        }
        val covers = SourceCoverCache(context)
        Phase2SourceGateway.resetOperationCounts()
        controller { FakeSession() }.use { flow ->
            try {
                val owner = SourceRouteOwner(installer, flow, covers, navigation, {}, library, {})
                if (restoreReader) {
                    if (missingBody) {
                        val application = context.applicationContext as TsuyomiApplication
                        val shelf = LibraryFlowController.restored(library, application.libraryPreferencesRepository,
                            "STANDARD", "", "", SystemLibraryFilter.CONTINUE.name, "GRID", "SMART", "false", "0", "0", "CHIPS")
                        shelf.retireSourceOpening = owner::retireLibraryOpening
                        val origin = navigation.currentBackStackEntry
                        coroutineScope {
                            shelf.openFromShelf(this, entry, { navigation.currentBackStackEntry === origin },
                                owner::resumeReading, owner::openLibraryDetail)
                        }
                        assertSame(origin, navigation.currentBackStackEntry)
                        val failed = requireNotNull(owner.failedOpening)
                        assertTrue(failed.resume)
                        assertEquals(identity, failed.entry.book.identity)
                        assertEquals(SourceRouteOwner.OpeningFailure.CONTENT, failed.cause)
                        owner.retryLibraryOpening(failed)
                        assertSame(origin, navigation.currentBackStackEntry)
                        val retry = requireNotNull(owner.failedOpening)
                        assertEquals(SourceRouteOwner.OpeningFailure.CONTENT, retry.cause)
                        NormalizedSourceStore(context).writeDocument(identity, document, authority)
                        owner.retryLibraryOpening(retry)
                        assertNull(owner.failedOpening)
                    } else assertTrue("Disabled source must not prevent a local downloaded-book resume", owner.resumeReading(entry))
                    assertEquals(Routes.Reader, navigation.currentDestination?.route)
                    val state = requireNotNull(navigation.currentBackStackEntry).savedStateHandle
                    assertEquals(true, state.get<Boolean>(ReaderOfflineKey))
                    val reader = SourceReaderRouteOwner(flow, state)
                    try {
                        assertNull(flow.consumePreparedResumeLoad(state))
                        assertFalse("Offline bodies still require ordinary restoration", reader.sourceReady)
                        reader.restore(pkg)
                        reader.hydratePreparedDirectory()
                        assertNull(reader.failure)
                        assertEquals(document, reader.document)
                        assertEquals(locator, reader.restoredLocator)
                    } finally { reader.dispose() }
                } else {
                    assertTrue("Disabled source must not prevent the real Library-to-cached-Detail action", owner.openLibraryDetail(entry))
                    assertEquals(Routes.Detail, navigation.currentDestination?.route)
                    assertEquals(identity, flow.selectedBook?.identity)
                    assertTrue(flow.detailState is SourceBookState.Loading)
                    assertNull("Library selection must not wait for or borrow a Browse client", flow.operationPackage)
                    assertEquals(locator, flow.selectedReadingProgress?.locator)
                    val saved = requireNotNull(navigation.currentBackStackEntry).savedStateHandle
                    val destination = SourceDetailRouteOwner(flow, saved) {}
                    try {
                        destination.loadOnEntry(pkg, Any())
                        assertEquals(detail, (destination.state as SourceBookState.Content).value)
                        assertEquals(directory, (destination.directoryState as SourceBookState.Content).value)
                        assertEquals(chapter.chapterId, destination.localState.progressChapterId)
                    } finally { destination.dispose() }
                    assertEquals(detail, (flow.detailState as SourceBookState.Content).value)
                    assertEquals(directory, (flow.directoryState as SourceBookState.Content).value)
                }
                assertEquals(0, Phase2SourceGateway.sourceRequestCount())
                val retained = requireNotNull(library.libraryEntry(identity))
                assertTrue(retained.localMembership)
                assertEquals(4, retained.rating)
                assertEquals(setOf("retained-local-tag"), retained.localTags)
                assertEquals(locator, library.progress(identity)?.locator)
            } finally { covers.clear(); viewModels.clear() }
        }
    }

    @Test
    fun disabled_ordinary_chapter_download_and_prefetch_never_reach_transport() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "disabled-download", "Disabled download")
        val chapter = SourceChapter("disabled-1", "Disabled chapter", "https://www.wenku8.net/novel/2/300/disabled-1.htm")
        var chapterReads = 0
        controller { FakeSession(chapterResult = { requested, remote ->
            chapterReads++; readerDocument(remote, requested)
        }) }.use { flow ->
            flow.open(pkg); flow.prepareBook(book); flow.prepareChapter(chapter)
            library.setSourceEnabled(book.identity.sourceId, false)
            flow.sourceOptionsChanged(book.identity.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
            assertTrue(flow.cacheChapter(book, chapter) != ChapterCacheResult.CACHED)
            assertNull(flow.prefetchChapter(book, chapter) { true })
            assertEquals("Neither ordinary consumer can fetch a disabled source", 0, chapterReads)
            assertNull(withContext(Dispatchers.IO) { NormalizedSourceStore(context).readDocument(book.identity, chapter.chapterId) })
        }
    }

    @Test
    fun ordinary_chapter_download_and_prefetch_reject_source_aba_before_publication() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture()
        val book = summary(pkg.manifest.sourceId.value, "aba-download", "Retired download")
        val chapter = SourceChapter("aba-1", "Retired chapter", "https://www.wenku8.net/novel/2/300/aba-1.htm")
        var chapterReads = 0
        controller { FakeSession(chapterResult = { requested, remote ->
            chapterReads++
            library.setSourceEnabled(book.identity.sourceId, false)
            library.setSourceEnabled(book.identity.sourceId, true)
            readerDocument(remote, requested)
        }) }.use { flow ->
            flow.open(pkg); flow.prepareBook(book); flow.prepareChapter(chapter)
            val durableOwner = SourceGatewayFactory.durableOwner(context, pkg)
            assertTrue(flow.cacheChapter(book, chapter) != ChapterCacheResult.CACHED)
            var prefetchAdmitted = false
            val retired = runCatching {
                flow.prefetchChapter(book, chapter, selectionOwner = null, onAdmitted = { prefetchAdmitted = true }) { true }
            }.exceptionOrNull()
            assertTrue("The prefetch must acquire authority before the enable ABA", prefetchAdmitted)
            assertTrue("The admitted prefetch must cancel rather than publish: $retired", retired is CancellationException)
            assertEquals(2, chapterReads)
            assertNull(withContext(Dispatchers.IO) { NormalizedSourceStore(context).readDocument(book.identity, chapter.chapterId, durableOwner) })
        }
    }

    @Test
    fun ordinary_reader_bookmark_publication_rejects_source_enable_aba_after_online_chapter_admission() = runBlocking {
        val pkg = withContext(Dispatchers.Main.immediate) { installFixture() }
        val book = summary(pkg.manifest.sourceId.value, "1234", "Pending online Reader publication")
        val flow = withContext(Dispatchers.Main.immediate) {
            controller().also { it.open(pkg); it.prepareBook(book) }
        }
        val mainHeld = java.util.concurrent.CountDownLatch(1)
        val releaseMain = java.util.concurrent.CountDownLatch(1)
        val bookmarkEntered = CompletableDeferred<Unit>()
        val paused = AtomicBoolean()
        var owner: SourceReaderRouteOwner? = null
        var mountedOrigin: ReaderDocument? = null
        var mountedGeneration = -1L
        val readerState = SavedStateHandle()
        try {
            Phase2SourceGateway.resetOperationCounts()
            val bookmark = withContext(Dispatchers.Main.immediate) {
                val directory = flow.requestDirectory(book) as SourceBookState.Content
                val chapters = directory.value.chapters
                assertEquals(listOf("10001", "10002"), chapters.map { it.chapterId })
                flow.prepareChapter(chapters.first())
                val reader = SourceReaderRouteOwner(flow, readerState).also { owner = it }
                reader.load()
                mountedOrigin = requireNotNull(reader.document)
                mountedGeneration = reader.documentGeneration
                assertEquals(chapters.first().chapterId, mountedOrigin?.identity?.contentId)
                ReaderLocator(DocumentIdentity(book.identity, chapters.last().chapterId), chapterProgress = 0.0,
                    capturedAt = SOURCE_FLOW_TEST_TIME).also { assertTrue(flow.toggleBookmark(it)) }
            }
            val initialPolicy = requireNotNull(library.sourceRemotePolicy(book.identity.sourceId))
            assertTrue(initialPolicy.sourceEnabled)
            queryObserver = { sql ->
                if (sql.startsWith("SELECT", ignoreCase = true) &&
                    sql.contains("FROM reader_bookmarks", ignoreCase = true) && paused.compareAndSet(false, true)) {
                    // This real Room lookup is reached only after requestChapter has returned its
                    // admitted online result. Let Room finish, but hold its Main continuation so
                    // the option setter can complete before the route's final document mount.
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        mainHeld.countDown()
                        check(releaseMain.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    check(mainHeld.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    bookmarkEntered.complete(Unit)
                }
            }
            coroutineScope {
                val selecting = async(Dispatchers.Main.immediate) {
                    runCatching { requireNotNull(owner).selectBookmark(bookmark) }
                }
                try {
                    withTimeout(30_000) { bookmarkEntered.await() }
                    assertEquals("Both exact chapters must have passed through the installed SDK transport", 2,
                        Phase2SourceGateway.chapterRequestCount())
                    withContext(Dispatchers.IO) {
                        library.setSourceEnabled(book.identity.sourceId, false)
                        library.setSourceEnabled(book.identity.sourceId, true)
                        val current = requireNotNull(library.sourceRemotePolicy(book.identity.sourceId))
                        assertTrue(current.sourceEnabled)
                        assertEquals(initialPolicy.sourceEnabledRevision + 2, current.sourceEnabledRevision)
                    }
                    releaseMain.countDown()
                    withTimeout(30_000) { selecting.await() }
                    withContext(Dispatchers.Main.immediate) {
                        val reader = requireNotNull(owner)
                        assertEquals("The source session stays installed; only its captured online read retired", pkg,
                            flow.operationPackage)
                        assertSame("A source-enable ABA after bookmark suspension must leave the admitted origin mounted",
                            mountedOrigin, reader.document)
                        assertEquals("The retired target must not replace the mounted document", mountedGeneration, reader.documentGeneration)
                        assertEquals(bookmark.document.contentId, reader.pendingChapter?.chapterId)
                        assertNull(reader.restoredLocator)
                        assertFalse(reader.loading)
                        assertEquals("Retired publication must preserve the user's pending bookmark", bookmark.bookmarkPositionKey(),
                            readerState.get<String>("reader-pending-bookmark-position"))
                        assertEquals("A still-current rejected Reader read must expose Retry/cache recovery",
                            SourceErrorCode.EXTENSION_CANCELLED, reader.failure?.code)
                    }
                    assertEquals("Re-enabling cannot silently replay the rejected read", 2, Phase2SourceGateway.chapterRequestCount())
                    assertNull(library.progress(book.identity))
                    assertTrue(library.readerHistoryEntries().isEmpty())
                    assertEquals(listOf(bookmark), library.bookmarks(book.identity))
                } finally {
                    releaseMain.countDown()
                    selecting.cancelAndJoin()
                }
            }
        } finally {
            releaseMain.countDown()
            queryObserver = null
            withContext(NonCancellable + Dispatchers.Main.immediate) { owner?.dispose(); flow.close() }
        }
    }

    @Test
    fun staged_verified_chapter_rejects_source_enable_aba_before_browser_completion() = runBlocking {
        val pkg = withContext(Dispatchers.Main.immediate) { installFixture() }
        val book = summary(pkg.manifest.sourceId.value, "1234", "Staged verified chapter")
        val flow = withContext(Dispatchers.Main.immediate) {
            controller().also { it.open(pkg); it.prepareBook(book) }
        }
        val viewModels = androidx.lifecycle.ViewModelStore()
        val covers = SourceCoverCache(context)
        val navigation = withContext(Dispatchers.Main.immediate) {
            NavHostController(context).apply {
                setViewModelStore(viewModels)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Library) {
                    composable(Routes.Library) {}; composable(Routes.Detail) {}; composable(Routes.Reader) {}
                    composable(Routes.VerifiedChapterPage) {}
                }
            }
        }
        val routes = SourceRouteOwner(fixtureInstaller, flow, covers, navigation, {}, library, {})
        var reader: SourceReaderRouteOwner? = null
        try {
            Phase2SourceGateway.resetOperationCounts()
            val html = withContext(Dispatchers.IO) {
                context.assets.open("chapter.html").bufferedReader().use { it.readText() }
            }
            withContext(Dispatchers.Main.immediate) {
                val directory = (flow.requestDirectory(book) as SourceBookState.Content).value
                val chapter = directory.chapters.first()
                flow.prepareChapter(chapter)
                assertTrue(routes.openReader(pkg, book, chapter, offlineOnly = false))
                val state = requireNotNull(navigation.currentBackStackEntry).savedStateHandle
                val owner = SourceReaderRouteOwner(flow, state).also { reader = it }
                owner.restore(pkg)
                navigation.navigate(Routes.VerifiedChapterPage)
                val generation = flow.mediaOwnerGeneration
                assertTrue(routes.useChapterVerifiedPage(CapturedVerifiedPage(chapter.url, chapter.url, html), chapter).accepted)
                assertNull(state.get<Long>(VerifiedChapterResultSequenceKey))
                assertNull(flow.consumeVerifiedChapterLoad())
                library.setSourceEnabled(book.identity.sourceId, false)
                library.setSourceEnabled(book.identity.sourceId, true)
                routes.completeVerifiedPage()
                assertEquals("A retired receipt cannot force a new session", generation, flow.mediaOwnerGeneration)
                assertEquals(Routes.Reader, navigation.currentDestination?.route)
                assertNull(state.get<Long>(VerifiedChapterResultSequenceKey))
                assertEquals(pkg.packageSha256, state.get<String>(NativeReadSessionOnlyKey))
                // Follow the explicit-return branch used by the actual Reader route, not load().
                owner.requireExplicitRead()
                assertTrue(owner.sourceReady)
                assertFalse(owner.loading)
                assertNull(owner.document)
                assertNull(owner.restoredLocator)
                assertEquals(SourceErrorCode.EXTENSION_CANCELLED, owner.failure?.code)
                assertEquals(directory.chapters, owner.chapters)
                assertEquals(directory, (flow.directoryState as SourceBookState.Content).value)
                assertNull(flow.consumeVerifiedChapterLoad())
                assertTrue(flow.cachedChapterIds(book.identity, listOf(chapter.chapterId)).isEmpty())
            }
            assertEquals("Rejected settlement cannot initiate a native chapter read", 0, Phase2SourceGateway.chapterRequestCount())
            assertNull(library.progress(book.identity))
            assertTrue(library.readerHistoryEntries().isEmpty())
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                reader?.dispose(); covers.clear(); viewModels.clear(); flow.close()
            }
        }
    }

    @Test
    fun verified_chapter_completion_returns_to_reader_after_source_enable_aba_during_reopened_admission() = runBlocking {
        val pkg = withContext(Dispatchers.Main.immediate) { installFixture() }
        val book = summary(pkg.manifest.sourceId.value, "1234", "Verified completion admission")
        val flow = withContext(Dispatchers.Main.immediate) {
            controller().also { it.open(pkg); it.prepareBook(book) }
        }
        val viewModels = androidx.lifecycle.ViewModelStore()
        val covers = SourceCoverCache(context)
        val navigation = withContext(Dispatchers.Main.immediate) {
            NavHostController(context).apply {
                setViewModelStore(viewModels)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Library) {
                    composable(Routes.Library) {}; composable(Routes.Detail) {}; composable(Routes.Reader) {}
                    composable(Routes.VerifiedChapterPage) {}
                }
            }
        }
        val routes = SourceRouteOwner(fixtureInstaller, flow, covers, navigation, {}, library, {})
        val mainHeld = java.util.concurrent.CountDownLatch(1)
        val releaseMain = java.util.concurrent.CountDownLatch(1)
        val admissionEntered = CompletableDeferred<Unit>()
        val policyReads = AtomicInteger()
        var reader: SourceReaderRouteOwner? = null
        try {
            Phase2SourceGateway.resetOperationCounts()
            val html = withContext(Dispatchers.IO) {
                context.assets.open("chapter.html").bufferedReader().use { it.readText() }
            }
            val (state, directory, generation) = withContext(Dispatchers.Main.immediate) {
                val directory = (flow.requestDirectory(book) as SourceBookState.Content).value
                val chapter = directory.chapters.first()
                flow.prepareChapter(chapter)
                assertTrue(routes.openReader(pkg, book, chapter, offlineOnly = false))
                val state = requireNotNull(navigation.currentBackStackEntry).savedStateHandle
                SourceReaderRouteOwner(flow, state).also { reader = it; it.restore(pkg) }
                navigation.navigate(Routes.VerifiedChapterPage)
                assertTrue(routes.useChapterVerifiedPage(CapturedVerifiedPage(chapter.url, chapter.url, html), chapter).accepted)
                assertNull(state.get<Long>(VerifiedChapterResultSequenceKey))
                assertNull(flow.consumeVerifiedChapterLoad())
                Triple(state, directory, flow.mediaOwnerGeneration)
            }
            val initialPolicy = requireNotNull(library.sourceRemotePolicy(book.identity.sourceId))
            queryObserver = { sql ->
                if (sql.startsWith("SELECT", ignoreCase = true) &&
                    sql.contains("FROM source_remote_policy", ignoreCase = true) &&
                    flow.mediaOwnerGeneration == generation + 1 && flow.sourceMediaSession(pkg) != null &&
                    policyReads.incrementAndGet() == 2) {
                    // The first ready-session lookup captured the replacement lease's old revision.
                    // Pause Main at its subsequent real admission lookup, before any document commit.
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        mainHeld.countDown()
                        check(releaseMain.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    check(mainHeld.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    admissionEntered.complete(Unit)
                }
            }
            coroutineScope {
                val completing = async(Dispatchers.Main.immediate) { runCatching { routes.completeVerifiedPage() } }
                try {
                    withTimeout(30_000) { admissionEntered.await() }
                    withContext(Dispatchers.IO) {
                        library.setSourceEnabled(book.identity.sourceId, false)
                        library.setSourceEnabled(book.identity.sourceId, true)
                        val policy = requireNotNull(library.sourceRemotePolicy(book.identity.sourceId))
                        assertTrue(policy.sourceEnabled)
                        assertEquals(initialPolicy.sourceEnabledRevision + 2, policy.sourceEnabledRevision)
                    }
                    releaseMain.countDown()
                    val completed = withTimeout(30_000) { completing.await() }
                    assertTrue("Retired read authority must finish the browser return, not strand its leaving state: ${completed.exceptionOrNull()}",
                        completed.isSuccess)
                    withContext(Dispatchers.Main.immediate) {
                        assertEquals(generation + 1, flow.mediaOwnerGeneration)
                        assertEquals(Routes.Reader, navigation.currentDestination?.route)
                        assertNull(state.get<Long>(VerifiedChapterResultSequenceKey))
                        assertEquals(pkg.packageSha256, state.get<String>(NativeReadSessionOnlyKey))
                        val owner = requireNotNull(reader)
                        owner.requireExplicitRead()
                        assertFalse(owner.loading)
                        assertNull(owner.document)
                        assertNull(owner.restoredLocator)
                        assertEquals(SourceErrorCode.EXTENSION_CANCELLED, owner.failure?.code)
                        assertEquals(directory.chapters, owner.chapters)
                        assertEquals(directory, (flow.directoryState as SourceBookState.Content).value)
                        assertNull(flow.consumeVerifiedChapterLoad())
                        assertTrue(flow.cachedChapterIds(book.identity, directory.chapters.map { it.chapterId }).isEmpty())
                    }
                    assertEquals("Rejected completion cannot issue a native chapter request", 0, Phase2SourceGateway.chapterRequestCount())
                    assertNull(library.progress(book.identity))
                    assertTrue(library.readerHistoryEntries().isEmpty())
                } finally {
                    releaseMain.countDown()
                    queryObserver = null
                    completing.cancelAndJoin()
                }
            }
        } finally {
            releaseMain.countDown()
            queryObserver = null
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                reader?.dispose(); covers.clear(); viewModels.clear(); flow.close()
            }
        }
    }

    @Test
    fun verified_reader_bookmark_publication_rejects_source_enable_aba_with_actionable_recovery() = runBlocking {
        val pkg = withContext(Dispatchers.Main.immediate) { installFixture() }
        val book = summary(pkg.manifest.sourceId.value, "1234", "Pending verified Reader publication")
        val flow = withContext(Dispatchers.Main.immediate) {
            controller().also { it.open(pkg); it.prepareBook(book) }
        }
        val viewModels = androidx.lifecycle.ViewModelStore()
        val covers = SourceCoverCache(context)
        val navigation = withContext(Dispatchers.Main.immediate) {
            NavHostController(context).apply {
                setViewModelStore(viewModels)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Library) {
                    composable(Routes.Library) {}; composable(Routes.Detail) {}; composable(Routes.Reader) {}
                    composable(Routes.VerifiedChapterPage) {}
                }
            }
        }
        val routes = SourceRouteOwner(fixtureInstaller, flow, covers, navigation, {}, library, {})
        val mainHeld = java.util.concurrent.CountDownLatch(1)
        val releaseMain = java.util.concurrent.CountDownLatch(1)
        val bookmarkEntered = CompletableDeferred<Unit>()
        val paused = AtomicBoolean()
        var owner: SourceReaderRouteOwner? = null
        try {
            Phase2SourceGateway.resetOperationCounts()
            val readerState = withContext(Dispatchers.Main.immediate) {
                val chapters = (flow.requestDirectory(book) as SourceBookState.Content).value.chapters
                assertEquals(listOf("10001", "10002"), chapters.map { it.chapterId })
                flow.prepareChapter(chapters.first())
                assertTrue(routes.openReader(pkg, book, chapters.first(), offlineOnly = false))
                requireNotNull(navigation.currentBackStackEntry).savedStateHandle
            }
            val bookmark = withContext(Dispatchers.Main.immediate) {
                val reader = SourceReaderRouteOwner(flow, readerState).also { owner = it }
                reader.restore(pkg); reader.load()
                assertEquals("10001", reader.document?.identity?.contentId)
                val target = ReaderLocator(DocumentIdentity(book.identity, "10002"), chapterProgress = 0.0,
                    capturedAt = SOURCE_FLOW_TEST_TIME).also { assertTrue(flow.toggleBookmark(it)) }
                library.setSourceEnabled(book.identity.sourceId, false)
                flow.sourceOptionsChanged(book.identity.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                reader.selectBookmark(target)
                assertEquals(SourceErrorCode.EXTENSION_CANCELLED, reader.failure?.code)
                assertEquals("10001", reader.document?.identity?.contentId)
                assertEquals(target.bookmarkPositionKey(), readerState.get<String>("reader-pending-bookmark-position"))
                library.setSourceEnabled(book.identity.sourceId, true)
                flow.sourceOptionsChanged(book.identity.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                // Dismissing the earlier failure must not discard the requested bookmark or supply
                // a stale error that masks a later rejected verified-result publication.
                reader.dismissFailure()
                navigation.navigate(Routes.VerifiedChapterPage)
                target
            }
            val html = withContext(Dispatchers.IO) {
                context.assets.open("chapter-2.html").bufferedReader().use { it.readText() }
            }
            withContext(Dispatchers.Main.immediate) {
                val chapter = requireNotNull(flow.selectedChapter)
                val accepted = routes.useChapterVerifiedPage(CapturedVerifiedPage(chapter.url, chapter.url, html), chapter)
                assertTrue("The actual installed SDK must accept the exact verified chapter", accepted.accepted)
                assertNull("Parsing alone cannot publish a Reader result", readerState.get<Long>(VerifiedChapterResultSequenceKey))
                assertNull(flow.consumeVerifiedChapterLoad())
                routes.completeVerifiedPage()
                assertEquals(Routes.Reader, navigation.currentDestination?.route)
                assertEquals(1L, readerState.get<Long>(VerifiedChapterResultSequenceKey))
                requireNotNull(owner).restore(pkg)
                assertTrue(requireNotNull(owner).sourceReady)
                assertNull(requireNotNull(owner).failure)
            }
            val initialPolicy = requireNotNull(library.sourceRemotePolicy(book.identity.sourceId))
            queryObserver = { sql ->
                if (sql.startsWith("SELECT", ignoreCase = true) &&
                    sql.contains("FROM reader_bookmarks", ignoreCase = true) && paused.compareAndSet(false, true)) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        mainHeld.countDown()
                        check(releaseMain.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    check(mainHeld.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    bookmarkEntered.complete(Unit)
                }
            }
            coroutineScope {
                val accepting = async(Dispatchers.Main.immediate) {
                    runCatching { requireNotNull(owner).acceptVerifiedChapterResult() }
                }
                try {
                    withTimeout(30_000) { bookmarkEntered.await() }
                    withContext(Dispatchers.IO) {
                        library.setSourceEnabled(book.identity.sourceId, false)
                        library.setSourceEnabled(book.identity.sourceId, true)
                        val current = requireNotNull(library.sourceRemotePolicy(book.identity.sourceId))
                        assertTrue(current.sourceEnabled)
                        assertEquals(initialPolicy.sourceEnabledRevision + 2, current.sourceEnabledRevision)
                    }
                    releaseMain.countDown()
                    assertTrue("The verified result must retain and reject its original online authority",
                        withTimeout(30_000) { accepting.await() }.exceptionOrNull() is CancellationException)
                    withContext(Dispatchers.Main.immediate) {
                        val reader = requireNotNull(owner)
                        assertEquals(pkg, flow.operationPackage)
                        assertTrue(reader.sourceReady)
                        assertNull("Retired verified content cannot mount after bookmark IO", reader.document)
                        assertNull(reader.restoredLocator)
                        assertFalse(reader.loading)
                        assertNull("The rejected verified result was consumed exactly once", flow.consumeVerifiedChapterLoad())
                        assertEquals(bookmark.bookmarkPositionKey(), readerState.get<String>("reader-pending-bookmark-position"))
                    }
                    assertEquals("Verified acceptance and rejection must not replay an ordinary chapter request", 1,
                        Phase2SourceGateway.chapterRequestCount())
                    assertNull(library.progress(book.identity))
                    assertTrue(library.readerHistoryEntries().isEmpty())
                    assertEquals(listOf(bookmark), library.bookmarks(book.identity))
                    withContext(Dispatchers.Main.immediate) {
                        assertNotNull("A still-current rejected verified Reader read must expose Retry/cache recovery",
                            requireNotNull(owner).failure)
                    }
                } finally {
                    releaseMain.countDown()
                    accepting.cancelAndJoin()
                }
            }
        } finally {
            releaseMain.countDown()
            queryObserver = null
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                owner?.dispose(); covers.clear(); viewModels.clear(); flow.close()
            }
        }
    }

    @Test
    fun ordinary_download_serializes_source_opt_out_through_queued_actual_file_commit() = runBlocking {
        val pkg = withContext(Dispatchers.Main.immediate) { installFixture() }
        val book = summary(pkg.manifest.sourceId.value, "queued-commit", "Queued durable chapter")
        val chapter = SourceChapter("queued-1", "Queued chapter", "https://www.wenku8.net/novel/2/300/queued-1.htm")
        val document = readerDocument(book.identity.remoteBookId, chapter)
        val entered = CompletableDeferred<Unit>()
        val mainHeld = java.util.concurrent.CountDownLatch(1)
        val releaseMain = java.util.concurrent.CountDownLatch(1)
        val paused = AtomicBoolean()
        val chapterReturned = AtomicBoolean()
        val chapterReads = AtomicInteger()
        val atDisable = java.util.concurrent.atomic.AtomicReference<ReaderDocument?>()
        val authority = SourceGatewayFactory.durableOwner(context, pkg)
        val store = NormalizedSourceStore(context)
        val flow = withContext(Dispatchers.Main.immediate) {
            controller { FakeSession(chapterResult = { _, _ ->
                chapterReads.incrementAndGet(); chapterReturned.set(true); document
            }) }.also { it.open(pkg); it.prepareBook(book); it.prepareChapter(chapter) }
        }
        try {
            queryObserver = { sql ->
                if (chapterReturned.get() && sql.startsWith("SELECT", ignoreCase = true) &&
                    sql.contains("source_remote_policy", ignoreCase = true) && database.inTransaction() &&
                    paused.compareAndSet(false, true)) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        mainHeld.countDown()
                        check(releaseMain.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    check(mainHeld.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    entered.complete(Unit)
                }
                if (sql.startsWith("UPDATE source_remote_policy SET source_enabled", ignoreCase = true)) {
                    atDisable.set(store.readDocument(book.identity, chapter.chapterId, authority))
                }
            }
            coroutineScope {
                val download = async(Dispatchers.Main.immediate) { runCatching { flow.cacheChapter(book, chapter) } }
                withTimeout(30_000) { entered.await() }
                val setterEntered = CompletableDeferred<Unit>()
                val disabling = async(Dispatchers.IO) {
                    setterEntered.complete(Unit)
                    library.setSourceEnabled(book.identity.sourceId, false)
                }
                withTimeout(30_000) { setterEntered.await() }
                assertFalse("Option setter cannot cross the held actual-commit transaction", disabling.isCompleted)
                releaseMain.countDown()
                withTimeout(30_000) { disabling.await(); download.await() }
                assertEquals("Source opt-out must not linearize ahead of an already admitted queued file move", document, atDisable.get())
                assertEquals(document, withContext(Dispatchers.IO) { store.readDocument(book.identity, chapter.chapterId, authority) })
                withContext(Dispatchers.Main.immediate) {
                    flow.sourceOptionsChanged(book.identity.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                    library.setSourceEnabled(book.identity.sourceId, true)
                    flow.sourceOptionsChanged(book.identity.sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                }
                assertEquals("Re-enable does not replay the completed download", 1, chapterReads.get())
            }
        } finally {
            releaseMain.countDown(); queryObserver = null
            withContext(Dispatchers.Main.immediate) { flow.close() }
        }
    }

    @Test
    fun main_favorite_intent_capture_does_not_wait_for_pending_room_cache_publication() = runBlocking {
        withContext(Dispatchers.IO) {
            database.openHelper.writableDatabase.query("PRAGMA journal_mode").use { cursor ->
                check(cursor.moveToFirst())
                assertEquals("memory", cursor.getString(0))
            }
        }
        val pkg = withContext(Dispatchers.Main.immediate) { installFixture() }
        val sourceId = pkg.manifest.sourceId.value
        val policy = requireNotNull(fixtureInstaller.sourcePolicies[sourceId])
        assertTrue(policy.sourceEnabled)
        assertTrue(policy.favoritesPullEnabled)
        assertEquals(0L, policy.sourceEnabledRevision)
        assertEquals(0L, policy.favoritesPullRevision)
        val book = summary(sourceId, "favorite-capture-main", "Favorite capture while chapter commit is pending")
        val store = NormalizedSourceStore(context)
        val flow = withContext(Dispatchers.Main.immediate) {
            controller { FakeSession() }.also { it.open(pkg) }
        }
        try {
            for (prepare in listOf(false, true)) {
                val chapter = SourceChapter("favorite-capture-$prepare", "Unpublished chapter",
                    "https://www.wenku8.net/novel/2/300/favorite-capture-$prepare.htm")
                val document = readerDocument(book.identity.remoteBookId, chapter)
                val beforeMain = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val captureStarted = CompletableDeferred<Unit>()
                val optionReads = AtomicInteger()
                val publisher = async(Dispatchers.IO) {
                    store.writeAndVerifyDocument(book.identity, chapter.chapterId, document, null) { move ->
                        SourceGatewayFactory.withSourcePublication(context) {
                            library.withSourceEnabledRevision(sourceId, policy.sourceEnabledRevision) {
                                beforeMain.complete(Unit)
                                release.await()
                                withContext(Dispatchers.Main.immediate) {
                                    SourceGatewayFactory.withSourceCredentialPublication(context, move)
                                }
                            }
                        }
                    }
                }
                var capture: Deferred<Unit>? = null
                try {
                    withTimeout(30_000) { beforeMain.await() }
                    queryObserver = { sql ->
                        if (sql.startsWith("SELECT", ignoreCase = true) &&
                            sql.contains("FROM source_remote_policy", ignoreCase = true)) optionReads.incrementAndGet()
                    }
                    capture = async(Dispatchers.Main.immediate) {
                        captureStarted.complete(Unit)
                        // Exercise the actual entrypoint before native write-readiness checks. This
                        // fixture must never authorize or dispatch a native website mutation.
                        if (prepare) flow.modern.prepareFavoriteAction(pkg, book, true, policy)
                        else flow.modern.captureFavoriteAction(pkg, book, false, policy)
                        Unit
                    }
                    withTimeout(30_000) { captureStarted.await() }
                    val completedBeforePublisherRelease = withTimeoutOrNull(2_000) { requireNotNull(capture).await() }
                    // Keep the publisher at its IO barrier until cancellation has released Room.
                    // Posting its Main move first would strand Main on the broken implementation.
                    publisher.cancelAndJoin()
                    release.complete(Unit)
                    withTimeout(30_000) { requireNotNull(capture).await() }
                    assertTrue("Main ${if (prepare) "prepare" else "capture"} waited for Room; " +
                        "source-policy SELECTs observed after out-of-band release=${optionReads.get()}",
                        completedBeforePublisherRelease != null)
                    assertEquals("Synchronous intent capture must use its captured policy without a Room read", 0, optionReads.get())
                    assertNull(withContext(Dispatchers.IO) { store.readDocument(book.identity, chapter.chapterId) })
                } finally {
                    withContext(NonCancellable) {
                        publisher.cancelAndJoin()
                        release.complete(Unit)
                        queryObserver = null
                        capture?.cancelAndJoin()
                    }
                }
            }
        } finally { withContext(NonCancellable + Dispatchers.Main.immediate) { flow.close() } }
    }

    @Test
    fun unrelated_main_credential_read_does_not_wait_for_pending_cache_main_publication() = runBlocking {
        val pkg = withContext(Dispatchers.Main.immediate) { installFixture() }
        putCredential(pkg.manifest.sourceId.value)
        val expected = withContext(Dispatchers.IO) { SourceGatewayFactory.mediaCredentialRevision(context, pkg) }
        val book = summary(pkg.manifest.sourceId.value, "pending-main-credential", "Pending publication")
        val detail = SourceBookDetail(book, "Unpublished", emptyList(), "连载")
        val store = NormalizedSourceStore(context)
        val beforeMain = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val readerStarted = CompletableDeferred<Unit>()
        val publisher = async(Dispatchers.IO) {
            store.writeDetail(detail) { move ->
                SourceGatewayFactory.withSourcePublication(context) {
                    beforeMain.complete(Unit)
                    release.await()
                    withContext(Dispatchers.Main.immediate) {
                        SourceGatewayFactory.withSourceCredentialPublication(context, move)
                    }
                }
            }
        }
        var unrelated: Deferred<String>? = null
        try {
            withTimeout(30_000) { beforeMain.await() }
            unrelated = async(Dispatchers.Main.immediate) {
                readerStarted.complete(Unit)
                SourceGatewayFactory.mediaCredentialRevision(context, pkg)
            }
            withTimeout(30_000) { readerStarted.await() }
            val completedBeforePublisherRelease = withTimeoutOrNull(2_000) { requireNotNull(unrelated).await() }
            // Cancel the IO-held barrier before awaiting Main: even the old broken implementation
            // releases its permit out of band, so a red result cannot strand the device's Main thread.
            publisher.cancelAndJoin()
            release.complete(Unit)
            assertEquals(expected, withTimeout(30_000) { requireNotNull(unrelated).await() })
            assertTrue("An unrelated Main credential read must finish while cache publication is pending",
                completedBeforePublisherRelease != null)
            assertNull(withContext(Dispatchers.IO) { store.readDetail(book.identity) })
        } finally {
            release.complete(Unit)
            publisher.cancelAndJoin()
            unrelated?.cancelAndJoin()
        }
    }

    @Test
    fun ordinary_detail_refresh_and_download_complete_together_with_single_connection_publication() = runBlocking {
        // This fixture is an in-memory, non-WAL database; this is not an all-device journal-mode claim.
        withContext(Dispatchers.IO) {
            database.openHelper.writableDatabase.query("PRAGMA journal_mode").use { cursor ->
                check(cursor.moveToFirst())
                assertEquals("memory", cursor.getString(0))
            }
        }
        val pkg = withContext(Dispatchers.Main.immediate) { installFixture() }
        val book = summary(pkg.manifest.sourceId.value, "mixed-publication", "Original metadata")
        val chapter = SourceChapter("mixed-1", "Downloaded chapter", "https://www.wenku8.net/novel/2/300/mixed-1.htm")
        val document = readerDocument(book.identity.remoteBookId, chapter)
        val mounted = org.tsuyomi.reader.engine.ReaderDocumentSession(
            document, initialLocator = null, initialPresentation = org.tsuyomi.reader.engine.ReaderPresentation.SCROLL,
        ).navigateToBlock(blockIndex = 0, characterOffset = 3).locator
        assertEquals(LocatorPrecision.EXACT, mounted.precision)
        val refreshed = SourceBookDetail(book.copy(title = "Refreshed metadata"), "Refreshed description", listOf("refreshed"), "连载")
        val detailReads = AtomicInteger()
        val chapterReads = AtomicInteger()
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        val refreshReturned = CompletableDeferred<Unit>()
        val chapterEntered = CompletableDeferred<Unit>()
        val releaseChapter = CompletableDeferred<Unit>()
        val chapterReturned = AtomicBoolean()
        val publicationEntered = CompletableDeferred<Unit>()
        val releasePublication = java.util.concurrent.CountDownLatch(1)
        val paused = AtomicBoolean()
        val flow = withContext(Dispatchers.Main.immediate) {
            controller { FakeSession(
                detail = {
                    if (detailReads.incrementAndGet() == 1) SourceBookDetail(book, "Original", emptyList(), "连载")
                    else {
                        refreshEntered.complete(Unit); releaseRefresh.await(); refreshReturned.complete(Unit)
                        refreshed
                    }
                },
                directoryResult = { SourceDirectory(book.identity, listOf(chapter)) },
                chapterResult = { _, _ ->
                    chapterReads.incrementAndGet(); chapterEntered.complete(Unit); releaseChapter.await()
                    chapterReturned.set(true); document
                },
            ) }.also { it.open(pkg); it.prepareBook(book) }
        }
        val sourceId = book.identity.sourceId
        putCredential(sourceId)
        val browser = VerifiedBrowserSessionStore(context)
        val durableOwner = SourceGatewayFactory.durableOwner(context, pkg)
        val partition = SourceCredentialPartition(sourceId, HttpsOrigin("https://www.wenku8.net"))
        val credentialRevision = requireNotNull(browser.getSnapshot(partition)).storageRevision
        val runtime = UpdateSourceRuntime(context, library)
        val updateAuthority = requireNotNull(runtime.current(sourceId).read)
        val candidate = UpdateCandidate(book.identity, book.title, readAuthority = updateAuthority)
        val updates = RoomUpdateStore(database, runtime)
        val now = System.currentTimeMillis()
        val availability = requireNotNull(library.sourceAvailability(sourceId))
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        val version = requireNotNull(availability.verifiedVersion)
        library.addToLibrary(LibraryBook(book.identity, book.title, Instant.EPOCH, Instant.EPOCH))
        val updateSession = requireNotNull(updates.startSession("mixed-cache-update", "manual", listOf(candidate), now, now + 60_000))
        val updatePublication = UpdatePublicationLease(book.identity, version, pkg.packageSha256, availability.generation,
            policy.capabilitySetFingerprint, updateAuthority, runtime::publish) {
            browser.getSnapshot(partition)?.storageRevision == credentialRevision
        }
        val updateResult = SourceUpdateProbeResult(book.identity, version, pkg.packageSha256, now,
            SourceUpdateOutcome.UNCHANGED, previousAnchor = null, anchor = "update-check-v2.1." + "b".repeat(64),
            chapters = listOf(SourceUpdateChapter(chapter.chapterId, chapter.title)), newChapterIds = emptyList(),
            lastUpdatedDate = null, reason = null)
        val owner = withContext(Dispatchers.Main.immediate) {
            SourceDetailRouteOwner(flow, SavedStateHandle()) {}.also {
                it.loadAll(); flow.prepareChapter(chapter)
                it.execute(SourceDetailRouteOwner.Command.CACHE_DETAIL.name)
                it.handleCacheAction(DetailCacheAction.Toggle(chapter.chapterId))
            }
        }
        try {
            queryObserver = { sql ->
                if (chapterReturned.get() && sql.startsWith("SELECT", ignoreCase = true) &&
                    sql.contains("source_remote_policy", ignoreCase = true) && database.inTransaction() &&
                    paused.compareAndSet(false, true)) {
                    publicationEntered.complete(Unit)
                    check(releasePublication.await(30, java.util.concurrent.TimeUnit.SECONDS))
                }
            }
            coroutineScope {
                val download = async(Dispatchers.Main.immediate) { owner.handleCacheAction(DetailCacheAction.Start) }
                withTimeout(30_000) { chapterEntered.await() }
                // Working Detail disables its own refresh command. An independent metadata read
                // can still compete for the same Room and credential publication boundaries.
                val refresh = async(Dispatchers.Main.immediate) { flow.requestDetail(book, refreshMetadata = true) }
                withTimeout(30_000) { refreshEntered.await() }
                releaseChapter.complete(Unit)
                withTimeout(30_000) { publicationEntered.await() }
                val progressEntered = CompletableDeferred<Unit>()
                val progressMainAdmissions = AtomicInteger()
                val progress = async(Dispatchers.IO) {
                    val generation = flow.selectionGeneration
                    progressEntered.complete(Unit)
                    flow.saveForumObservation(mounted, firstVisit = true, beforeSave = {
                        // The real route checks Main-owned engine/authority once before Room.
                        withContext(Dispatchers.Main.immediate) {
                            if (flow.selectedBook?.identity != book.identity || flow.selectedChapter != chapter ||
                                browser.getSnapshot(partition)?.storageRevision != credentialRevision)
                                throw CancellationException("Mounted source observation retired")
                            progressMainAdmissions.incrementAndGet()
                        }
                    }) {
                        assertFalse("Room admission must never hop to Main", android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
                        if (flow.selectionGeneration != generation) throw CancellationException("Mounted source observation retired")
                    }
                }
                withTimeout(30_000) { progressEntered.await() }
                val updateStarted = CompletableDeferred<Unit>()
                val update = async(Dispatchers.IO) {
                    updateStarted.complete(Unit)
                    updates.recordProbe(updateSession, candidate, updateResult, now, updatePublication)
                }
                withTimeout(30_000) { updateStarted.await() }
                releaseRefresh.complete(Unit)
                withTimeout(30_000) { refreshReturned.await() }
                withContext(Dispatchers.Main.immediate) { assertTrue(owner.cacheState.working) }
                releasePublication.countDown()
                withTimeout(30_000) { download.await(); refresh.await(); assertTrue(update.await()); assertTrue(progress.await()) }
                assertEquals("Progress authority must be checked on Main exactly once", 1, progressMainAdmissions.get())
                withContext(Dispatchers.Main.immediate) {
                    assertEquals(refreshed, (refresh.await() as SourceBookState.Content).value)
                    assertEquals(DetailChapterCachePhase.CACHED, owner.cacheState.chapters[chapter.chapterId])
                    assertEquals(book.identity, flow.selectedBook?.identity)
                    assertEquals(chapter, flow.selectedChapter)
                    assertEquals(mounted, flow.selectedReadingProgress?.locator)
                }
                withContext(Dispatchers.IO) {
                    val retained = NormalizedSourceStore(context)
                    assertEquals(refreshed, retained.readDetail(book.identity, durableOwner))
                    assertEquals(document, retained.readDocument(book.identity, chapter.chapterId, durableOwner))
                }
                assertEquals(2, detailReads.get()); assertEquals(1, chapterReads.get())
                assertEquals(updateResult.anchor, updates.previousAnchor(candidate))
                assertEquals(credentialRevision, browser.getSnapshot(partition)?.storageRevision)
                assertEquals(mounted, library.progress(book.identity)?.locator)
            }
        } finally {
            releasePublication.countDown(); releaseChapter.complete(Unit); releaseRefresh.complete(Unit); queryObserver = null
            withContext(Dispatchers.Main.immediate) { owner.dispose(); flow.close() }
        }
    }

    @Test
    fun persisted_locator_rehydrates_exact_book_chapter_and_directory() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "resume-book", "恢复测试")
        val first = SourceChapter("resume-1", "第一章", "https://www.wenku8.net/novel/2/300/resume-1.htm")
        val second = SourceChapter("resume-2", "第二章", "https://www.wenku8.net/novel/2/300/resume-2.htm")
        val detail = SourceBookDetail(book, "简介", emptyList(), "连载")
        val directory = SourceDirectory(book.identity, listOf(first, second))
        val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
        NormalizedSourceStore(context).apply {
            writeDetail(detail, authority)
            writeDirectory(directory, authority)
            writeDocument(book.identity, readerDocument(book.identity.remoteBookId, second), authority)
        }
        val capturedAt = Instant.parse("2026-08-31T12:00:00Z")
        library.addToLibrary(
            LibraryBook(
                identity = book.identity,
                title = book.title,
                author = book.author,
                coverUrl = book.coverUrl,
                canonicalUrl = book.canonicalUrl,
                addedAt = capturedAt,
                metadataUpdatedAt = capturedAt,
            ),
        )
        library.saveProgress(
            ReadingProgress(
                identity = book.identity,
                locator = ReaderLocator(
                    document = DocumentIdentity(book.identity, second.chapterId),
                    blockId = "p-resume-2",
                    characterOffset = 7,
                    chapterProgress = 0.4,
                    capturedAt = capturedAt,
                ),
            ),
        )
        val entry = library.libraryEntries().single { it.book.identity == book.identity }

        controller { FakeSession() }.use { flow ->
            flow.open(packageInfo)
            assertTrue(flow.prepareResume(entry))
            assertEquals(book.identity, flow.selectedBook?.identity)
            assertEquals(second, flow.selectedChapter)
            assertEquals(directory, (flow.directoryState as SourceBookState.Content).value)
            val prepared = requireNotNull(flow.consumePreparedResumeLoad())
            assertEquals(second.chapterId, prepared.document?.identity?.contentId)
            assertEquals(7, prepared.restoredLocator?.characterOffset)
        }
    }

    @Test
    fun cached_continue_can_recover_media_and_prefetch_unlike_explicit_offline() = runBlocking(Dispatchers.Main) {
        val pkg = installFixture().also { fixtureInstaller.restoreInstalled() }
        val book = summary(pkg.manifest.sourceId.value, "cached-continue-mode", "Cached Continue")
        val target = SourceChapter("cached", "Cached chapter", "https://www.wenku8.net/novel/2/200/cached.htm")
        val next = SourceChapter("uncached", "Uncached next chapter", "https://www.wenku8.net/novel/2/200/uncached.htm")
        val image = ReaderBlock.Image("missing-image", ReaderResourceRef.RemoteHttps("https://www.wenku8.net/image/continue.jpg"),
            altText = "Missing cached image", width = 100, height = 100)
        val baseDocument = readerDocument(book.identity.remoteBookId, target)
        val document = baseDocument.copy(blocks = baseDocument.blocks + image)
        val locator = ReaderLocator(document.identity, "p-${target.chapterId}", characterOffset = 2, capturedAt = Instant.EPOCH)
        withContext(Dispatchers.IO) {
            val authority = SourceGatewayFactory.durableOwner(context, pkg)
            NormalizedSourceStore(context).writeDocument(book.identity, document, authority)
        }
        library.addToLibrary(LibraryBook(book.identity, book.title, Instant.EPOCH, Instant.EPOCH,
            author = book.author, canonicalUrl = book.canonicalUrl))
        library.saveProgress(ReadingProgress(book.identity, locator))
        library.addBookmarks(book.identity, listOf(locator))
        library.recordReaderVisit(book.identity, Instant.EPOCH)
        val entry = requireNotNull(library.readerHistoryEntry(book.identity))

        // Check the explicit disk-only path first, before any online media or adjacent request.
        for (explicitOffline in listOf(true, false)) {
            val chapterRequests = mutableListOf<SourceChapter>()
            val directoryEntered = CompletableDeferred<Unit>()
            val releaseDirectory = CompletableDeferred<Unit>()
            var observedImages = 0
            var offlineImageReads = 0
            val repository = object : CoverRepository {
                override suspend fun cacheForOffline(request: CoverRequest, commit: suspend (suspend () -> Unit) -> Unit) =
                    error("A Reader open must not start a download")
                override suspend fun readOffline(request: CoverRequest, admission: () -> Unit): CoverUiState.Ready? {
                    admission()
                    offlineImageReads++
                    return null
                }
                override fun cached(request: CoverRequest): CoverUiState.Ready? = null
                override fun observe(request: CoverRequest): Flow<CoverUiState> = flow {
                    assertEquals(target.url, request.referrerUrl)
                    observedImages++
                    emit(CoverUiState.Ready(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)))
                }
            }
            val covers = SourceCoverCache(context, library = library)
            val models = ViewModelStore()
            val nav = NavHostController(context).apply {
                setViewModelStore(models)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = Routes.Library) {
                    composable(Routes.Library) {}; composable(Routes.Reader) {}
                }
            }
            controller {
                FakeSession(directoryResult = {
                    directoryEntered.complete(Unit)
                    releaseDirectory.await()
                    SourceDirectory(book.identity, listOf(target, next))
                }, chapterResult = { chapter, remoteBookId ->
                    chapterRequests += chapter
                    readerDocument(remoteBookId, chapter)
                })
            }.use { flow ->
                try {
                    val routes = SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {})
                    if (!explicitOffline) {
                        suspend fun rejected(change: (SavedStateHandle) -> Unit) {
                            assertTrue(routes.resumeReading(entry))
                            assertEquals(Routes.Reader, nav.currentDestination?.route)
                            val saved = requireNotNull(nav.currentBackStackEntry).savedStateHandle
                            change(saved)
                            val rejected = SourceReaderRouteOwner(flow, saved)
                            try {
                                assertFalse(rejected.sourceReady)
                                assertNull(rejected.document)
                                assertNull(rejected.initialPresentation)
                            } finally { rejected.dispose() }
                            assertTrue(nav.popBackStack())
                        }
                        rejected { it[ReaderNavigationSessionKey] = "previous-process" }
                        rejected { it[ReaderSelectionIdKey] = "other-selection" }
                        rejected { it[NativeReadRenewalRetryKey] = 1L }
                        rejected { flow.modern.retire() }
                    }
                    var enteredReader: SourceReaderRouteOwner? = null
                    nav.addOnDestinationChangedListener { controller, destination, _ ->
                        if (destination.route == Routes.Reader) {
                            val saved = requireNotNull(controller.currentBackStackEntry).savedStateHandle
                            assertEquals(book.identity.sourceId, saved.get<String>(ReaderSourceIdKey))
                            enteredReader = SourceReaderRouteOwner(flow, saved)
                        }
                    }
                    if (explicitOffline) {
                        flow.open(pkg)
                        flow.prepareBook(book)
                        flow.prepareChapter(target)
                        assertTrue(routes.openReader(pkg, book, target, offlineOnly = true))
                    } else assertTrue(routes.resumeReading(entry))
                    assertEquals(Routes.Reader, nav.currentDestination?.route)
                    val state = requireNotNull(nav.currentBackStackEntry).savedStateHandle
                    val reader = requireNotNull(enteredReader)
                    try {
                        if (!explicitOffline) {
                            assertEquals("Prepared body must be available as soon as the Reader is entered", document, reader.document)
                            assertEquals(locator, reader.restoredLocator)
                            assertTrue("The first composition must already admit this body", reader.sourceReady)
                            assertFalse(reader.loading)
                            assertEquals(listOf(target.chapterId), reader.chapters.map { it.chapterId })
                            val presentation = requireNotNull(reader.initialPresentation)
                            assertSame(fixtureInstaller.trustedInstalledPackage(book.identity.sourceId), presentation.packageInfo)
                            assertEquals(listOf(locator), presentation.bookmarks)
                            assertNull(flow.consumePreparedResumeLoad(state))
                        } else {
                            assertFalse(reader.sourceReady)
                            assertNull(reader.initialPresentation)
                            reader.restore(pkg)
                        }
                        withTimeout(10_000) {
                            if (explicitOffline) assertTrue(reader.sourceReady)
                            if (reader.document == null) reader.load()
                            assertEquals(document, reader.document)
                            assertEquals(locator, reader.restoredLocator)
                            assertTrue("Opening the cached target must not ask for its body", chapterRequests.isEmpty())
                            if (explicitOffline) {
                                assertFalse("Explicit offline must not hydrate on the network", directoryEntered.isCompleted)
                            } else coroutineScope {
                                val hydration = async { reader.hydratePreparedDirectory() }
                                try {
                                    directoryEntered.await()
                                    assertEquals(document, reader.document)
                                    assertEquals(locator, reader.restoredLocator)
                                    assertFalse(reader.loading)
                                    assertEquals(listOf(target.chapterId), reader.chapters.map { it.chapterId })
                                } finally { releaseDirectory.complete(Unit) }
                                hydration.await()
                                assertEquals(listOf(target, next), reader.chapters)
                                assertEquals(locator, reader.restoredLocator)
                            }
                            coroutineScope {
                                reader.loadImage(image, repository, pkg.packageSha256, "fixture-credential", this)
                                reader.preloadAdjacent(this, true, repository, pkg.packageSha256, "fixture-credential", settleDelayMillis = 0L)
                            }
                        }
                        val evidence = "explicitOffline=$explicitOffline savedOffline=${state.get<Boolean>(ReaderOfflineKey)} " +
                            "onlineImageObservations=$observedImages offlineImageReads=$offlineImageReads " +
                            "chapterReads=${chapterRequests.map { it.chapterId }}"
                        Log.i("N1bReaderFixture", evidence)
                        assertEquals(evidence, explicitOffline, state.get<Boolean>(ReaderOfflineKey))
                        assertEquals(evidence, if (explicitOffline) 0 else 1, observedImages)
                        assertEquals(evidence, if (explicitOffline) 1 else 0, offlineImageReads)
                        assertEquals(evidence, if (explicitOffline) emptyList<SourceChapter>() else listOf(next), chapterRequests)
                        val imageState = reader.imageStates[image.blockId]
                        assertTrue(evidence, if (explicitOffline) imageState is CoverUiState.Failed else imageState is CoverUiState.Ready)
                        assertEquals("Prefetch must not navigate away from the cached chapter", target.chapterId, reader.currentChapter?.chapterId)
                    } finally {
                        reader.dispose()
                    }
                } finally {
                    releaseDirectory.complete(Unit)
                    covers.clear()
                    models.clear()
                }
            }
        }
    }

    private fun readerDocument(remoteBookId: String, chapter: SourceChapter) = ReaderDocument(
        identity = DocumentIdentity(BookIdentity.Remote(SOURCE_FLOW_TEST_SOURCE_ID, remoteBookId), chapter.chapterId),
        title = chapter.title,
        blocks = listOf(ReaderBlock.Paragraph("p-${chapter.chapterId}", "${chapter.title}正文")),
    )

    @Test
    fun supportedTargetReadFailureRetainsValidatedSnapshotAndCanRetry() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val oldBook = summary(sourceId, "remote-old", "旧网站收藏").copy(remoteTargetId = "old-target")
        val newBook = summary(sourceId, "remote-new", "新网站收藏").copy(remoteTargetId = "new-target")
        val oldTarget = RemoteTarget("old-target", "旧分类", null, "folder")
        val newTarget = RemoteTarget("new-target", "新分类", null, "folder")
        var failTargets = false
        var currentBook = oldBook
        var currentTarget = oldTarget
        controller {
            FakeSession(
                listRemote = { RemoteLibraryPage(listOf(currentBook), null, true) },
                targetsResult = {
                    if (failTargets) {
                        throw SourceException(
                            SourceErrorCode.NETWORK_OFFLINE,
                            SourceDiagnostic("targets-offline", "remote-targets", "targets-offline"),
                        )
                    }
                    RemoteLibraryTargetsResult(sourceId, listOf(currentTarget))
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            val owner = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, SavedStateHandle())
            owner.refresh()
            owner.toggleSelection(oldBook)
            val validatedMirror = requireNotNull(flow.remoteMirrorSnapshot(packageInfo))

            failTargets = true
            currentBook = newBook
            currentTarget = newTarget
            owner.refresh()

            assertEquals(RemoteLibraryRouteStatus.Failure("targets-offline"), owner.status)
            assertEquals(listOf(oldBook), owner.books)
            assertEquals(listOf(oldTarget), owner.targets)
            assertEquals(setOf(remoteLibrarySelectionId(oldBook)), owner.selectedIds)
            assertEquals(validatedMirror, flow.remoteMirrorSnapshot(packageInfo))

            failTargets = false
            owner.refresh()

            assertEquals(RemoteLibraryRouteStatus.Content, owner.status)
            assertEquals(listOf(newBook), owner.books)
            assertEquals(listOf(newTarget), owner.targets)
            assertTrue(owner.selectedIds.isEmpty())
            assertEquals(newBook.identity, flow.remoteMirrorSnapshot(packageInfo)?.books?.single()?.book?.identity)
        }
    }

    @Test
    fun targetReadAfterLoginReopenCannotReplaceRouteOrMirror() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val retained = summary(sourceId, "retained", "登录前有效快照").copy(remoteTargetId = "retained-target")
        val changed = summary(sourceId, "changed", "重开后的替代数据").copy(remoteTargetId = "changed-target")
        val target = RemoteTarget("retained-target", "有效分类", null, "folder")
        val targetReadStarted = CompletableDeferred<Unit>()
        val releaseTargetRead = CompletableDeferred<Unit>()
        var firstTargetReads = 0
        var reopenedTargetReads = 0
        var opens = 0
        val firstSession = FakeSession(
            listRemote = { RemoteLibraryPage(listOf(if (firstTargetReads < 1) retained else changed), null, true) },
            targetsResult = {
                firstTargetReads++
                if (firstTargetReads == 2) {
                    targetReadStarted.complete(Unit)
                    releaseTargetRead.await()
                }
                RemoteLibraryTargetsResult(sourceId, listOf(target))
            },
        )
        val reopenedSession = FakeSession(
            targetsResult = {
                reopenedTargetReads++
                RemoteLibraryTargetsResult(sourceId, listOf(RemoteTarget("replacement", "替代分类", null, "folder")))
            },
        )
        val controller = controller { if (opens++ == 0) firstSession else reopenedSession }
        try {
            controller.open(packageInfo)
            val owner = SourceRemoteLibraryRouteOwner(controller, { packageInfo }, SavedStateHandle())
            owner.refresh()
            owner.toggleSelection(retained)
            val validatedMirror = requireNotNull(controller.remoteMirrorSnapshot(packageInfo))

            val refresh = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { owner.refresh() }
            withTimeout(5_000) { targetReadStarted.await() }
            controller.sourceBecameUnavailable()
            controller.open(packageInfo)
            releaseTargetRead.complete(Unit)
            refresh.await()

            assertEquals(RemoteLibraryRouteStatus.Failure("source-changed"), owner.status)
            assertEquals(listOf(retained), owner.books)
            assertEquals(listOf(target), owner.targets)
            assertEquals(setOf(remoteLibrarySelectionId(retained)), owner.selectedIds)
            assertEquals(validatedMirror, controller.remoteMirrorSnapshot(packageInfo))
            assertEquals(0, reopenedTargetReads)
        } finally {
            releaseTargetRead.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun overlappingRefreshesCannotAdmitOlderRouteStateLast() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val first = summary(sourceId, "first-refresh", "较早刷新")
        val second = summary(sourceId, "second-refresh", "较新刷新")
        val firstReadStarted = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        var reads = 0
        val session = FakeSession(
            listRemote = {
                when (++reads) {
                    1 -> {
                        firstReadStarted.complete(Unit)
                        releaseFirstRead.await()
                        RemoteLibraryPage(listOf(first), null, true)
                    }
                    else -> RemoteLibraryPage(listOf(second), null, true)
                }
            },
            targetsResult = { RemoteLibraryTargetsResult(sourceId, emptyList()) },
        )
        controller { session }.use { flow ->
            flow.open(packageInfo)
            val owner = SourceRemoteLibraryRouteOwner(flow, { packageInfo }, SavedStateHandle())
            val older = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { owner.refresh() }
            withTimeout(5_000) { firstReadStarted.await() }
            val newer = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { owner.refresh() }
            releaseFirstRead.complete(Unit)
            older.await()
            newer.await()

            assertEquals(1, reads)
            assertEquals(RemoteLibraryRouteStatus.Content, owner.status)
            assertEquals(listOf(first), owner.books)
            assertEquals(first.identity, flow.remoteMirrorSnapshot(packageInfo)?.books?.single()?.book?.identity)
            owner.refresh()
            assertEquals(2, reads)
            assertEquals(RemoteLibraryRouteStatus.Content, owner.status)
            assertEquals(listOf(second), owner.books)
            assertEquals(second.identity, flow.remoteMirrorSnapshot(packageInfo)?.books?.single()?.book?.identity)
        }
    }

    @Test
    fun consumed_disk_cached_prefetch_never_mints_new_acquisition_proof_and_turn_delay_tracks_direction() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(packageInfo.manifest.sourceId.value, "prefetch-acq-book", "Prefetch Acq Book")
        val ch1 = SourceChapter("c1", "Chapter 1", "https://www.wenku8.net/book/prefetch-acq/1")
        val ch2 = SourceChapter("c2", "Chapter 2", "https://www.wenku8.net/book/prefetch-acq/2")
        val ch3 = SourceChapter("c3", "Chapter 3", "https://www.wenku8.net/book/prefetch-acq/3")
        val directory = SourceDirectory(book.identity, listOf(ch1, ch2, ch3))
        val doc1 = ReaderDocument(DocumentIdentity(book.identity, ch1.chapterId), ch1.title,
            listOf(ReaderBlock.Paragraph("p1", "Body 1")))
        val doc2 = ReaderDocument(DocumentIdentity(book.identity, ch2.chapterId), ch2.title,
            listOf(ReaderBlock.Paragraph("p2", "Body 2")))
        val doc3 = ReaderDocument(DocumentIdentity(book.identity, ch3.chapterId), ch3.title,
            listOf(ReaderBlock.Paragraph("p3", "Body 3")))
        val store = NormalizedSourceStore(context)
        val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
        // Seed ch2 as raw normalized document WITHOUT a ChapterAcquisition proof.
        store.writeDocument(book.identity, doc2, authority)
        val acquisition = NormalizedSourceStore.ChapterAcquisition(packageInfo.packageSha256, ch2)
        assertNull(withContext(Dispatchers.IO) { store.readAcquiredDocument(book.identity, authority, acquisition) })

        controller { FakeSession(
            directoryResult = { directory },
            chapterResult = { ch, _ ->
                when (ch.chapterId) {
                    ch1.chapterId -> doc1
                    ch2.chapterId -> doc2
                    else -> doc3
                }
            },
        ) }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(ch1)
            val owner = SourceReaderRouteOwner(flow, SavedStateHandle())
            owner.load()
            assertEquals(doc1, owner.document)
            assertEquals(150L, owner.defaultPreloadDelayMillis())

            // Consuming a disk-cached prefetch must NOT forge a ChapterAcquisition proof over old cached bytes.
            val prefetched2 = requireNotNull(flow.prefetchChapter(book, ch2) { true })
            val consumed2 = flow.requestChapter(book, ch2, prefetchedLoad = prefetched2)
            assertEquals(doc2, consumed2.document)
            kotlinx.coroutines.delay(150)
            assertNull(withContext(Dispatchers.IO) { store.readAcquiredDocument(book.identity, authority, acquisition) })

            // Turning back to ch1 (adjacentEnd=false, non-next chapter) must reset consecutive delay to 150ms.
            owner.selectAdjacentChapter(ch2, end = false)
            assertEquals(0L, owner.defaultPreloadDelayMillis())
            owner.selectAdjacentChapter(ch1, end = false)
            assertEquals(150L, owner.defaultPreloadDelayMillis())

            // Advancing to ch2 then jumping non-consecutively to ch3 (adjacentEnd=null) must reset delay to 150ms.
            owner.selectAdjacentChapter(ch2, end = false)
            assertEquals(0L, owner.defaultPreloadDelayMillis())
            flow.beginReaderSelection(ch3)
            owner.selectChapter(ch3)
            assertEquals(150L, owner.defaultPreloadDelayMillis())
            owner.load()
            assertEquals(doc3, owner.document)

            // Disabling the source while background persistence runs must not crash or throw uncaught exceptions.
            library.setSourceEnabled(packageInfo.manifest.sourceId.value, false)
            flow.sourceOptionsChanged(packageInfo.manifest.sourceId.value, sourceEnabledChanged = true, favoritesPullChanged = false)
            kotlinx.coroutines.delay(150)
        }
    }

    @Test
    fun staleConcurrentDirectoryNeverOverwritesNewerRefreshDirectoryOrStore() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "stale-dir-race", "目录竞争测试")
        val ch1 = SourceChapter("c1", "第1章", "https://www.wenku8.net/book/stale-dir/1.htm")
        val ch2 = SourceChapter("c2", "第2章", "https://www.wenku8.net/book/stale-dir/2.htm")
        val staleDir = SourceDirectory(book.identity, listOf(ch1))
        val freshDir = SourceDirectory(book.identity, listOf(ch1, ch2))
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var calls = 0
        controller {
            FakeSession(
                detail = { SourceBookDetail(it, "简介", emptyList(), "连载") },
                directoryResult = {
                    calls += 1
                    if (calls == 1) {
                        firstEntered.complete(Unit)
                        withContext(NonCancellable) { releaseFirst.await() }
                        staleDir
                    } else {
                        freshDir
                    }
                },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            val older = async { runCatching { flow.requestDirectory(book) } }
            try {
                withTimeout(5_000) { firstEntered.await() }
                val newer = flow.requestDirectory(book)
                assertEquals(SourceBookState.Content(freshDir), newer)
                releaseFirst.complete(Unit)
                older.await()
                assertEquals(SourceBookState.Content(freshDir), flow.directoryState)
                val authority = SourceGatewayFactory.durableOwner(context, packageInfo)
                assertEquals(freshDir, NormalizedSourceStore(context).readDirectory(book.identity, authority))
            } finally {
                releaseFirst.complete(Unit)
                older.cancelAndJoin()
            }
        }
    }

    @Test
    fun accountHandoverSwitchClearsPriorDetailAndDirectoryState() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "switch-acct-book", "切号残留测试")
        val ch1 = SourceChapter("c1", "第1章", "https://www.wenku8.net/book/switch-acct/1.htm")
        val origin = packageInfo.manifest.capabilities.cookies.origins.first()
        val partition = SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin)
        val sessions = org.tsuyomi.core.security.VerifiedBrowserSessionStore(
            (context.applicationContext as TsuyomiApplication).sourceCredentials,
        )
        sessions.put(
            partition,
            org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=acct-a", "fixture-agent"),
        )
        controller {
            FakeSession(
                detail = { SourceBookDetail(it, "简介A", emptyList(), "连载") },
                directoryResult = { SourceDirectory(book.identity, listOf(ch1)) },
            )
        }.use { flow ->
            flow.open(packageInfo)
            flow.prepareBook(book)
            assertTrue(flow.requestDetail(book) is SourceBookState.Content)
            assertTrue(flow.requestDirectory(book) is SourceBookState.Content)
            flow.prepareChapter(ch1)
            assertEquals(ch1, flow.selectedChapter)

            sessions.put(
                partition,
                org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=acct-b", "fixture-agent"),
            )
            assertTrue(flow.reopenWithStoredCredentials())
            flow.beginDetailSelection(book)
            assertTrue(flow.detailState is SourceBookState.Loading)
            assertTrue(flow.directoryState is SourceBookState.Loading)
            assertNull(flow.selectedChapter)
            assertNull(flow.selectedReadingProgress)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun legacyRootDropAddsOnceAndGroupedDropPreselectsWithoutWriting() {
        val source = SOURCE_FLOW_TEST_SOURCE_ID
        val simple = summary(source, "55061", "直接收藏")
        val grouped = summary(source, "55062", "选择分组")
        val root = LibraryDropDestination.RemoteMirror(source, null, "网站收藏")
        val application = context.applicationContext as TsuyomiApplication
        val preferences = application.libraryPreferencesRepository
        val original = runBlocking { preferences.preferences.first().websiteGroupingBySource[source] }
        val libraryFlow = LibraryFlowController(library, preferences)
        val installed = runBlocking {
            val pkg = installFixture()
            fixtureInstaller.restoreInstalled()
            putCredential(source)
            for (book in listOf(simple, grouped)) {
                library.addToLibrary(LibraryBook(book.identity, book.title, SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME,
                    canonicalUrl = book.canonicalUrl))
            }
            pkg
        }
        val actor = SourceGatewayFactory.durableOwner(context, installed)
        val writes = java.util.concurrent.CopyOnWriteArrayList<String>()
        val targets = listOf(RemoteTarget("other", "其他分组"), RemoteTarget("main", "默认书架"))
        val models = ViewModelStore()
        val covers = SourceCoverCache(context)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        controller {
            FakeSession(
                directoryResult = { id -> SourceDirectory(BookIdentity.Remote(source, id),
                    listOf(SourceChapter("1", "第一章", "https://www.wenku8.net/book/$id/1.htm"))) },
                targetsResult = { RemoteLibraryTargetsResult(source, targets) },
                addRemote = { id, token ->
                    directActionTokens.accept(source, id, token)
                    writes += id
                    RemoteLibraryAddResult(BookIdentity.Remote(source, id), RemoteLibraryAddOutcome.APPLIED)
                },
            )
        }.use { flow ->
            try {
                runComposeUiTest {
                    val local = runOnUiThread { LocalBookFlow(application, SavedStateHandle()).also { models.put("local", it) } }
                    val imports = runOnUiThread { PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("imports", it) } }
                    lateinit var nav: NavHostController
                    lateinit var routes: SourceRouteOwner
                    setContent {
                        DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                            nav = rememberNavController()
                            routes = remember(nav) { SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}) }
                            CompositionLocalProvider(LocalDestinationScaffold provides DestinationScaffold(
                                TsuyomiWindowSize(412, 892), { _, _ -> }, { _, _, _ -> },
                            )) {
                                NavHost(nav, startDestination = Routes.Library) {
                                    composable(Routes.Library) {}
                                    sourceRoutes(nav, routes, libraryFlow, PortableReaderPreferences(), {},
                                        { _, _, _, _, _ -> }, { _, _, _ -> }, {}, local, imports, sourceHomeList = { false })
                                }
                            }
                        } }
                    }
                    waitForIdle()
                    fun drop(identity: BookIdentity.Remote, grouping: Boolean) {
                        val entry = runBlocking { requireNotNull(library.libraryEntry(identity)) }
                        runBlocking(Dispatchers.Main.immediate) {
                            assertTrue(libraryFlow.setWebsiteGroupingEnabled(source, grouping, "failed"))
                            assertNull(routes.prepareRemoteDestination(entry, root)())
                            assertEquals(Routes.Detail, nav.currentDestination?.route)
                        }
                    }
                    drop(simple.identity, false)
                    waitUntil(timeoutMillis = 5_000) {
                        runBlocking { library.bookReconciliation(source, simple.identity.remoteBookId, actor)?.state == RemoteReconciliationState.UNRESOLVED }
                    }
                    assertEquals(listOf(simple.identity.remoteBookId), writes)
                    assertNull(runBlocking { library.bookReconciliation(source, simple.identity.remoteBookId, actor)?.targetId })
                    onNodeWithTag("detail-read-later-action").assertDoesNotExist()
                    runOnUiThread { nav.popBackStack() }
                    waitForIdle()
                    drop(grouped.identity, true)
                    val proposed = onNodeWithText("默认书架（预选）")
                    waitUntil(timeoutMillis = 5_000) { proposed.isDisplayed() }
                    onNodeWithText("其他分组").assertIsDisplayed()
                    onNodeWithTag("detail-selected-website-destination").assertDoesNotExist()
                    assertEquals(listOf(simple.identity.remoteBookId), writes)
                    proposed.performClick()
                    waitUntil(timeoutMillis = 5_000) {
                        runBlocking { library.bookReconciliation(source, grouped.identity.remoteBookId, actor)?.state == RemoteReconciliationState.UNRESOLVED }
                    }
                    assertEquals("main", runBlocking { library.bookReconciliation(source, grouped.identity.remoteBookId, actor)?.targetId })
                    assertEquals(listOf(simple.identity.remoteBookId, grouped.identity.remoteBookId), writes)
                    runOnUiThread { nav.popBackStack() }
                    waitForIdle()
                    val entry = runBlocking { requireNotNull(library.libraryEntry(simple.identity)) }
                    val queued = runOnUiThread { routes.prepareRemoteDestination(entry, root) }
                    putCredential(source, "fixture_session=replacement")
                    runBlocking(Dispatchers.Main.immediate) {
                        assertNotNull(queued())
                        assertEquals(Routes.Library, nav.currentDestination?.route)
                    }
                }
            } finally {
                runBlocking(Dispatchers.Main.immediate) { models.clear(); covers.clear() }
                runBlocking {
                    if (original == null) preferences.clearWebsiteGroupingOverride(source)
                    else preferences.updateWebsiteGrouping(source, original)
                }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun failedOpeningRetry_retiresOnSourceDisplayRetirement_andRejectsAccountSwitch() {
        val pkg = runBlocking { installFixture().also { fixtureInstaller.restoreInstalled() } }
        val sourceId = pkg.manifest.sourceId.value
        val application = context.applicationContext as TsuyomiApplication
        val origin = pkg.manifest.capabilities.cookies.origins.first()
        val partition = SourceCredentialPartition(sourceId, origin)
        val sessions = org.tsuyomi.core.security.VerifiedBrowserSessionStore(application.sourceCredentials)
        runBlocking {
            sessions.put(
                partition,
                org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=acct-a", "fixture-agent"),
            )
            library.addToLibrary(
                LibraryBook(
                    identity = BookIdentity.Remote(sourceId, "retry-retire-book"),
                    title = "失败重试切号测试",
                    addedAt = Instant.EPOCH,
                    metadataUpdatedAt = Instant.EPOCH,
                    canonicalUrl = null,
                ),
            )
        }
        val covers = SourceCoverCache(context, library = library)
        val models = ViewModelStore()
        val libraryFlow = LibraryFlowController(library, application.libraryPreferencesRepository)
        val environment = DisplayEnvironment(
            preferences = DisplayPreferences(displayPreference = DisplayPreference.STANDARD),
            effectiveProfile = DisplayProfile.STANDARD, decisionReason = DisplayDecisionReason.MANUAL_STANDARD,
            detectedDeviceLabel = null, dynamicColorEligible = false, dynamicColorEffective = false,
            effectiveDarkTheme = false, motionPolicy = MotionPolicy.STANDARD, redrawEpoch = 0L,
        )
        controller { FakeSession() }.use { flow ->
            try {
                runComposeUiTest {
                    val localBook = runOnUiThread { LocalBookFlow(application, SavedStateHandle()).also { models.put("local", it) } }
                    val imports = runOnUiThread { PublicationImportCoordinator(application, SavedStateHandle()).also { models.put("imports", it) } }
                    lateinit var nav: NavHostController
                    lateinit var routes: SourceRouteOwner
                    setContent {
                        DisplayEnvironmentProvider(environment) { TsuyomiTheme(environment) {
                            nav = rememberNavController()
                            routes = remember(nav) {
                                SourceRouteOwner(fixtureInstaller, flow, covers, nav, {}, library, {}).also {
                                    libraryFlow.retireSourceOpeningForSources = it::retireLibraryOpeningForSources
                                }
                            }
                            CompositionLocalProvider(
                                LocalDestinationScaffold provides DestinationScaffold(
                                    TsuyomiWindowSize(412, 892), { _, _ -> }, { _, _, _ -> },
                                ),
                            ) {
                                NavHost(nav, startDestination = Routes.Library) {
                                    composable(Routes.Library) {}
                                    sourceRoutes(
                                        nav, routes, libraryFlow, PortableReaderPreferences(flow = "scroll"), {},
                                        { _, _, _, _, _ -> }, { _, _, _ -> }, {}, localBook, imports, sourceHomeList = { false },
                                    )
                                }
                            }
                        } }
                    }
                    waitForIdle()
                    val entryWithoutUrl = runBlocking { requireNotNull(library.libraryEntry(BookIdentity.Remote(sourceId, "retry-retire-book"))) }
                    runOnUiThread {
                        runBlocking {
                            assertFalse(routes.openLibraryDetail(entryWithoutUrl))
                        }
                        assertNotNull(routes.failedOpening)
                        libraryFlow.retireSourceDisplay(setOf(sourceId))
                        assertNull(routes.failedOpening)

                        runBlocking {
                            assertFalse(routes.openLibraryDetail(entryWithoutUrl))
                        }
                    }
                    val captured = checkNotNull(runOnUiThread { routes.failedOpening })
                    runBlocking {
                        sessions.put(
                            partition,
                            org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=acct-b", "fixture-agent"),
                        )
                    }
                    runOnUiThread {
                        runBlocking { routes.retryLibraryOpening(captured) }
                        assertNull(routes.failedOpening)
                        assertEquals(Routes.Library, nav.currentDestination?.route)
                        assertNull(flow.selectedBook)
                    }
                }
            } finally {
                runBlocking(Dispatchers.Main.immediate) { models.clear(); covers.clear() }
            }
        }
    }

    @Test
    fun reader_cancelling_load_at_publish_still_persists_prefetched_chapter() = runBlocking(Dispatchers.Main) {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "cancel-at-publish", "发布瞬间取消持久化")
        val first = SourceChapter("cap-1", "第1章", "https://www.wenku8.net/book/cancel-at-publish/1.htm")
        val second = SourceChapter("cap-2", "第2章", "https://www.wenku8.net/book/cancel-at-publish/2.htm")
        val doc1 = readerDocument(book.identity.remoteBookId, first)
        val doc2 = readerDocument(book.identity.remoteBookId, second)
        val flow = controller {
            FakeSession(
                directoryResult = { SourceDirectory(book.identity, listOf(first, second)) },
                chapterResult = { chapter, _ -> if (chapter == first) doc1 else doc2 },
            )
        }
        var owner: SourceReaderRouteOwner? = null
        var loadJob: kotlinx.coroutines.Job? = null
        val cancelledOnPublish = CompletableDeferred<Unit>()
        val handle = androidx.compose.runtime.snapshots.Snapshot.registerGlobalWriteObserver {
            if (owner?.document?.identity?.contentId == second.chapterId && !cancelledOnPublish.isCompleted) {
                loadJob?.cancel()
                cancelledOnPublish.complete(Unit)
            }
        }
        try {
            flow.open(packageInfo)
            flow.prepareBook(book)
            flow.prepareChapter(first)
            val routeOwner = SourceReaderRouteOwner(flow, SavedStateHandle())
            owner = routeOwner
            routeOwner.load()
            coroutineScope {
                routeOwner.preloadAdjacent(this, true, null, null, null, settleDelayMillis = 0L)
            }
            assertTrue(routeOwner.hasCachedResponse(second))
            routeOwner.selectChapter(second)
            loadJob = kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate + kotlinx.coroutines.SupervisorJob()).launch {
                routeOwner.load()
            }
            withTimeout(5_000) { cancelledOnPublish.await() }
            loadJob.join()
            flow.close()
        } finally {
            handle.dispose()
            flow.close()
        }

        val offline = controller {
            FakeSession(
                detail = { throw AssertionError("Offline replay must not hit detail") },
                directoryResult = { throw AssertionError("Offline replay must not hit directory") },
                chapterResult = { _, _ -> throw AssertionError("Offline replay must not hit chapter") },
            )
        }
        try {
            offline.isOnlineCheck = { false }
            offline.open(packageInfo)
            offline.selectBook(book, offlineOnly = true)
            offline.prepareChapter(second)
            val replayed = offline.requestChapter(book, second, offlineOnly = true)
            assertEquals("Prefetched chapter cancelled right at UI publish must still persist for offline replay", doc2, replayed.document)
            assertNull(replayed.failure)
        } finally {
            offline.close()
        }
    }

    @Test
    fun verification_retry_recovers_failed_directory_and_initial_reader_auth_failure() = runBlocking(Dispatchers.Main) {
        val packageInfo = installFixture()
        val book = summary(SOURCE_FLOW_TEST_SOURCE_ID, "verify-retry-unreachable", "验证重试测试")
        val ch1 = SourceChapter("c1", "第1章", "https://www.wenku8.net/book/verify-retry/1.htm")
        val doc1 = readerDocument(book.identity.remoteBookId, ch1)
        var verified = false
        val detailDownloads = AtomicInteger(0)
        val directoryCalls = AtomicInteger(0)
        val chapterCalls = AtomicInteger(0)
        val flow = controller {
            FakeSession(
                detail = {
                    detailDownloads.incrementAndGet()
                    SourceBookDetail(it, "详情简介", emptyList(), "连载")
                },
                directoryResult = {
                    directoryCalls.incrementAndGet()
                    if (!verified) {
                        throw SourceException(
                            SourceErrorCode.VERIFICATION_REQUIRED,
                            SourceDiagnostic("dir-verify", "directory", safeCode = "verification-required"),
                        )
                    }
                    SourceDirectory(book.identity, listOf(ch1))
                },
                chapterResult = { _, _ ->
                    chapterCalls.incrementAndGet()
                    if (!verified) {
                        throw SourceException(
                            SourceErrorCode.VERIFICATION_REQUIRED,
                            SourceDiagnostic("chap-verify", "chapter", safeCode = "verification-required"),
                        )
                    }
                    doc1
                },
            )
        }
        try {
            flow.open(packageInfo)
            flow.prepareBook(book)
            val savedDetailState = SavedStateHandle(
                mapOf(
                    DetailSourceIdKey to packageInfo.manifest.sourceId.value,
                    DetailPackageShaKey to packageInfo.packageSha256,
                    DetailGrantKey to packageInfo.effectiveGrantFingerprint.orEmpty(),
                ),
            )
            val detailOwner = SourceDetailRouteOwner(flow, savedDetailState, onLibraryChanged = {})
            val entryToken = Any()
            detailOwner.loadOnEntry(packageInfo, entryToken)
            assertTrue(detailOwner.state is SourceBookState.Content)
            assertEquals(SourceErrorCode.VERIFICATION_REQUIRED, (detailOwner.directoryState as? SourceBookState.Failure)?.code)
            assertTrue(detailOwner.hasAuthFailure())

            verified = true
            assertTrue(flow.reopenWithStoredCredentials())
            val dirsBefore = directoryCalls.get()
            detailOwner.retryAfterVerification(packageInfo, entryToken)
            assertTrue("Directory retry after verification must issue a fresh directory request", directoryCalls.get() > dirsBefore)
            assertTrue(detailOwner.directoryState is SourceBookState.Content)
            assertTrue("Directory-only verification recovery must refresh requestOwner for current session", detailOwner.hasCurrentSession)

            // Also verify Reader initial auth failure (document == null) retries via retryLoad(offlineOnly = false).
            verified = false
            flow.prepareChapter(ch1)
            val readerOwner = SourceReaderRouteOwner(flow, SavedStateHandle())
            readerOwner.load(offlineOnly = false)
            assertNull(readerOwner.document)
            assertEquals(SourceErrorCode.VERIFICATION_REQUIRED, readerOwner.failure?.code)

            verified = true
            val chapBefore = chapterCalls.get()
            readerOwner.retryLoad(offlineOnly = false)
            assertTrue(chapterCalls.get() > chapBefore)
            assertEquals(doc1, readerOwner.document)
            assertNull(readerOwner.failure)
        } finally {
            flow.close()
        }
    }
}
